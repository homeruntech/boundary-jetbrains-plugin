package com.homeruntech.boundary.session

import com.homeruntech.boundary.client.AuthorizationResult
import com.homeruntech.boundary.client.BoundaryCli
import com.homeruntech.boundary.client.BoundaryException
import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.ProxyProcess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.time.Clock
import java.util.IdentityHashMap
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class SessionRegistry(
    private val cliFor: (SessionRequest) -> BoundaryCli,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val awaitPendingDeadline: suspend () -> Unit = { delay(3.minutes) },
    private val clearPassword: (Any) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val onCancelFailed: (sessionId: String) -> Unit,
) {
    // Only acquisition waits on a source mutex. The monitor protects short state transitions,
    // including the non-suspending IDE callbacks; shutdown never queues behind a CLI command.
    private val lock = Any()
    private val sources = mutableMapOf<String, Mutex>()
    private val sessions = mutableSetOf<BoundarySession>()
    private class Pending(val attempt: WeakReference<Any>, val deadline: Job)
    private val pending = mutableMapOf<Lease, Pending>()
    // A timeout releases the claim, but a shared session may still be carrying this login.
    // Keep only a weak attempt identity, and only until that exact session ends.
    private val expired = mutableMapOf<Lease, WeakReference<Any>>()
    private val provisional = IdentityHashMap<Any, Lease>()
    private val confirmed = IdentityHashMap<Any, Lease>()
    private val openings = mutableMapOf<Job, Job>()
    private val ending = mutableMapOf<Job, SessionRequest>()
    private var closed = false

    suspend fun lease(request: SessionRequest, attempt: Any): Lease =
        source(request).withLock { acquire(request, attempt) }

    fun pendingFor(attempt: Any): Lease? = synchronized(lock) {
        pending.entries.firstOrNull { it.value.attempt.get() === attempt }?.key
    }

    // Database Tools can cancel detached JDBC work after the interceptor's job has
    // completed, without either terminal callback. A retry gets its own deadline.
    private fun claim(session: BoundarySession, attempt: Any): Lease {
        expired.values.removeAll { it.get() == null || it.get() === attempt }
        val lease = session.claim()
        val deadline = scope.launch {
            awaitPendingDeadline()
            val abandoned = synchronized(lock) {
                val entry = pending[lease] ?: return@launch
                drop(lease)
                if (lease.session in sessions) expired[lease] = entry.attempt
                entry.attempt.get()
            }
            abandoned?.let(clearPassword)
            log("Pending lease released at deadline session=${lease.sessionId}")
        }
        pending[lease] = Pending(WeakReference(attempt), deadline)
        return lease
    }

    suspend fun replace(lease: Lease): Lease {
        val request = lease.session.request
        // Retire and release before the first cancellable wait, including the source mutex.
        val (attempt, cleanup) = synchronized(lock) {
            ensureOpen()
            val key = checkNotNull(pending[lease]?.attempt?.get())
            lease.session.retired = true
            key to drop(lease)
        }
        if (cleanup != null) withContext(NonCancellable) { cleanup.join() }
        return source(request).withLock { acquire(request, attempt, retry = true) }
    }

    enum class Attachment { ATTACHED, REATTACHED, EXPIRED }

    fun attach(attempt: Any, connection: Any): Attachment = synchronized(lock) {
        check(connection !in provisional && connection !in confirmed)
        val lease = pendingFor(attempt)
        if (lease != null) {
            pending.remove(lease)!!.deadline.cancel()
            provisional[connection] = lease
            return Attachment.ATTACHED
        }
        val late = expired.entries.firstOrNull { it.value.get() === attempt }?.key ?: return Attachment.EXPIRED
        expired.remove(late)
        // Reuse the original lease: this attempt already spent its connection budget.
        late.session.leases.add(late)
        provisional[connection] = late
        Attachment.REATTACHED
    }

    fun confirm(connection: Any) {
        synchronized(lock) {
            provisional.remove(connection)?.let { confirmed[connection] = it }
        }
    }

    suspend fun release(lease: Lease) {
        synchronized(lock) { drop(lease) }?.join()
    }

    private fun drop(lease: Lease): Job? {
        val entry = pending.remove(lease)
        if (entry == null && !provisional.values.remove(lease) && !confirmed.values.remove(lease)) return null
        entry?.deadline?.cancel()
        val session = lease.session
        session.leases.remove(lease)
        return if (session.leases.isEmpty()) end(session) else null
    }

    suspend fun releaseConnection(connection: Any) {
        val lease = synchronized(lock) { provisional[connection] ?: confirmed[connection] } ?: return
        release(lease)
    }

    /** Keep checking only while this same connection is still preparing. */
    suspend fun checkProvisional(connection: Any, isClosed: suspend () -> Boolean?): Boolean {
        val lease = synchronized(lock) { provisional[connection] } ?: return false
        if (isClosed() == true) {
            release(lease)
            log("Provisional lease released on closure evidence session=${lease.sessionId}")
        }
        return synchronized(lock) { provisional[connection] === lease }
    }

    suspend fun reconcile(confirmedOnly: Boolean = false, isClosed: suspend (connection: Any) -> Boolean?) {
        // A remote check can race a disconnect and a new attach. Release only the observed lease.
        val snapshot = synchronized(lock) {
            if (confirmedOnly) confirmed.toList() else provisional.toList() + confirmed.toList()
        }
        for ((connection, lease) in snapshot) {
            if (isClosed(connection) == true) release(lease)
        }
    }

    suspend fun shutdown() {
        val (active, cleaning, abandoned) = synchronized(lock) {
            closed = true
            val attempts = pending.values.mapNotNull {
                it.deadline.cancel()
                it.attempt.get()
            }
            pending.clear()
            provisional.clear()
            confirmed.clear()
            sessions.toList().forEach { end(it) }
            Triple(openings.toMap(), ending.keys.toList(), attempts)
        }
        abandoned.forEach(clearPassword)
        withContext(NonCancellable) {
            withTimeoutOrNull(14.seconds) {
                active.keys.forEach { it.cancel() }
                // An authorization may already be returning an id. Leave time for cancellation
                // and process teardown, even if the controller never responds.
                if (withTimeoutOrNull(2.seconds) { active.values.joinAll() } == null) {
                    active.values.forEach { it.cancel() }
                }
                active.keys.joinAll()
                cleaning.joinAll()
            }
        }
    }

    private fun source(request: SessionRequest) = synchronized(lock) {
        ensureOpen()
        sources.getOrPut(request.dataSourceId) { Mutex() }
    }

    private fun ensureOpen() {
        if (closed) throw CancellationException("Session registry shut down")
    }

    private suspend fun acquire(request: SessionRequest, attempt: Any, retry: Boolean = false): Lease {
        currentCoroutineContext().ensureActive()
        synchronized(lock) {
            ensureOpen()
            check(pendingFor(attempt) == null)
            if (!retry) {
                sessions.firstOrNull { it.request == request && it.accepts(clock.instant()) }?.let {
                    return claim(it, attempt)
                }
            }
            request.fixedPort?.let { port ->
                if (sessions.any { it.request.dataSourceId == request.dataSourceId && it.proxy.port == port && it.proxy.isAlive() } ||
                    ending.values.any { it.dataSourceId == request.dataSourceId && it.fixedPort == port }
                ) {
                    throw BoundaryException(BoundaryFailure.FixedPortInUse(port))
                }
            }
        }
        return open(request, attempt)
    }

    private suspend fun open(request: SessionRequest, attempt: Any): Lease = coroutineScope {
        val cli = cliFor(request)
        val opening = coroutineContext.job
        val authorization = synchronized(lock) {
            ensureOpen()
            scope.async(start = CoroutineStart.LAZY) {
                runCatching { cli.authorizeSession(request.targetId, request.hostId) }
            }.also { openings[opening] = it }
        }
        var id: String? = null
        var proxy: ProxyProcess? = null
        try {
            // Losing the command's result to prompt caller cancellation would lose the only
            // copy of the id. Proxy startup, by contrast, is safe to interrupt once we own it.
            val result = withContext(NonCancellable) { authorization.await() }.getOrThrow()
            val credentials = when (result) {
                is AuthorizationResult.Unusable -> {
                    id = result.sessionId
                    throw BoundaryException(BoundaryFailure.Unreadable(result.part))
                }
                is AuthorizationResult.Usable -> result.authorization
            }
            id = credentials.sessionId
            ensureActive()
            proxy = cli.startProxy(credentials, request.fixedPort)
            val session = BoundarySession(request, cli, credentials, proxy)
            log("Boundary session opened ${proxy.details(request)}")
            synchronized(lock) {
                ensureOpen()
                ensureActive()
                check(pendingFor(attempt) == null)
                sessions.add(session)
                id = null // The live session now owns cleanup.
                val lease = claim(session, attempt)
                // Cancellation can still win between publication and coroutineScope returning.
                opening.invokeOnCompletion { cause ->
                    if (cause != null) synchronized(lock) { drop(lease) }
                }
                lease
            }
        } finally {
            id?.let { sessionId ->
                val cleanup = synchronized(lock) { cancel(request, cli, sessionId, proxy) }
                withContext(NonCancellable) { cleanup.join() }
            }
            synchronized(lock) { openings.remove(opening) }
        }
    }

    private fun end(session: BoundarySession): Job {
        sessions.remove(session)
        expired.keys.removeAll { it.session === session }
        session.end()
        return cancel(session.request, session.cli, session.proxy.sessionId, session.proxy)
    }

    // authorizeSession and parseProxyStartup validate the identifiers before publication.
    private fun ProxyProcess.details(request: SessionRequest) =
        "session=$sessionId target=${request.targetId} port=$port pid=$pid"

    private fun cancel(request: SessionRequest, cli: BoundaryCli, id: String, proxy: ProxyProcess?): Job {
        val cleanup = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable + Dispatchers.IO) {
                val cancelled = try {
                    cli.cancelSession(id)
                } finally {
                    proxy?.stop()
                }
                if (proxy != null) {
                    log("Boundary session ended ${proxy.details(request)} cancelled=$cancelled")
                }
                if (!cancelled) onCancelFailed(id)
            }
        }
        ending[cleanup] = request
        cleanup.invokeOnCompletion { synchronized(lock) { ending.remove(cleanup) } }
        return cleanup
    }
}
