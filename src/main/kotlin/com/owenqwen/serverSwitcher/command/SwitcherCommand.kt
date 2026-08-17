package com.owenqwen.serverSwitcher.command

import com.owenqwen.serverSwitcher.ServerSwitcher
import com.owenqwen.serverSwitcher.lifecycle.PowerAction
import com.owenqwen.serverSwitcher.storage.MaintenanceSource
import com.velocitypowered.api.command.CommandSource
import com.velocitypowered.api.command.SimpleCommand
import com.velocitypowered.api.proxy.Player
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor

class SwitcherCommand(private val plugin: ServerSwitcher) : SimpleCommand {
    override fun execute(invocation: SimpleCommand.Invocation) {
        val source = invocation.source()
        val args = invocation.arguments()
        if (args.isEmpty()) {
            usage(source)
            return
        }
        when (args[0].lowercase()) {
            "reload" -> reload(source)
            "maintenance" -> maintenance(source, args.drop(1))
            "start" -> power(source, args.drop(1), start = true)
            "stop" -> power(source, args.drop(1), start = false)
            else -> usage(source)
        }
    }

    override fun hasPermission(invocation: SimpleCommand.Invocation): Boolean {
        val source = invocation.source()
        return source.hasPermission("serverswitcher.reload") ||
            source.hasPermission("serverswitcher.maintenance") ||
            source.hasPermission("serverswitcher.power")
    }

    override fun suggest(invocation: SimpleCommand.Invocation): List<String> {
        val args = invocation.arguments()
        val source = invocation.source()
        return when (args.size) {
            0, 1 -> rootSuggestions(source).filter {
                it.startsWith(args.firstOrNull().orEmpty(), ignoreCase = true)
            }
            2 -> when (args[0].lowercase()) {
                "maintenance" -> (listOf("list") + serverNames())
                    .filter { it.startsWith(args[1], ignoreCase = true) }
                "start", "stop" -> serverNames().filter { it.startsWith(args[1], ignoreCase = true) }
                else -> emptyList()
            }
            3 -> if (args[0].equals("maintenance", ignoreCase = true) &&
                !args[1].equals("list", ignoreCase = true)
            ) {
                listOf("on", "off").filter { it.startsWith(args[2], ignoreCase = true) }
            } else {
                emptyList()
            }
            else -> emptyList()
        }
    }

    private fun reload(source: CommandSource) {
        if (!source.hasPermission("serverswitcher.reload")) {
            denied(source)
            return
        }
        plugin.reloadConfig().fold(
            onSuccess = {
                source.sendMessage(
                    Component.text(
                        "Reloaded ServerSwitcher (${plugin.config.servers.size} server(s)).",
                        NamedTextColor.GREEN,
                    ),
                )
            },
            onFailure = { error ->
                plugin.logger.error("Failed to reload config", error)
                source.sendMessage(Component.text("Failed to reload config: ${error.message}", NamedTextColor.RED))
            },
        )
    }

    private fun maintenance(source: CommandSource, args: List<String>) {
        if (!source.hasPermission("serverswitcher.maintenance")) {
            denied(source)
            return
        }
        if (args.size == 1 && args[0].equals("list", ignoreCase = true)) {
            listMaintenance(source)
            return
        }
        if (args.size != 2 || args[1].lowercase() !in setOf("on", "off", "true", "false")) {
            source.sendMessage(
                Component.text("Usage: /serverswitcher maintenance <server> <on|off>", NamedTextColor.RED),
            )
            return
        }
        val server = resolveServer(args[0])
        if (server == null) {
            source.sendMessage(Component.text("Unknown server '${args[0]}'.", NamedTextColor.RED))
            return
        }
        val enabled = args[1].lowercase() in setOf("on", "true")
        try {
            plugin.store.setMaintenance(server, enabled, actorName(source))
        } catch (error: Exception) {
            source.sendMessage(Component.text("Could not update storage: ${error.message}", NamedTextColor.RED))
            return
        }
        val state = plugin.maintenance.state(server)
        val stored = if (enabled) "on" else "off"
        if (state.source == MaintenanceSource.CONFIG) {
            source.sendMessage(
                Component.text(
                    "Stored maintenance $stored for $server, but config overrides it (effective ${onOff(state.enabled)}).",
                    NamedTextColor.YELLOW,
                ),
            )
        } else {
            source.sendMessage(
                Component.text("Set $server maintenance $stored.", NamedTextColor.GREEN),
            )
        }
    }

