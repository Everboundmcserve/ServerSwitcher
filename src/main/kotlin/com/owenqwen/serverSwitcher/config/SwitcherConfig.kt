package com.owenqwen.serverSwitcher.config

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import org.slf4j.Logger
import org.spongepowered.configurate.ConfigurationNode
import org.spongepowered.configurate.yaml.NodeStyle
import org.spongepowered.configurate.yaml.YamlConfigurationLoader
import java.nio.file.Files
import java.nio.file.Path

enum class StorageType {
    FILE,
    MYSQL,
}

data class PterodactylSettings(
    val url: String,
    val apiKey: String,
) {
    val enabled: Boolean get() = url.isNotBlank() && apiKey.isNotBlank()

    fun normalizedUrl(): String = url.trim().trimEnd('/')
}

data class MysqlSettings(
    val host: String,
    val port: Int,
    val database: String,
    val username: String,
    val password: String,
    val poolSize: Int,
)

data class StorageSettings(
    val type: StorageType,
    val mysql: MysqlSettings,
)

data class Messages(
    val notifyMessage: String,
    val starting: String,
    val startFailed: String,
    val maintenance: String,
) {
    fun render(template: String, server: String, fallback: String? = null): Component {
        val text = template
            .replace("{server}", server)
            .replace("{fallback}", fallback.orEmpty())
        return MiniMessage.miniMessage().deserialize(text)
    }
}

data class ServerSettings(
    val name: String,
    val fallback: String?,
    val pterodactylId: String?,
    val maintenance: Boolean?,
    val autoStop: Boolean,
    val idleSeconds: Int,
)

data class SwitcherConfig(
    val pterodactyl: PterodactylSettings,
    val storage: StorageSettings,
    val startTimeoutSeconds: Int,
    val messages: Messages,
    val servers: Map<String, ServerSettings>,
) {
    fun server(name: String): ServerSettings? = servers[name.lowercase()]

    fun fallbackFor(serverName: String): String? = server(serverName)?.fallback

    companion object {
        private val DEFAULT_MESSAGES = Messages(
            notifyMessage = "<yellow>That server is offline. Sending you to <white>{fallback}</white>.",
            starting = "<yellow>Server is restarting, connect again later.",
            startFailed = "<red>Could not start {server}.",
            maintenance = "<red>{server} is under maintenance.",
        )

        fun load(dataDirectory: Path, logger: Logger): SwitcherConfig {
            Files.createDirectories(dataDirectory)
            val file = dataDirectory.resolve("config.yml")
            if (Files.notExists(file)) {
                SwitcherConfig::class.java.getResourceAsStream("/config.yml").use { input ->
                    requireNotNull(input) { "bundled config.yml is missing from the plugin jar" }
                    Files.copy(input, file)
                }
                logger.info("Created default config at {}", file)
            }
            return parse(file)
        }

        private fun parse(file: Path): SwitcherConfig {
            val loader = YamlConfigurationLoader.builder()
                .path(file)
                .indent(2)
                .nodeStyle(NodeStyle.BLOCK)
                .build()
            val root = loader.load()
            val ptero = root.node("pterodactyl")
            val storageNode = root.node("storage")
            val mysqlNode = storageNode.node("mysql")
            val messagesNode = root.node("messages")
            val typeName = storageNode.node("type").getString("file") ?: "file"
            val storageType = when (typeName.trim().lowercase()) {
                "mysql", "sql", "database" -> StorageType.MYSQL
                else -> StorageType.FILE
            }
            return SwitcherConfig(
                pterodactyl = PterodactylSettings(
                    url = ptero.node("url").getString("").orEmpty(),
                    apiKey = ptero.node("api-key").getString("").orEmpty(),
                ),
                storage = StorageSettings(
                    type = storageType,
                    mysql = MysqlSettings(
                        host = mysqlNode.node("host").getString("localhost") ?: "localhost",
                        port = mysqlNode.node("port").getInt(3306),
                        database = mysqlNode.node("database").getString("serverswitcher") ?: "serverswitcher",
                        username = mysqlNode.node("username").getString("switcher") ?: "switcher",
                        password = mysqlNode.node("password").getString("").orEmpty(),
                        poolSize = mysqlNode.node("pool-size").getInt(5).coerceAtLeast(1),
                    ),
                ),
                startTimeoutSeconds = root.node("start-timeout-seconds").getInt(90).coerceAtLeast(5),
                messages = Messages(
                    notifyMessage = messageOrDefault(messagesNode, root, "notify-message", DEFAULT_MESSAGES.notifyMessage),
                    starting = messageOrDefault(messagesNode, root, "starting", DEFAULT_MESSAGES.starting),
                    startFailed = messageOrDefault(messagesNode, root, "start-failed", DEFAULT_MESSAGES.startFailed),
                    maintenance = messageOrDefault(messagesNode, root, "maintenance", DEFAULT_MESSAGES.maintenance),
                ),
                servers = parseServers(root),
            )
        }

        private fun messageOrDefault(
            messages: ConfigurationNode,
            root: ConfigurationNode,
            key: String,
            default: String,
        ): String {
            val nested = messages.node(key)
            if (!nested.virtual()) {
                return nested.getString(default) ?: default
            }
            val legacy = root.node(key)
            if (!legacy.virtual()) {
                return legacy.getString(default) ?: default
            }
            return default
        }

        private fun parseServers(root: ConfigurationNode): Map<String, ServerSettings> {
            val serversNode = root.node("servers")
            if (!serversNode.virtual() && !serversNode.empty()) {
                return serversNode.childrenMap().mapNotNull { (key, child) ->
                    val name = key.toString().trim().lowercase()
                    if (name.isEmpty()) {
                        null
                    } else {
                        name to parseServer(name, child)
                    }
                }.toMap()
            }
            return root.node("fallbacks").childrenMap().mapNotNull { (key, child) ->
                val name = key.toString().trim().lowercase()
                val fallback = child.string?.trim().orEmpty()
                if (name.isEmpty() || fallback.isEmpty()) {
                    null
                } else {
                    name to ServerSettings(
                        name = name,
                        fallback = fallback,
                        pterodactylId = null,
                        maintenance = null,
                        autoStop = false,
                        idleSeconds = 300,
                    )
                }
            }.toMap()
        }

        private fun parseServer(name: String, node: ConfigurationNode): ServerSettings {
            val pteroId = node.node("pterodactyl-id").string?.trim().orEmpty()
            val fallback = node.node("fallback").string?.trim().orEmpty()
            val maintenanceNode = node.node("maintenance")
            return ServerSettings(
                name = name,
                fallback = fallback.takeIf { it.isNotEmpty() },
                pterodactylId = pteroId.takeIf { it.isNotEmpty() },
                maintenance = if (maintenanceNode.virtual()) null else maintenanceNode.boolean,
                autoStop = node.node("auto-stop").getBoolean(false),
                idleSeconds = node.node("idle-seconds").getInt(300).coerceAtLeast(10),
            )
        }
    }
}
