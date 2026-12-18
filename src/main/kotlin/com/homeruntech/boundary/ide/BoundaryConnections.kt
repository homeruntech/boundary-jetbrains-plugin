package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.session.SessionRegistry
import com.intellij.database.dataSource.DatabaseConnectionCore
import com.intellij.database.dataSource.DatabaseConnectionInterceptor.ProtoConnection
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.rmi.ConnectException
import java.rmi.NoSuchObjectException
import java.time.Clock
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class BoundaryConnections internal constructor(
    private val scope: CoroutineScope,
    pendingTimeout: Duration,
    private val provisionalInterval: Duration = 10.seconds,
    private val sweepInterval: Duration = 1.minutes,
    private val probeTimeout: Duration = 5.seconds,
) : Disposable {
    constructor(scope: CoroutineScope) : this(scope, 3.minutes)

    @Volatile
    private var disposing = false
    private val log = Logger.getInstance(BoundaryConnections::class.java)
    private val probing = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<DatabaseConnectionCore, Boolean>()))

    internal val registry = SessionRegistry(
        { BoundaryClients.getInstance().cliAt(it.client, it.controller) },
        Clock.systemUTC(),
        scope,
        awaitPendingDeadline = { delay(pendingTimeout) },
        clearPassword = { (it as ProtoConnection).connectionProperties.remove("password") },
        log = log::info,
    ) { id ->
        log.warn("Boundary session cancellation failed session=$id")
        val app = ApplicationManager.getApplication()
        if (!disposing && scope.isActive && app != null && !app.isDisposed) {
            NotificationGroupManager.getInstance().getNotificationGroup("Boundary") // same group as the settings page
                .createNotification(BoundaryFailure.CancelFailed(id).message(), NotificationType.WARNING).notify(null)
        }
    }

    init {
        monitor(sweepInterval) {
            registry.reconcile(confirmedOnly = true) { closed(it as DatabaseConnectionCore) }
            true
        }
    }

    internal suspend fun connected(attempt: ProtoConnection, connection: DatabaseConnectionCore): Boolean {
        if (registry.attach(attempt, connection) == SessionRegistry.Attachment.EXPIRED) {
            // Database Tools catches handleConnected exceptions. Close the unusable connection
            // before preparation instead of handing it back after its proxy has been stopped.
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    connection.remoteConnection.close()
                } catch (e: Exception) {
                    log.warn("Could not close expired Boundary connection: ${e.javaClass.name}")
                }
            }
            return false
        }
        monitor(provisionalInterval) { registry.checkProvisional(connection) { closed(connection) } }
        return true
    }

    private fun monitor(interval: Duration, check: suspend () -> Boolean) {
        scope.launch(Dispatchers.IO) {
            while (isActive && !disposing) {
                delay(interval)
                try {
                    if (!check()) break
                } catch (failure: Throwable) {
                    if (failure is VirtualMachineError) throw failure
                    currentCoroutineContext().ensureActive()
                    log.warn("Boundary connection check failed: ${failure.javaClass.name}")
                }
            }
        }
    }

    internal fun disconnected(connection: DatabaseConnectionCore) {
        scope.launch { registry.releaseConnection(connection) }
    }

    internal fun abandon(attempt: ProtoConnection) {
        val lease = registry.pendingFor(attempt) ?: return
        attempt.connectionProperties.remove("password")
        scope.launch { registry.release(lease) }
    }

    private suspend fun closed(connection: DatabaseConnectionCore): Boolean? {
        // RMI may ignore interrupt. Bound the wait, and never pile up calls on a hung endpoint.
        if (!probing.add(connection)) return null
        val result = CompletableDeferred<Boolean?>()
        val worker = Thread.startVirtualThread {
            try {
                result.complete(connection.remoteConnection.isClosed)
            } catch (failure: Throwable) {
                if (failure is VirtualMachineError) throw failure
                // Only a vanished endpoint is conclusive. A driver cancellation isn't ours.
                val gone = generateSequence(failure) { it.cause }.take(16).any {
                    it is NoSuchObjectException || it is ConnectException
                }
                result.complete(if (gone) true else null)
            } finally {
                probing.remove(connection)
            }
        }
        return try {
            withTimeoutOrNull(probeTimeout) { result.await() }
        } finally {
            if (!result.isCompleted) worker.interrupt()
        }
    }

    override fun dispose() {
        disposing = true
        runBlocking { registry.shutdown() }
    }
}