    private fun listMaintenance(source: CommandSource) {
        val names = (plugin.config.servers.keys + plugin.store.list().map { it.server } + serverNames())
            .map { it.lowercase() }
            .toSortedSet()
        val lines = names.mapNotNull { name ->
            val state = plugin.maintenance.state(name)
            if (!state.enabled && state.source == MaintenanceSource.NONE) {
                null
            } else {
                val sourceLabel = when (state.source) {
                    MaintenanceSource.CONFIG -> "config"
                    MaintenanceSource.STORAGE -> "storage"
                    MaintenanceSource.NONE -> "none"
                }
                "$name: ${onOff(state.enabled)} ($sourceLabel)"
            }
        }
        if (lines.isEmpty()) {
            source.sendMessage(Component.text("No servers are in maintenance.", NamedTextColor.GRAY))
            return
        }
        source.sendMessage(Component.text("Maintenance:", NamedTextColor.GOLD))
        lines.forEach { line ->
            source.sendMessage(Component.text("  $line", NamedTextColor.YELLOW))
        }
    }

    private fun power(source: CommandSource, args: List<String>, start: Boolean) {
        if (!source.hasPermission("serverswitcher.power")) {
            denied(source)
            return
        }
        if (args.size != 1) {
            source.sendMessage(
                Component.text("Usage: /serverswitcher ${if (start) "start" else "stop"} <server>", NamedTextColor.RED),
            )
            return
        }
        val server = resolveServer(args[0])
        if (server == null) {
            source.sendMessage(Component.text("Unknown server '${args[0]}'.", NamedTextColor.RED))
            return
        }
        if (start &&
            plugin.maintenance.isMaintenance(server) &&
            !source.hasPermission("serverswitcher.maintenance.bypass")
        ) {
            source.sendMessage(plugin.config.messages.render(plugin.config.messages.maintenance, server))
            return
        }
        val future = if (start) plugin.lifecycle.start(server) else plugin.lifecycle.stop(server)
        future.whenComplete { action, error ->
            if (error != null) {
                source.sendMessage(
                    Component.text(
                        "Failed to ${if (start) "start" else "stop"} $server: ${error.message}",
                        NamedTextColor.RED,
                    ),
                )
            } else {
                val message = when (action) {
                    PowerAction.STARTED -> "Starting $server via Pterodactyl."
                    PowerAction.ALREADY_RUNNING -> "$server is already running."
                    PowerAction.STOPPED -> "Stopping $server via Pterodactyl."
                    PowerAction.ALREADY_OFFLINE -> "$server is already offline."
                    null -> "${if (start) "Starting" else "Stopping"} $server via Pterodactyl."
                }
                source.sendMessage(Component.text(message, NamedTextColor.GREEN))
            }
        }
    }

    private fun resolveServer(input: String): String? {
        val name = input.lowercase()
        if (plugin.config.server(name) != null) {
            return name
        }
        return plugin.proxy.getServer(name).map { it.serverInfo.name.lowercase() }.orElse(null)
    }

    private fun serverNames(): List<String> {
        val configured = plugin.config.servers.keys
        val registered = plugin.proxy.allServers.map { it.serverInfo.name.lowercase() }
        return (configured + registered).toSortedSet().toList()
    }

    private fun rootSuggestions(source: CommandSource): List<String> {
        val suggestions = mutableListOf<String>()
        if (source.hasPermission("serverswitcher.reload")) {
            suggestions += "reload"
        }
        if (source.hasPermission("serverswitcher.maintenance")) {
            suggestions += "maintenance"
        }
        if (source.hasPermission("serverswitcher.power")) {
            suggestions += listOf("start", "stop")
        }
        return suggestions
    }

    private fun usage(source: CommandSource) {
        val parts = buildList {
            if (source.hasPermission("serverswitcher.reload")) {
                add("reload")
            }
            if (source.hasPermission("serverswitcher.maintenance")) {
                add("maintenance")
            }
            if (source.hasPermission("serverswitcher.power")) {
                add("start")
                add("stop")
            }
        }
        val body = if (parts.isEmpty()) "reload|maintenance|start|stop" else parts.joinToString("|")
        source.sendMessage(
            Component.text("Usage: /serverswitcher <$body>", NamedTextColor.RED),
        )
    }

    private fun denied(source: CommandSource) {
        source.sendMessage(Component.text("You do not have permission to do that.", NamedTextColor.RED))
    }

    private fun actorName(source: CommandSource): String {
        return if (source is Player) source.username else "console"
    }

    private fun onOff(enabled: Boolean): String = if (enabled) "on" else "off"
}
