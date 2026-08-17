package com.owenqwen.serverSwitcher

import com.google.inject.Inject
import com.owenqwen.serverSwitcher.command.SwitcherCommand
import com.owenqwen.serverSwitcher.config.StorageType
import com.owenqwen.serverSwitcher.config.SwitcherConfig
import com.owenqwen.serverSwitcher.lifecycle.ServerLifecycleManager
import com.owenqwen.serverSwitcher.listener.ConnectListener
import com.owenqwen.serverSwitcher.listener.FallbackListener
import com.owenqwen.serverSwitcher.pterodactyl.PterodactylClient
import com.owenqwen.serverSwitcher.storage.FileMaintenanceStore
import com.owenqwen.serverSwitcher.storage.MaintenanceService
import com.owenqwen.serverSwitcher.storage.MaintenanceStore
import com.owenqwen.serverSwitcher.storage.MysqlMaintenanceStore
import com.owenqwen.serverSwitcher.storage.UnavailableMaintenanceStore
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent
import com.velocitypowered.api.plugin.Plugin
import com.velocitypowered.api.plugin.annotation.DataDirectory
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.scheduler.ScheduledTask
import org.slf4j.Logger
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@Plugin(
    id = "serverswitcher",
    name = "ServerSwitcher",
    version = "1.0-SNAPSHOT",
    url = "https://owenqwen.com",
    authors = ["Owen Qwen"],
)
class ServerSwitcher @Inject constructor(
    val proxy: ProxyServer,
    val logger: Logger,
    @param:DataDirectory val dataDirectory: Path,
) {
    @Volatile
    lateinit var config: SwitcherConfig
        private set

    lateinit var store: MaintenanceStore
        private set

    lateinit var maintenance: MaintenanceService
        private set

    lateinit var ptero: PterodactylClient
        private set

    lateinit var lifecycle: ServerLifecycleManager
        private set

    val storageAvailable: Boolean
        get() = this::store.isInitialized && store.available

    private var tickTask: ScheduledTask? = null

    @Subscribe
    fun onProxyInitialization(event: ProxyInitializeEvent) {
        config = SwitcherConfig.load(dataDirectory, logger)
        store = openStore(config)
        ptero = PterodactylClient({ config.pterodactyl }, logger)
        maintenance = MaintenanceService(this) { store }
        lifecycle = ServerLifecycleManager(this, proxy, ptero, logger)
        proxy.eventManager.register(this, ConnectListener(this, proxy))
        proxy.eventManager.register(this, FallbackListener(this, proxy, logger))
        proxy.commandManager.register("serverswitcher", SwitcherCommand(this))
        tickTask = proxy.scheduler
            .buildTask(this, Runnable { lifecycle.tick() })
            .repeat(2, TimeUnit.SECONDS)
            .schedule()
        logger.info(
            "Loaded {} server mapping(s). Storage: {} (available={}). Pterodactyl: {}.",
            config.servers.size,
            config.storage.type.name.lowercase(),
            storageAvailable,
            if (config.pterodactyl.enabled) "enabled" else "disabled",
        )
    }

    @Subscribe
    fun onProxyShutdown(event: ProxyShutdownEvent) {
        tickTask?.cancel()
        if (this::lifecycle.isInitialized) {
            lifecycle.shutdown()
        }
        if (this::store.isInitialized) {
            store.close()
        }
        if (this::ptero.isInitialized) {
            ptero.close()
        }
    }

    fun reloadConfig(): Result<Unit> = runCatching {
        val reloaded = SwitcherConfig.load(dataDirectory, logger)
        if (reloaded.storage.type != config.storage.type) {
            store.close()
            store = openStore(reloaded)
        } else if (reloaded.storage.type == StorageType.MYSQL &&
            reloaded.storage.mysql != config.storage.mysql
        ) {
            store.close()
            store = openStore(reloaded)
        }
        config = reloaded
        logger.info(
            "Reloaded {} server mapping(s). Storage: {} (available={}).",
            config.servers.size,
            config.storage.type.name.lowercase(),
            storageAvailable,
        )
    }

    private fun openStore(config: SwitcherConfig): MaintenanceStore {
        return try {
            when (config.storage.type) {
                StorageType.FILE -> FileMaintenanceStore(dataDirectory.resolve("maintenance.yml"))
                StorageType.MYSQL -> MysqlMaintenanceStore(config.storage.mysql)
            }
        } catch (error: Exception) {
            logger.error(
                "Failed to open {} storage; power and maintenance writes are disabled: {}",
                config.storage.type.name.lowercase(),
                error.message,
                error,
            )
            UnavailableMaintenanceStore(
                "Storage is unavailable (${error.message}). Power and maintenance writes are disabled.",
            )
        }
    }
}
