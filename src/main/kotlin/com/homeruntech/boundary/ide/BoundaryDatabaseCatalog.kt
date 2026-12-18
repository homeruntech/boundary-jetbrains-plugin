package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.BoundaryFailure
import com.intellij.database.dataSource.DatabaseConnectionCore
import com.intellij.database.dataSource.DatabaseConnectionManager
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal suspend fun loadBoundaryDatabases(project: Project, source: LocalDataSource): List<String> =
    withContext(Dispatchers.IO) {
        val connection = DatabaseConnectionManager.getInstance().build(project, source)
            .setAskPassword(false)
            .create() ?: throw BoundarySqlException(BoundaryFailure.ConnectionFailed(null))
        val databaseConnection = connection.get()
        val registry = service<BoundaryConnections>().registry
        try {
            connection.use {
                coroutineScope {
                    val query = async { databaseConnection.accessibleDatabases() }
                    try {
                        query.await()
                    } catch (cancelled: CancellationException) {
                        // JDBC runs in the IDE's driver JVM and may not observe coroutine cancellation.
                        // Ending this transient source's private session also tears down its proxy.
                        withContext(NonCancellable) { registry.releaseConnection(databaseConnection) }
                        throw cancelled
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { registry.releaseConnection(databaseConnection) }
        }
    }

private suspend fun DatabaseConnectionCore.accessibleDatabases(): List<String> {
    currentCoroutineContext().ensureActive()
    val statement = remoteConnection.createStatement()
    try {
        statement.setQueryTimeout(15)
        val rows = statement.executeQuery("SELECT name FROM sys.databases WHERE HAS_DBACCESS(name) = 1 ORDER BY name")
        try {
            return buildList {
                while (rows.next()) {
                    currentCoroutineContext().ensureActive()
                    add(rows.getString(1))
                }
            }
        } finally {
            rows.close()
        }
    } finally {
        statement.close()
    }
}
