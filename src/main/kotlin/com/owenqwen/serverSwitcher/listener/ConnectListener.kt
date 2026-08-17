package com.owenqwen.serverSwitcher.listener

import com.owenqwen.serverSwitcher.ServerSwitcher
import com.velocitypowered.api.event.EventTask
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.player.ServerPreConnectEvent
import com.velocitypowered.api.proxy.ProxyServer

class ConnectListener(
    private val plugin: ServerSwitcher,
    private val proxy: ProxyServer,
) {
    @Subscribe
    fun onPreConnect(event: ServerPreConnectEvent): EventTask? {
        val target = event.originalServer
        val targetName = target.serverInfo.name
        val player = event.player
        val messages = plugin.config.messages

        if (plugin.maintenance.isMaintenance(targetName) &&
            !player.hasPermission("serverswitcher.maintenance.bypass")
        ) {
            player.sendMessage(messages.render(messages.maintenance, targetName))
            denyOrFallback(event, targetName)
            return null
        }

        if (!plugin.lifecycle.isPowerManaged(targetName)) {
            return null
        }

        return EventTask.resumeWhenComplete(
            plugin.lifecycle.pingJoinable(target).thenAccept { joinable ->
                if (joinable || !player.isActive) {
                    return@thenAccept
                }
                plugin.lifecycle.start(targetName)
                event.result = ServerPreConnectEvent.ServerResult.denied()
                val starting = messages.render(messages.starting, targetName)
                if (event.previousServer != null) {
                    player.sendMessage(starting)
                } else {
                    player.disconnect(starting)
                }
            },
        )
    }

    private fun denyOrFallback(event: ServerPreConnectEvent, targetName: String) {
        val fallback = plugin.config.fallbackFor(targetName)?.let { proxy.getServer(it).orElse(null) }
        event.result = if (event.previousServer == null && fallback != null) {
            ServerPreConnectEvent.ServerResult.allowed(fallback)
        } else {
            ServerPreConnectEvent.ServerResult.denied()
        }
    }
}
