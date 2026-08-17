package com.owenqwen.serverSwitcher.listener

import com.owenqwen.serverSwitcher.ServerSwitcher
import com.velocitypowered.api.event.EventTask
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.player.KickedFromServerEvent
import com.velocitypowered.api.event.player.ServerConnectedEvent
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.server.RegisteredServer
import org.slf4j.Logger
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class FallbackListener(
    private val plugin: ServerSwitcher,
    private val proxy: ProxyServer,
    private val logger: Logger,
) {
    private val attemptedServers = ConcurrentHashMap<UUID, MutableSet<String>>()

    @Subscribe
    fun onKicked(event: KickedFromServerEvent): EventTask? {
        val origin = event.server
        val originName = origin.serverInfo.name
        val fallbackName = plugin.config.fallbackFor(originName) ?: return null
        val fallback = proxy.getServer(fallbackName).orElse(null)
        if (fallback == null) {
            logger.warn(
                "Fallback '{}' for '{}' is not a registered Velocity server",
                fallbackName,
                originName,
            )
            return null
        }
        if (fallback.serverInfo.name.equals(originName, ignoreCase = true)) {
            logger.warn("Fallback for '{}' points at itself; ignoring", originName)
            return null
        }
        if (!rememberAttempt(event.player, originName, fallback.serverInfo.name)) {
            return null
        }

        if (event.kickedDuringServerConnect()) {
            redirect(event, origin, fallback)
            return null
        }

        return EventTask.resumeWhenComplete(
            origin.ping()
                .orTimeout(2, TimeUnit.SECONDS)
                .handle { _, error ->
                    if (error != null) {
                        redirect(event, origin, fallback)
                    }
                    null
                },
        )
    }

    @Subscribe
    fun onConnected(event: ServerConnectedEvent) {
        attemptedServers.remove(event.player.uniqueId)
    }

    @Subscribe
    fun onDisconnect(event: DisconnectEvent) {
        attemptedServers.remove(event.player.uniqueId)
    }

    private fun rememberAttempt(player: Player, origin: String, fallback: String): Boolean {
        val tried = attemptedServers.getOrPut(player.uniqueId) { ConcurrentHashMap.newKeySet() }
        tried.add(origin.lowercase())
        return tried.add(fallback.lowercase())
    }

    private fun redirect(
        event: KickedFromServerEvent,
        origin: RegisteredServer,
        fallback: RegisteredServer,
    ) {
        val originName = origin.serverInfo.name
        val fallbackName = fallback.serverInfo.name
        logger.info(
            "Redirecting {} from {} to {} (offline)",
            event.player.username,
            originName,
            fallbackName,
        )
        val message = plugin.config.messages.notifyMessage.trim()
        if (message.isEmpty()) {
            event.result = KickedFromServerEvent.RedirectPlayer.create(fallback)
            return
        }
        val rendered = plugin.config.messages.render(message, originName, fallbackName)
        event.result = KickedFromServerEvent.RedirectPlayer.create(fallback, rendered)
    }
}
