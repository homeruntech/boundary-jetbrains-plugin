package com.homeruntech.boundary.session

import com.homeruntech.boundary.client.BoundaryCli
import com.homeruntech.boundary.client.BoundaryException
import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.CommandEnvironment
import com.homeruntech.boundary.client.LaunchSpec
import com.homeruntech.boundary.client.ProcessLauncher
import com.homeruntech.boundary.client.ResponsePart
import com.homeruntech.boundary.client.SystemProcessLauncher
import com.homeruntech.boundary.fake.FakeBoundaryScript
import com.homeruntech.boundary.fake.FakeResponse
import com.homeruntech.boundary.fake.FakeStartup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class SessionRegistryTest {
    @get:Rule
    val temp = TemporaryFolder.builder().assureDeletion().build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val children = CopyOnWriteArrayList<Process>()
    private val failures = CopyOnWriteArrayList<String>()
    private val request = SessionRequest("source", CONTROLLER, Path.of("boundary"), "ttcp_ABCDEFGHIJ", null, null)
    private val clock = object : Clock() {
        private val now = MutableStateFlow(Instant.parse("2026-12-18T12:00:00Z"))
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(instant(), zone)
        override fun instant(): Instant = now.value

        suspend fun await(deadline: Instant) {
            now.first { !it.isBefore(deadline) }
        }

        fun advance(seconds: Long) {
            now.value = instant().plusSeconds(seconds)
        }
    }
    private lateinit var fake: FakeBoundaryScript.Run
    private lateinit var registry: SessionRegistry

    @After
    fun cleanup() = runBlocking {
        try {
            if (::registry.isInitialized) registry.shutdown()
            assertFalse("Leaked fake process", children.any { it.isAlive })
        } finally {
            scope.cancel()
            children.filter { it.isAlive }.forEach { it.destroyForcibly().waitFor(5, TimeUnit.SECONDS) }
        }
    }

    @Test
    fun secondConnectionSharesSession() = runBlocking {
        setup()
        val first = lease()
        val second = lease()
        assertEquals(FIRST, first.sessionId)
        assertEquals(FIRST, second.sessionId)
        assertEquals(fake.recordedPort(), second.port)
        assertEquals("synthetic-user", second.username)
        assertEquals(1, calls(AUTHORIZE))
        assertEquals(0, fake.acceptedConnections())
    }

    @Test
    fun limitTwoCountsAttempts() = runBlocking {
        setup(limit = 2)
        val a = lease()
        val b = lease()
        assertEquals(FIRST, b.sessionId)
        registry.release(a)
        assertEquals(SECOND, lease().sessionId)
        assertTrue(b.isProxyAlive())
    }

    @Test
    fun failedAttemptUsesBudget() = runBlocking {
        setup(limit = 2)
        val console = Any()
        val active = registry.lease(request, console)
        registry.attach(console, Any())
        val attempt = Any()
        registry.release(registry.lease(request, attempt))
        assertNull(registry.pendingFor(attempt))
        assertNotEquals(active.sessionId, lease().sessionId)
    }

    @Test
    fun nearExpiryTakesNoNewLeases() = runBlocking {
        setup(expiration = clock.instant().plusSeconds(60).toString())
        val old = lease()
        val atThreshold = lease()
        assertEquals(FIRST, atThreshold.sessionId)
        registry.release(atThreshold)
        clock.advance(30)
        assertEquals(SECOND, lease().sessionId)
        assertTrue(old.isProxyAlive())
        registry.release(old)
        assertEquals(listOf(FIRST), cancelled())
    }

    @Test
    fun deadProxyTakesNoNewLeases() = runBlocking {
        setup()
        val old = lease()
        assertTrue(children.single { it.isAlive }.destroyForcibly().waitFor(5, TimeUnit.SECONDS))
        assertFalse(old.isProxyAlive())
        assertEquals(SECOND, lease().sessionId)
        registry.release(old)
        assertEquals(listOf(FIRST), cancelled())
    }

    @Test
    fun lastReleaseCancelsAndStops() = runBlocking {
        setup()
        val lease = lease()
        registry.release(lease)
        val cancel = fake.invocations().last()
        assertEquals(listOf("sessions", "cancel", "-id", FIRST, "-format", "json"), cancel.arguments)
        assertTrue(cancel.controllerMatches)
        assertFalse(lease.isProxyAlive())
    }

    @Test
    fun releaseWithOtherLeasesKeeps() = runBlocking {
        setup()
        val first = lease()
        val second = lease()
        registry.release(first)
        assertTrue(second.isProxyAlive())
        assertTrue(cancelled().isEmpty())
        assertTrue(second.password == PASSWORD)
    }

    @Test
    fun reverseOrderAndDuplicateReleases() = runBlocking {
        setup()
        val first = lease()
        val attempt = Any()
        val second = registry.lease(request, attempt)
        val connection = Any()
        registry.attach(attempt, connection)
        registry.releaseConnection(connection)
        registry.releaseConnection(connection)
        registry.release(second)
        assertTrue(first.isProxyAlive())
        registry.release(first)
        registry.release(first)
        assertEquals(listOf(FIRST), cancelled())
    }

    @Test
    fun replaceGivesNewSessionAndEndsOld() = runBlocking {
        setup()
        val attempt = Any()
        val old = registry.lease(request, attempt)
        val retry = registry.replace(old)
        assertSame(retry, registry.pendingFor(attempt))
        assertEquals(SECOND, retry.sessionId)
        assertFalse(old.isProxyAlive())
        assertEquals(listOf(FIRST), cancelled())
        registry.release(old)
        assertTrue(retry.isProxyAlive())
    }

    @Test
    fun credentialsMissingCancelsSession() = runBlocking {
        setup(authorization = authorization(FIRST).replace("credentials", "missing"))
        expectFailure(BoundaryFailure.Unreadable(ResponsePart.CREDENTIALS)) { lease() }
        assertEquals(listOf(FIRST), cancelled())
        assertEquals(0, calls("connect"))
    }

    @Test
    fun malformedAuthorizationWithIdIsCancelled() = runBlocking {
        setup(authorization = authorization(FIRST).dropLast(3))
        expectFailure(BoundaryFailure.Unreadable(ResponsePart.AUTHORIZATION)) { lease() }
        assertEquals(listOf(FIRST), cancelled())
    }

    @Test
    fun proxyStartFailureCancelsSession() = runBlocking {
        setup(proxy = FakeResponse(stdout = "$TOKEN $PASSWORD"))
        expectFailure(BoundaryFailure.Unreadable(ResponsePart.PROXY_STARTUP)) { lease() }
        assertEquals(listOf(FIRST), cancelled())
        assertFalse(children.any { it.isAlive })
    }

    @Test
    fun proxyTimeoutCancelsSession() = runBlocking {
        setup(proxy = FakeResponse(delayMs = 60_000))
        expectFailure(BoundaryFailure.ProxyStartTimeout) { lease() }
        assertEquals(listOf(FIRST), cancelled())
        assertFalse(children.any { it.isAlive })
    }

    @Test
    fun cancelFailureStillStopsProxy() = runBlocking {
        setup(cancel = FakeResponse(exit = 2))
        val lease = lease()
        registry.release(lease)
        assertFalse(lease.isProxyAlive())
    }

    @Test
    fun cancelRunsOnce() = runBlocking {
        setup()
        val attempt = Any()
        val lease = registry.lease(request, attempt)
        val connection = Any()
        registry.attach(attempt, connection)
        listOf(
            async(Dispatchers.Default) { registry.release(lease) },
            async(Dispatchers.Default) { registry.releaseConnection(connection) },
            async(Dispatchers.Default) { registry.shutdown() },
        ).awaitAll()
        registry.shutdown()
        assertEquals(listOf(FIRST), cancelled())
    }

    @Test
    fun shutdownDuringLeaseEndsBoth() = runBlocking {
        setup(secondDelay = 500)
        val old = lease()
        val opening = async { runCatching { lease(request.copy(targetId = "ttcp_KLMNOPQRST")) } }
        awaitInvocation(AUTHORIZE, 2)
        registry.shutdown()
        assertTrue(opening.await().isFailure)
        assertFalse(old.isProxyAlive())
        assertEquals(listOf(FIRST, SECOND), cancelled().sorted())
        assertFalse(children.any { it.isAlive })
    }

    @Test
    fun leaseAfterShutdownRefused() = runBlocking {
        setup()
        registry.shutdown()
        assertTrue(runCatching { lease() }.isFailure)
        assertEquals(0, calls(AUTHORIZE))
    }

    @Test
    fun concurrentRecordReadersSeeCompleteInvocationsDuringSessionTurnover() = runBlocking {
        setup(limit = 1)
        val first = lease()
        val readers = List(4) {
            async(Dispatchers.IO) {
                withTimeout(30.seconds) {
                    while (cancelled().isEmpty()) {
                        assertEquals(AUTHORIZE, fake.invocations().first().arguments.take(2).joinToString(" "))
                        delay(1)
                    }
                }
            }
        }
        val second = lease()
        registry.release(first)
        readers.awaitAll()
        assertEquals(SECOND, second.sessionId)
        assertEquals(listOf(FIRST), cancelled())
        assertEquals(2, calls(AUTHORIZE))
    }

    @Test
    fun concurrentLeasesForSameDataSourceAuthorizeOnce() = runBlocking {
        setup()
        val leases = List(8) { async(Dispatchers.Default) { lease() } }.awaitAll()
        assertEquals(setOf(FIRST), leases.map { it.sessionId }.toSet())
        assertEquals(1, calls(AUTHORIZE))
    }

    @Test
    fun changedRequestOpensNewSession() = runBlocking {
        val changes = listOf(
            request.copy(targetId = "ttcp_KLMNOPQRST"),
            request.copy(hostId = "hst_ABCDEFGHIJ"),
            request.copy(controller = "https://other.example"),
            request.copy(client = Path.of("another-client")),
            request.copy(fixedPort = freePort()),
        )
        setup(count = changes.size + 1)
        val old = lease()
        val others = changes.map { lease(it) }
        assertEquals(changes.size + 1, (others + old).map { it.sessionId }.distinct().size)
        assertTrue(old.isProxyAlive())
        registry.release(old)
        assertEquals(listOf(FIRST), cancelled())
        assertTrue(others.all { it.isProxyAlive() })
    }

    @Test
    fun overlappingReplacements() = runBlocking {
        setup(count = 3)
        val held = lease()
        val attempts = listOf(Any(), Any())
        val original = attempts.map { registry.lease(request, it) }
        val retries = original.map { async(Dispatchers.Default) { registry.replace(it) } }.awaitAll()
        retries.forEachIndexed { index, retry ->
            assertSame(retry, registry.pendingFor(attempts[index]))
            assertNotEquals(FIRST, retry.sessionId)
            assertTrue(retry.isProxyAlive())
        }
        assertTrue(held.isProxyAlive())
        assertNotEquals(FIRST, lease().sessionId)
        registry.release(held)
        assertEquals(listOf(FIRST), cancelled())
    }

    @Test
    fun exhaustedBudgetThenRetry() = runBlocking {
        setup(limit = 1, count = 3)
        val attempt = Any()
        val original = registry.lease(request, attempt)
        val second = lease()
        val retry = registry.replace(original)
        assertSame(retry, registry.pendingFor(attempt))
        assertNotEquals(FIRST, retry.sessionId)
        assertNotEquals(second.sessionId, retry.sessionId)
        assertTrue(second.isProxyAlive())
        assertEquals(listOf(FIRST), cancelled())
    }

    @Test
    fun fixedPortBusyWhileOlderSessionLives() = runBlocking {
        setup(limit = 2)
        val port = freePort()
        val fixed = request.copy(fixedPort = port)
        val old = lease(fixed)
        val attempt = Any()
        val other = registry.lease(fixed, attempt)
        expectFailure(BoundaryFailure.FixedPortInUse(port)) { lease(fixed) }
        expectFailure(BoundaryFailure.FixedPortInUse(port)) { registry.replace(other) }
        assertNull(registry.pendingFor(attempt))
        assertTrue(old.isProxyAlive())
        assertEquals(1, calls(AUTHORIZE))
        registry.release(old)
        assertEquals(port, lease(fixed).port)
    }

    @Test
    fun cancelledLeaseStillEndsSession() = runBlocking {
        for (command in listOf(AUTHORIZE, "connect")) {
            setup(
                delay = if (command == AUTHORIZE) 500 else 0,
                proxy = FakeResponse(startup = startup(FIRST), delayMs = if (command == "connect") 500 else 0),
            )
            val attempt = Any()
            val opening = launch { registry.lease(request, attempt) }
            awaitInvocation(command)
            opening.cancelAndJoin()
            assertNull(registry.pendingFor(attempt))
            assertEquals(listOf(FIRST), cancelled())
            assertFalse(children.any { it.isAlive })
            registry.shutdown()
        }
    }

    @Test
    fun cancelledRetryWhileWaitingReleasesItsOriginalLease() = runBlocking {
        setup(secondDelay = 500)
        val attempt = Any()
        val original = registry.lease(request, attempt)
        val other = async { lease(request.copy(targetId = "ttcp_KLMNOPQRST")) }
        awaitInvocation(AUTHORIZE, 2)
        val retry = launch(start = CoroutineStart.UNDISPATCHED) { registry.replace(original) }
        retry.cancelAndJoin()
        assertNull(registry.pendingFor(attempt))
        assertFalse(original.isProxyAlive())
        assertTrue(other.await().isProxyAlive())
        assertEquals(listOf(FIRST), cancelled())
    }

    @Test
    fun cancelUsesOpeningClient() = runBlocking {
        setup()
        val original = fake
        val lease = lease()
        fake = FakeBoundaryScript(CONTROLLER, TOKEN).writeTo(temp.newFolder().toPath())
        registry.release(lease)
        assertEquals(listOf("sessions", "cancel", "-id", FIRST, "-format", "json"), original.invocations().last().arguments)
        assertTrue(fake.invocations().isEmpty())
    }

    @Test
    fun cancelFailureReported() = runBlocking {
        setup(cancel = FakeResponse(stderr = "$PASSWORD $TOKEN", exit = 2))
        registry.release(lease())
        assertEquals(listOf(FIRST), failures)
    }

    @Test
    fun lateLoginKeepsItsOriginalSharedSessionWithoutSpendingAnotherAttempt() = runBlocking {
        val deadline = clock.instant().plusSeconds(180)
        setup(limit = 2, awaitDeadline = { clock.await(deadline) })
        val a = Any()
        registry.lease(request, a)
        assertEquals(SessionRegistry.Attachment.ATTACHED, registry.attach(a, a))
        registry.confirm(a)
        val b = Any()
        val second = registry.lease(request, b)
        clock.advance(181)
        withTimeout(5.seconds) { while (registry.pendingFor(b) != null) delay(10) }
        assertEquals(SessionRegistry.Attachment.REATTACHED, registry.attach(b, b))
        registry.confirm(b)
        registry.releaseConnection(a)
        assertTrue(second.isProxyAlive())
        assertEquals(0, second.session.budgetLeft())
        registry.releaseConnection(b)
        assertEquals(listOf(FIRST), cancelled())
    }

    @Test
    fun lateLoginCannotAttachToAReplacementSession() = runBlocking {
        val deadline = clock.instant().plusSeconds(180)
        setup(limit = 1, awaitDeadline = { clock.await(deadline) })
        val attempt = Any()
        registry.lease(request, attempt)
        val next = Any()
        val replacement = registry.lease(request, next)
        assertEquals(SECOND, replacement.sessionId)
        assertEquals(SessionRegistry.Attachment.ATTACHED, registry.attach(next, next))
        clock.advance(181)
        withTimeout(5.seconds) { while (registry.pendingFor(attempt) != null) delay(10) }
        assertEquals(SessionRegistry.Attachment.EXPIRED, registry.attach(attempt, Any()))
        awaitInvocation(CANCEL)
        assertTrue(replacement.isProxyAlive())
    }

    @Test
    fun provisionalReleasedOnlyWhenClosed() = runBlocking {
        setup()
        val attempt = Any()
        val lease = registry.lease(request, attempt)
        val connection = Any()
        registry.attach(attempt, connection)
        assertNull(registry.pendingFor(attempt))
        var checks = 0
        for (answer in listOf(false, null, false, null, true)) {
            clock.advance(10)
            registry.reconcile {
                assertSame(connection, it)
                checks++
                answer
            }
            assertEquals(answer != true, lease.isProxyAlive())
        }
        assertEquals(5, checks)
        assertEquals(listOf(FIRST), cancelled())
    }

    @Test
    fun otherLeasesUnaffected() = runBlocking {
        setup(limit = 1)
        // Distinct IDE objects with equal values must not alias, as attempts or as connections.
        val a = listOf(1)
        val b = listOf(1)
        val first = registry.lease(request, a)
        val second = registry.lease(request, b)
        assertSame(first, registry.pendingFor(a))
        assertSame(second, registry.pendingFor(b))
        registry.attach(a, a)
        registry.attach(b, b)
        registry.reconcile { it === a }
        registry.releaseConnection(a)
        assertEquals(listOf(FIRST), cancelled())
        assertTrue(second.isProxyAlive())
        registry.releaseConnection(b)
        assertFalse(second.isProxyAlive())
    }

    @Test
    fun confirmedReleasedWhenClosed() = runBlocking {
        setup()
        val attempt = Any()
        val lease = registry.lease(request, attempt)
        val connection = Any()
        registry.attach(attempt, connection)
        registry.confirm(connection)
        registry.reconcile { false }
        assertTrue(lease.isProxyAlive())
        registry.reconcile { true }
        assertFalse(lease.isProxyAlive())
    }

    @Test
    fun shutdownIsBounded() = runBlocking {
        setup(limit = 1, cancel = FakeResponse(delayMs = 60_000))
        val first = lease()
        val second = lease()
        val elapsed = measureTime { registry.shutdown() }
        assertTrue("Shutdown took $elapsed", elapsed < 15.seconds)
        assertFalse(first.isProxyAlive())
        assertFalse(second.isProxyAlive())
        assertEquals(listOf(FIRST, SECOND), failures.sorted())
        assertEquals(listOf(FIRST, SECOND), cancelled().sorted())
    }

    @Test
    fun secretsClearedAfterEnd() = runBlocking {
        setup()
        val lease = lease()
        assertTrue(lease.password == PASSWORD)
        assertSanitized(lease.toString())
        registry.release(lease)
        val error = assertThrows(IllegalStateException::class.java) { lease.password }
        assertSanitized(error.stackTraceToString())
        assertSanitized(lease.toString())
        assertSanitized(fake.recordText())
    }

    private fun setup(
        limit: Int = -1,
        expiration: String = EXPIRATION,
        authorization: String = authorization(FIRST, limit, expiration),
        delay: Long = 0,
        secondDelay: Long = 0,
        proxy: FakeResponse = FakeResponse(startup = startup(FIRST)),
        cancel: FakeResponse = FakeResponse(),
        count: Int = 2,
        awaitDeadline: suspend () -> Unit = { delay(180.seconds) },
    ) {
        val script = FakeBoundaryScript(CONTROLLER, TOKEN)
            .respond(AUTHORIZE, FakeResponse(stdout = authorization, delayMs = delay))
            .respond("connect", proxy)
            .respond(CANCEL, cancel)
        for (index in 2..count) {
            val id = "s_${index.toString().padStart(10, '0')}"
            script.respond(AUTHORIZE, FakeResponse(stdout = authorization(id, limit), delayMs = secondDelay))
                .respond("connect", FakeResponse(startup = startup(id)))
                .respond(CANCEL, cancel)
        }
        fake = script.writeTo(temp.newFolder().toPath())
        registry = SessionRegistry({ cli(it) }, clock, scope, awaitDeadline) { failures.add(it) }
    }

    private fun cli(request: SessionRequest): BoundaryCli {
        val launcher = object : ProcessLauncher {
            override fun start(spec: LaunchSpec): Process = SystemProcessLauncher().start(spec).also(children::add)
        }
        return BoundaryCli(fake.executable(), request.controller, launcher, CommandEnvironment(System.getenv() + fake.environment()))
    }

    private suspend fun lease(settings: SessionRequest = request) = registry.lease(settings, Any())

    private fun freePort() = ServerSocket().use {
        it.bind(InetSocketAddress("127.0.0.1", 0))
        it.localPort
    }

    private fun calls(command: String) = fake.invocations().count { it.arguments.joinToString(" ").startsWith(command) }

    private fun cancelled() = fake.invocations().filter { it.arguments.first() == "sessions" }.map { it.arguments[3] }

    private suspend fun awaitInvocation(command: String, count: Int = 1) = withTimeout(30.seconds) {
        while (calls(command) < count) delay(10)
    }

    private suspend fun expectFailure(expected: BoundaryFailure, operation: suspend () -> Unit) {
        try {
            operation()
            throw AssertionError("Expected $expected")
        } catch (error: BoundaryException) {
            assertEquals(expected, error.failure)
            assertSanitized(error.stackTraceToString())
        }
    }

    private fun assertSanitized(text: String) {
        assertFalse(text.contains(PASSWORD))
        assertFalse(text.contains(TOKEN))
    }

    private fun startup(id: String) = FakeStartup(id, EXPIRATION)

    private fun authorization(id: String, limit: Int = -1, expiration: String = EXPIRATION) = """
        {"item":{"session_id":"$id","authorization_token":"$TOKEN","expiration":"$expiration","connection_limit":$limit,
        "credentials":[{"credential":{"username":"synthetic-user","password":"$PASSWORD"}}]}}
    """.trimIndent()

    private companion object {
        const val AUTHORIZE = "targets authorize-session"
        const val CANCEL = "sessions cancel"
        const val CONTROLLER = "https://controller.example"
        const val FIRST = "s_0000000001"
        const val SECOND = "s_0000000002"
        const val EXPIRATION = "2026-12-18T14:00:00Z"
        const val PASSWORD = "SENTINEL-PASSWORD"
        const val TOKEN = "SENTINEL-TOKEN"
    }
}
