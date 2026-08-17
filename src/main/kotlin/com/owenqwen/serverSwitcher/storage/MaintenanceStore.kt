package com.owenqwen.serverSwitcher.storage

import java.time.Instant

data class MaintenanceEntry(
    val server: String,
    val setBy: String,
    val setAt: Instant,
)

enum class MaintenanceSource {
    CONFIG,
    STORAGE,
    NONE,
}

data class MaintenanceState(
    val enabled: Boolean,
    val source: MaintenanceSource,
)

interface MaintenanceStore : AutoCloseable {
    val available: Boolean

    fun isMaintenance(server: String): Boolean

    fun setMaintenance(server: String, enabled: Boolean, setBy: String)

    fun list(): Collection<MaintenanceEntry>
}

class UnavailableMaintenanceStore(private val reason: String) : MaintenanceStore {
    override val available: Boolean = false

    override fun isMaintenance(server: String): Boolean = false

    override fun setMaintenance(server: String, enabled: Boolean, setBy: String) {
        throw IllegalStateException(reason)
    }

    override fun list(): Collection<MaintenanceEntry> = emptyList()

    override fun close() = Unit
}
