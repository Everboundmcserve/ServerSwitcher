package com.owenqwen.serverSwitcher.lifecycle

import com.owenqwen.serverSwitcher.ServerSwitcher
import com.owenqwen.serverSwitcher.config.ServerSettings
import com.owenqwen.serverSwitcher.pterodactyl.PowerState
import com.owenqwen.serverSwitcher.pterodactyl.PterodactylClient
import com.owenqwen.serverSwitcher.pterodactyl.PterodactylException
import com.owenqwen.serverSwitcher.pterodactyl.ServerResources
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.server.RegisteredServer
import org.slf4j.Logger
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class PowerAction {
    STARTED,
    ALREADY_RUNNING,
    STOPPED,
    ALREADY_OFFLINE,
}

class ServerLifecycleManager(
    private val plugin: ServerSwitcher,
    private val proxy: ProxyServer,
    private val ptero: PterodactylClient,
    private val logger: Logger,
) {
    private val starting = ConcurrentHashMap<String, Instant>()
    private val lastOccupied = ConcurrentHashMap<String, Instant>()
    private val pingCache = ConcurrentHashMap<String, CachedPing>()
    private val stopping = ConcurrentHashMap.newKeySet<String>()

    fun isPowerManaged(serverName: String): Boolean {
        if (!plugin.storageAvailable || !plugin.config.pterodactyl.enabled) {
            return false
        }
        return plugin.config.server(serverName)?.pterodactylId != null
    }

    fun start(serverName: String): CompletableFuture<PowerAction> {
        return startIfNeeded(serverName.lowercase())
    }

    fun stop(serverName: String): CompletableFuture<PowerAction> {
        return resolveManaged(serverName).thenCompose { managed ->
            stopping.add(managed.settings.name)
            statusOrFail(managed).thenCompose { snapshot ->
                when (snapshot.state) {
                    PowerState.OFFLINE, PowerState.STOPPING -> {
                        logger.info(
                            "Skipping stop for {}; Pterodactyl status is {}",
                            managed.settings.name,
                            snapshot.state.name.lowercase(),
                        )
                        CompletableFuture.completedFuture(PowerAction.ALREADY_OFFLINE)
                    }
                    PowerState.RUNNING, PowerState.STARTING -> {
                        logger.info(
                            "Stopping {} via Pterodactyl (status={})",
                            managed.settings.name,
                            snapshot.state.name.lowercase(),
                        )
                        ptero.power(managed.id, "stop").thenApply { PowerAction.STOPPED }
                    }
                    PowerState.UNKNOWN -> failedFuture(
                        "Could not determine status of ${managed.settings.name}",
                    )
                }
            }.whenComplete { _, _ ->
                stopping.remove(managed.settings.name)
                starting.remove(managed.settings.name)
            }
        }
    }

    fun pingJoinable(server: RegisteredServer): CompletableFuture<Boolean> {
        val name = server.serverInfo.name.lowercase()
        val cached = pingCache[name]
        if (cached != null && cached.at.isAfter(Instant.now().minusSeconds(3))) {
            return CompletableFuture.completedFuture(cached.joinable)
        }
        return server.ping()
            .orTimeout(2, TimeUnit.SECONDS)
            .handle { ping, error ->
                val joinable = error == null && ping != null
                pingCache[name] = CachedPing(Instant.now(), joinable)
                joinable
            }
    }

    fun tick() {
        val now = Instant.now()
        val timeout = Duration.ofSeconds(plugin.config.startTimeoutSeconds.toLong())
        starting.forEach { (name, startedAt) ->
            if (Duration.between(startedAt, now) >= timeout) {
                starting.remove(name)
                return@forEach
            }
            val registered = proxy.getServer(name).orElse(null) ?: return@forEach
            pingJoinable(registered).thenAccept { joinable ->
                if (joinable) {
                    starting.remove(name)
                    lastOccupied[name] = Instant.now()
                }
            }
        }

        if (!plugin.storageAvailable || !plugin.config.pterodactyl.enabled) {
            return
        }
        plugin.config.servers.values.forEach { settings ->
            tickIdleStop(settings, now)
        }
    }

    fun shutdown() {
        starting.clear()
    }

    private fun startIfNeeded(serverName: String): CompletableFuture<PowerAction> {
        return resolveManaged(serverName).thenCompose { managed ->
            if (plugin.maintenance.isMaintenance(managed.settings.name)) {
                return@thenCompose failedFuture("${managed.settings.name} is under maintenance")
            }
            starting.putIfAbsent(managed.settings.name, Instant.now())
            lastOccupied[managed.settings.name] = Instant.now()
            statusOrFail(managed).thenCompose { snapshot ->
                when (snapshot.state) {
                    PowerState.RUNNING, PowerState.STARTING -> {
                        logger.info(
                            "Skipping start for {}; Pterodactyl status is {}",
                            managed.settings.name,
                            snapshot.state.name.lowercase(),
                        )
                        CompletableFuture.completedFuture(PowerAction.ALREADY_RUNNING)
                    }
                    PowerState.STOPPING -> {
                        logger.info("Waiting for {} to finish stopping before starting", managed.settings.name)
                        waitUntilOffline(managed).thenCompose {
                            logger.info("Starting {} via Pterodactyl", managed.settings.name)
                            ptero.power(managed.id, "start").thenApply { PowerAction.STARTED }
                        }
                    }
                    PowerState.OFFLINE -> {
                        logger.info("Starting {} via Pterodactyl (status=offline)", managed.settings.name)
                        ptero.power(managed.id, "start").thenApply { PowerAction.STARTED }
                    }
                    PowerState.UNKNOWN -> failedFuture(
                        "Could not determine status of ${managed.settings.name}",
                    )
                }
            }.whenComplete { _, error ->
                if (error != null) {
                    starting.remove(managed.settings.name)
                }
            }
        }
    }

    private fun resolveManaged(serverName: String): CompletableFuture<ManagedServer> {
        val settings = plugin.config.server(serverName)
            ?: return failedFuture("Server $serverName is not configured")
        val id = settings.pterodactylId
            ?: return failedFuture("Server ${settings.name} has no pterodactyl-id")
        if (!plugin.config.pterodactyl.enabled) {
            return failedFuture("Pterodactyl is not configured")
        }
        if (!plugin.storageAvailable) {
            return failedFuture("Storage is unavailable; power actions are disabled")
        }
        return CompletableFuture.completedFuture(ManagedServer(settings, id))
    }

    private fun statusOrFail(managed: ManagedServer): CompletableFuture<ServerResources> {
        return ptero.resources(managed.id).thenCompose { snapshot ->
            if (snapshot.suspended) {
                failedFuture("${managed.settings.name} is suspended")
            } else {
                CompletableFuture.completedFuture(snapshot)
            }
        }
    }

    private fun waitUntilOffline(managed: ManagedServer): CompletableFuture<Void> {
        val deadline = Instant.now().plusSeconds(plugin.config.startTimeoutSeconds.toLong())
        fun poll(): CompletableFuture<Void> {
            return statusOrFail(managed).thenCompose { snapshot ->
                when {
                    snapshot.state == PowerState.OFFLINE -> CompletableFuture.completedFuture(null)
                    Instant.now().isAfter(deadline) -> failedFuture(
                        "Timed out waiting for ${managed.settings.name} to finish stopping",
                    )
                    else -> CompletableFuture.runAsync(
                        {},
                        CompletableFuture.delayedExecutor(2, TimeUnit.SECONDS),
                    ).thenCompose { poll() }
                }
            }
        }
        return poll()
    }

    private fun tickIdleStop(settings: ServerSettings, now: Instant) {
        if (!settings.autoStop || settings.pterodactylId == null) {
            return
        }
        if (starting.containsKey(settings.name) || stopping.contains(settings.name)) {
            lastOccupied[settings.name] = now
            return
        }
        val registered = proxy.getServer(settings.name).orElse(null)
        if (registered != null && registered.playersConnected.isNotEmpty()) {
            lastOccupied[settings.name] = now
            return
        }
        val idleSince = lastOccupied.getOrPut(settings.name) { now }
        if (Duration.between(idleSince, now).seconds < settings.idleSeconds) {
            return
        }
        val id = settings.pterodactylId ?: return
        stopping.add(settings.name)
        statusOrFail(ManagedServer(settings, id)).thenCompose { snapshot ->
            if (snapshot.state == PowerState.RUNNING || snapshot.state == PowerState.STARTING) {
                logger.info(
                    "Auto-stopping empty server {} (status={})",
                    settings.name,
                    snapshot.state.name.lowercase(),
                )
                ptero.power(id, "stop")
            } else {
                CompletableFuture.completedFuture(null)
            }
        }.whenComplete { _, error ->
            stopping.remove(settings.name)
            lastOccupied[settings.name] = Instant.now()
            if (error != null) {
                logger.warn("Failed to auto-stop {}: {}", settings.name, error.message)
            }
        }
    }

    private fun <T> failedFuture(message: String): CompletableFuture<T> {
        return CompletableFuture.failedFuture(PterodactylException(message))
    }

    private data class ManagedServer(val settings: ServerSettings, val id: String)

    private data class CachedPing(val at: Instant, val joinable: Boolean)
}
