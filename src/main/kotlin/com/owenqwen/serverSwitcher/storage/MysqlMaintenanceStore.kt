package com.owenqwen.serverSwitcher.storage

import com.owenqwen.serverSwitcher.config.MysqlSettings
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.sql.Timestamp
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

class MysqlMaintenanceStore(settings: MysqlSettings) : MaintenanceStore {
    private val dataSource: HikariDataSource
    private val cache = ConcurrentHashMap<String, MaintenanceEntry>()

    override val available: Boolean = true

    init {
        val hikari = HikariConfig()
        hikari.poolName = "ServerSwitcher"
        hikari.driverClassName = "com.mysql.cj.jdbc.Driver"
        hikari.jdbcUrl =
            "jdbc:mysql://${settings.host}:${settings.port}/${settings.database}" +
                "?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf8"
        hikari.username = settings.username
        hikari.password = settings.password
        hikari.maximumPoolSize = settings.poolSize
        hikari.minimumIdle = 1
        hikari.connectionTimeout = 8_000
        hikari.initializationFailTimeout = 8_000
        dataSource = HikariDataSource(hikari)
        createTable()
        refreshCache()
    }

    override fun isMaintenance(server: String): Boolean = cache.containsKey(server.lowercase())

    override fun setMaintenance(server: String, enabled: Boolean, setBy: String) {
        val name = server.lowercase()
        if (enabled) {
            val now = Instant.now()
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    """
                    INSERT INTO serverswitcher_maintenance (server_name, set_by, set_at)
                    VALUES (?, ?, ?)
                    ON DUPLICATE KEY UPDATE set_by = VALUES(set_by), set_at = VALUES(set_at)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, name)
                    statement.setString(2, setBy)
                    statement.setTimestamp(3, Timestamp.from(now))
                    statement.executeUpdate()
                }
            }
            cache[name] = MaintenanceEntry(name, setBy, now)
        } else {
            dataSource.connection.use { connection ->
                connection.prepareStatement(
                    "DELETE FROM serverswitcher_maintenance WHERE server_name = ?",
                ).use { statement ->
                    statement.setString(1, name)
                    statement.executeUpdate()
                }
            }
            cache.remove(name)
        }
    }

    override fun list(): Collection<MaintenanceEntry> = cache.values.toList()

    override fun close() {
        dataSource.close()
    }

    private fun createTable() {
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS serverswitcher_maintenance (
                      server_name VARCHAR(64) NOT NULL PRIMARY KEY,
                      set_by VARCHAR(64) NOT NULL,
                      set_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                    )
                    """.trimIndent(),
                )
            }
        }
    }

    private fun refreshCache() {
        cache.clear()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT server_name, set_by, set_at FROM serverswitcher_maintenance",
            ).use { statement ->
                statement.executeQuery().use { result ->
                    while (result.next()) {
                        val name = result.getString("server_name").lowercase()
                        val setAt = result.getTimestamp("set_at")?.toInstant() ?: Instant.now()
                        cache[name] = MaintenanceEntry(
                            server = name,
                            setBy = result.getString("set_by") ?: "unknown",
                            setAt = setAt,
                        )
                    }
                }
            }
        }
    }
}
