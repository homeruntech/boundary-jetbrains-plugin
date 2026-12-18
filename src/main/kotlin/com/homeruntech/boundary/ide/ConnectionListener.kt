package com.homeruntech.boundary.ide

import com.intellij.database.dataSource.DatabaseConnection
import com.intellij.database.dataSource.DatabaseConnectionManager
import com.intellij.openapi.application.ApplicationManager

class ConnectionListener : DatabaseConnectionManager.Listener {
    override fun connectionChanged(connection: DatabaseConnection, added: Boolean) {
        val connections = ApplicationManager.getApplication().getServiceIfCreated(BoundaryConnections::class.java) ?: return
        if (added) connections.registry.confirm(connection) else connections.disconnected(connection)
    }
}
