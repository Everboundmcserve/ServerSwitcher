package com.owenqwen.serverSwitcher.storage

import com.owenqwen.serverSwitcher.ServerSwitcher

class MaintenanceService(
    private val plugin: ServerSwitcher,
    private val store: () -> MaintenanceStore,
) {
    fun state(server: String): MaintenanceState {
        val pinned = plugin.config.server(server)?.maintenance
        if (pinned != null) {
            return MaintenanceState(pinned, MaintenanceSource.CONFIG)
        }
        return if (store().isMaintenance(server)) {
            MaintenanceState(true, MaintenanceSource.STORAGE)
        } else {
            MaintenanceState(false, MaintenanceSource.NONE)
        }
    }

    fun isMaintenance(server: String): Boolean = state(server).enabled
}
