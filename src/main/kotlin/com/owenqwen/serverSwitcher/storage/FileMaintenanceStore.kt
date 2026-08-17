package com.owenqwen.serverSwitcher.storage

import org.spongepowered.configurate.yaml.NodeStyle
import org.spongepowered.configurate.yaml.YamlConfigurationLoader
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

class FileMaintenanceStore(private val file: Path) : MaintenanceStore {
    private val entries = ConcurrentHashMap<String, MaintenanceEntry>()
    private val loader = YamlConfigurationLoader.builder()
        .path(file)
        .indent(2)
        .nodeStyle(NodeStyle.BLOCK)
        .build()

    override val available: Boolean = true

    init {
        Files.createDirectories(file.parent)
        if (Files.notExists(file)) {
            save()
        } else {
            load()
        }
    }

    override fun isMaintenance(server: String): Boolean = entries.containsKey(server.lowercase())

    override fun setMaintenance(server: String, enabled: Boolean, setBy: String) {
        val name = server.lowercase()
        if (enabled) {
            entries[name] = MaintenanceEntry(name, setBy, Instant.now())
        } else {
            entries.remove(name)
        }
        save()
    }

    override fun list(): Collection<MaintenanceEntry> = entries.values.toList()

    override fun close() = Unit

    private fun load() {
        val root = loader.load()
        entries.clear()
        root.node("servers").childrenMap().forEach { (key, child) ->
            val name = key.toString().trim().lowercase()
            if (name.isEmpty()) {
                return@forEach
            }
            val setAt = child.node("set-at").string
                ?.let { runCatching { Instant.parse(it) }.getOrNull() }
                ?: Instant.now()
            entries[name] = MaintenanceEntry(
                server = name,
                setBy = child.node("set-by").getString("unknown") ?: "unknown",
                setAt = setAt,
            )
        }
    }

    private fun save() {
        val root = loader.createNode()
        val servers = root.node("servers")
        entries.values.sortedBy { it.server }.forEach { entry ->
            val child = servers.node(entry.server)
            child.node("set-by").set(entry.setBy)
            child.node("set-at").set(entry.setAt.toString())
        }
        loader.save(root)
    }
}
