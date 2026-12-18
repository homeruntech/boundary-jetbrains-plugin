package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.LaunchSpec
import com.homeruntech.boundary.client.ProcessLauncher
import com.homeruntech.boundary.client.SystemProcessLauncher
import com.homeruntech.boundary.fake.ExitedProcess
import com.homeruntech.boundary.fake.FakeBoundaryScript
import com.homeruntech.boundary.fake.FakeResponse
import com.homeruntech.boundary.fake.FakeStartup
import com.homeruntech.boundary.fake.javaExecutable
import com.homeruntech.boundary.testing.RecordingDriver
import com.intellij.database.access.DatabaseCredentials
import com.intellij.database.console.JdbcDriverManager
import com.intellij.database.dataSource.DatabaseAuthProvider
import com.intellij.database.dataSource.DatabaseAuthProvider.ApplicabilityLevel
import com.intellij.database.dataSource.DatabaseConnection
import com.intellij.database.dataSource.DatabaseConnectionInterceptor
import com.intellij.database.dataSource.DatabaseConnectionInterceptor.ProtoConnection
import com.intellij.database.dataSource.DatabaseConnectionPoint
import com.intellij.database.dataSource.DataSourceSshTunnelConfiguration
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.database.dataSource.LocalDataSourceManager
import com.intellij.database.remote.jdbc.RemoteConnection
import com.intellij.database.remote.jdbc.RemoteDriver
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Computable
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.LoggedErrorProcessor
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

internal const val MICROSOFT = "com.microsoft.sqlserver.jdbc.SQLServerDriver"
internal const val URL = "jdbc:sqlserver://example.invalid;databaseName=master"
internal const val TARGET = "ttcp_0000000001"
internal const val TOKEN = "SENTINEL-AUTHORIZATION"
private const val CONTROLLER = "https://test.example.invalid"
private const val EXPIRATION = "2099-01-01T00:00:00Z"

abstract class DatabaseTest : BasePlatformTestCase() {
    override fun runInDispatchThread() = false

    override fun setUp() {
        val ignoreMissingGroup = object : LoggedErrorProcessor() {
            override fun processError(category: String, message: String, details: Array<out String>, t: Throwable?): Set<Action> =
                if (message.contains("\"Internal.Java\" isn't registered")) emptySet()
                else super.processError(category, message, details, t)
        }
        LoggedErrorProcessor.executeWith<Exception>(ignoreMissingGroup) { super.setUp() }
    }

    protected fun provider(): DatabaseAuthProvider {
        val registered = DatabaseConnectionInterceptor.EP_NAME.extensionList.filterIsInstance<DatabaseAuthProvider>()
            .singleOrNull { it.getId() == "boundary" }
        assertNotNull("Boundary provider must be registered", registered)
        return checkNotNull(registered)
    }

    protected fun await(seconds: Long = 30, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Condition was not met within $seconds s" }
            Thread.sleep(30)
        }
    }
}

abstract class FakeDatabaseTest(private val completeCliCommandsInProcess: Boolean = false) : DriverTest() {
    protected lateinit var script: FakeBoundaryScript.Run
    protected val probes = AtomicInteger()
    protected val proxies = CopyOnWriteArrayList<Process>()
    private val directory by lazy { Files.createTempDirectory("boundary-fake") }

    protected fun installFake(
        forwardTo: Int? = null,
        guard: EnvironmentGuard = IdeEnvironmentGuard(),
        completeInProcess: Boolean = completeCliCommandsInProcess,
        before: FakeBoundaryScript.() -> Unit = {},
    ) {
        val plan = FakeBoundaryScript(CONTROLLER, TOKEN).apply(before)
        for (i in 1..2) {
            val id = "s_000000000$i"
            plan.respond("targets authorize-session", FakeResponse(
                """{"item":{"session_id":"$id","authorization_token":"$TOKEN","expiration":"$EXPIRATION",
                   "connection_limit":-1,"credentials":[{"credential":{"username":"synthetic-user-$i",
                   "password":"SENTINEL-PASSWORD-$i"}}]}}""",
            ))
            plan.respond("connect", FakeResponse(startup = FakeStartup(id, EXPIRATION), forwardTo = forwardTo))
            plan.respond("sessions cancel", FakeResponse("{}"))
        }
        script = plan.writeTo(directory)
        val launcher = object : ProcessLauncher {
            override fun start(spec: LaunchSpec): Process {
                if (spec.command.last() == "version") {
                    probes.incrementAndGet()
                    return ExitedProcess("Version Number: 0.21.3\n")
                }
                if (completeInProcess && spec.command[1] != "connect") return script.completeCommand(spec)
                val command = script.executable() + spec.command.drop(1)
                return SystemProcessLauncher().start(LaunchSpec(command, spec.environment + script.environment())).also {
                    if (spec.command[1] == "connect") proxies.add(it)
                }
            }
        }
        val clients = BoundaryClients(
            { BoundarySettings.State(clientPath = javaExecutable().toString(), controllerAddress = CONTROLLER) },
            guard, launcher, emptyMap(),
            { testLocatorEnvironment(SystemLocatorEnvironment(it), setOf(javaExecutable())) }, { null },
        )
        ApplicationManager.getApplication().replaceService(BoundaryClients::class.java, clients, testRootDisposable)
    }

    protected fun cancelled() = script.invocations().filter { it.arguments.take(2) == listOf("sessions", "cancel") }
        .map { it.arguments[3] }

    // Proxy startup and shutdown still involve a child JVM on every platform.
    protected fun awaitStopped(count: Int = 1, seconds: Long = 30) {
        await(seconds) {
            val listeners = script.listeners()
            listeners.size == count && proxies.size == count && proxies.none { it.isAlive } &&
                cancelled().sorted() == listeners.map { it.sessionId }.sorted()
        }
    }

    override fun tearDown() {
        try {
            proxies.filter { it.isAlive }.forEach { it.destroyForcibly().waitFor(5, TimeUnit.SECONDS) }
            if (::script.isInitialized) directory.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }
}

class BoundaryAuthProviderTest : FakeDatabaseTest(completeCliCommandsInProcess = true) {
    private lateinit var auth: DatabaseAuthProvider
    private val login = SQLException("SENTINEL-PASSWORD-1", "28000")
    private val events = ConnectionListener()

    override fun setUp() {
        super.setUp()
        auth = provider()
        ds = LocalDataSource.create("Synthetic", MICROSOFT, URL, null)
        ds.authProviderId = "boundary"
        ds.setAdditionalProperty("boundary.targetId", TARGET)
    }

    private fun proto(driver: RemoteDriver? = null, source: DatabaseConnectionPoint = ds): ProtoConnection {
        var url = source.dataSource.url
        val properties = mutableMapOf("UserName" to "old", "PORT" to "1234")
        return stub { method, args ->
            when (method) {
                "getConnectionPoint" -> source
                "getUrl" -> url
                "setUrl" -> { url = args.first() as String }
                "getConnectionProperties" -> properties
                "getProject" -> project
                "getDriver" -> driver
                else -> error(method)
            }
        }
    }

    private fun connection(closed: () -> Boolean = { false }): DatabaseConnection {
        val remote = stub<RemoteConnection> { method, _ -> check(method == "isClosed"); closed() }
        return stub { method, _ ->
            when (method) {
                "getRemoteConnection" -> remote
                "getConnectionPoint" -> ds
                else -> error(method)
            }
        }
    }

    private fun fails(expected: BoundaryFailure, action: suspend () -> Unit) {
        val failure = try {
            runBlocking { action() }
            error("Expected a terminal SQLException")
        } catch (e: SQLException) {
            e
        }
        assertTrue(failure is BoundarySqlException)
        assertEquals("08001", failure.sqlState)
        assertNull(failure.cause)
        assertEquals(expected.message(), failure.message)
    }

    private fun applicable() = auth.getApplicability(ds, ApplicabilityLevel.APPLICABLE) == ApplicabilityLevel.Result.APPLICABLE

    fun testApplicableForSqlServerOnly() {
        ds.authProviderId = "user-pass"
        assertTrue(applicable())
        ds.driverClass = "net.sourceforge.jtds.jdbc.Driver"
        assertTrue(applicable())
        ds.driverClass = "com.jetbrains.jdbc.sqlserver.SqlServerDriver"
        assertTrue(applicable())
        ds.driverClass = "org.postgresql.Driver"
        assertFalse(applicable())
    }

    fun testApplicableWhenAlreadyBoundary() {
        ds.driverClass = "org.postgresql.Driver"
        ds.url = "jdbc:postgresql://example.invalid"
        assertTrue(applicable())
        fails(BoundaryFailure.UnsupportedDriver("selected")) { auth.interceptConnection(proto(), false) }
    }

    fun testMissingTargetIdRefuses() {
        ds.setAdditionalProperty("boundary.targetId", "")
        fails(BoundaryFailure.MissingTarget) { auth.interceptConnection(proto(), false) }
    }

    fun testJtdsRequiresItsSqlServerUrlAndRoutesCredentialsAsProperties() {
        ds.driverClass = "net.sourceforge.jtds.jdbc.Driver"
        ds.url = "jdbc:jtds:sybase://host"
        fails(BoundaryFailure.UnsupportedDriver("selected")) { auth.interceptConnection(proto(), false) }
        installFake(completeInProcess = false)
        ds.url = "jdbc:jtds:sqlserver://host/test;ssl=authenticate"
        val attempt = proto(stub<RemoteDriver> { method, _ ->
            check(method == "shouldInitLogConnectionProperties")
            false
        })
        assertTrue(runBlocking { auth.interceptConnection(attempt, false) })
        try {
            assertEquals("jdbc:jtds:sqlserver://127.0.0.1:${script.recordedPort()}/test;ssl=require", attempt.url)
            assertEquals("synthetic-user-1", attempt.connectionProperties["user"])
            assertTrue(attempt.connectionProperties["password"] == "SENTINEL-PASSWORD-1")
        } finally {
            terminate(attempt)
        }
    }

    fun testJtdsRefusesLoggingOnAReusedDriverBeforeAuthorization() {
        installFake()
        val jtds = ds
        jtds.driverClass = "net.sourceforge.jtds.jdbc.Driver"
        jtds.url = "jdbc:jtds:sqlserver://host"
        // Exercise the actual Database Tools process initializer without sending any login.
        configure(RecordingDriver::class.java.name, System.getProperty("boundary.recording.jar"), TARGET)
        ds.setAdditionalProperty("JdbcLog.Enabled", "true")
        ds.setAdditionalProperty("JdbcLog.Config", ".level=OFF")
        val drivers = JdbcDriverManager.getDriverManager(project)
        val driver = ProgressManager.getInstance().runProcess(Computable {
            drivers.getDriver(ds, drivers.getDefaultRunConfiguration(ds, DatabaseCredentials.getInstance()))
        }, EmptyProgressIndicator())
        ds.setAdditionalProperty("JdbcLog.Enabled", null)
        ds.setAdditionalProperty("JdbcLog.Config", null)
        assertTrue(driver.shouldInitLogConnectionProperties())
        fails(BoundaryFailure.JtdsLoggingUnsafe) { auth.interceptConnection(proto(driver, jtds), false) }
        assertTrue(script.invocations().isEmpty())
    }

    fun testJtdsRequiresLoggingToBeOffOnBothSourceAndDriver() {
        installFake()
        ds.driverClass = "net.sourceforge.jtds.jdbc.Driver"
        ds.url = "jdbc:jtds:sqlserver://host"
        fails(BoundaryFailure.JtdsLoggingUnsafe) { auth.interceptConnection(proto(), false) }
        ds.setAdditionalProperty("JdbcLog.Enabled", "true")
        val driver = stub<RemoteDriver> { _, _ -> false }
        fails(BoundaryFailure.JtdsLoggingUnsafe) { auth.interceptConnection(proto(driver), false) }
        assertTrue(script.invocations().isEmpty())
    }

    fun testSshTunnelRefusedBeforeAuthorization() {
        installFake()
        ds.sshConfiguration = DataSourceSshTunnelConfiguration(true, "synthetic", 0)
        val attempt = proto()
        try {
            val problem = runCatching { runBlocking { auth.interceptConnection(attempt, false) } }.exceptionOrNull()
            assertTrue(problem is BoundarySqlException)
            assertEquals(
                "This data source uses an SSH tunnel, which Boundary replaces. Turn off SSH/SSL tunneling for this data source.",
                problem?.message,
            )
            assertEquals(0, probes.get())
            assertTrue(script.invocations().isEmpty())
        } finally {
            if ("password" in attempt.connectionProperties) terminate(attempt)
        }
    }

    fun testDesktopControllerReadLeavesInterceptorThread() {
        val caller = Thread.currentThread()
        var readOn: Thread? = null
        val clients = BoundaryClients(
            { BoundarySettings.State() }, IdeEnvironmentGuard(), RecordingLauncher(), emptyMap(),
            { testLocatorEnvironment(SystemLocatorEnvironment(it), emptySet()) },
            { readOn = Thread.currentThread(); null },
        )
        ApplicationManager.getApplication().replaceService(BoundaryClients::class.java, clients, testRootDisposable)
        fails(BoundaryFailure.NoController) { auth.interceptConnection(proto(), false) }
        assertNotNull(readOn)
        assertNotSame(caller, readOn)
    }

    fun testControllerMismatchRefusesWithoutLaunch() {
        installFake()
        ds.setAdditionalProperty("boundary.controller", "https://other.example.invalid")
        fails(BoundaryFailure.ControllerMismatch) { auth.interceptConnection(proto(), false) }
        assertEquals(0, probes.get())
        assertTrue(script.invocations().isEmpty())
    }

    private fun open(): ProtoConnection = proto().also { assertTrue(runBlocking { auth.interceptConnection(it, false) }) }

    private fun terminate(proto: ProtoConnection) {
        fails(BoundaryFailure.ConnectionFailed(null)) { auth.handleNullConnection(proto, false, 0, project) }
        assertFalse(proto.connectionProperties.containsKey("password"))
    }

    fun testInterceptRoutesAndReturnsTrue() {
        installFake()
        val proto = open()
        try {
            assertEquals("jdbc:sqlserver://127.0.0.1:${script.recordedPort()};databaseName=master;trustServerCertificate=true",
                proto.url)
            val properties = proto.connectionProperties
            assertFalse("PORT" in properties || "UserName" in properties)
            assertEquals("synthetic-user-1", properties["user"])
            assertTrue(properties["password"] == "SENTINEL-PASSWORD-1")
        } finally {
            terminate(proto)
        }
    }

    private fun fallback(matches: Int) {
        ds.setAdditionalProperty("boundary.scopeName", "Test")
        ds.setAdditionalProperty("boundary.targetName", "DB")
        val items = (1..matches).joinToString(",") {
            """{"name":"DB","scope_id":"p_0000000001","type":"tcp","id":"ttcp_000000000${it + 1}",
                "authorized_actions":["authorize-session"]}"""
        }
        installFake {
            respond("targets authorize-session", FakeResponse("""{"api_error":{"kind":"NotFound"}}""", exit = 2))
            respond("scopes list", FakeResponse("""{"items":[{"id":"p_0000000001","name":"Test"}]}"""))
            respond("targets list", FakeResponse("""{"items":[$items]}"""))
        }
    }

    fun testNotFoundFallsBackToScopeAndNameOnce() {
        fallback(1)
        val manager = LocalDataSourceManager.getInstance(project)
        val app = ApplicationManager.getApplication()
        app.invokeAndWait { manager.addDataSource(ds) }
        try {
            val before = ds.modificationCount
            terminate(open())
            app.invokeAndWait {
                assertEquals("ttcp_0000000002", ds.getAdditionalProperty("boundary.targetId"))
                assertTrue(ds.modificationCount > before)
            }
        } finally {
            app.invokeAndWait { manager.removeDataSource(ds) }
        }
        assertEquals(listOf(TARGET, "ttcp_0000000002"), script.invocations()
            .filter { it.arguments[1] == "authorize-session" }.map { it.arguments[3] })
        assertEquals(1, script.invocations().count { it.arguments.take(2) == listOf("targets", "list") })
    }

    fun testFallbackDoesNotModifyADetachedSource() {
        fallback(1)
        terminate(open())
        ApplicationManager.getApplication().invokeAndWait {
            assertEquals(TARGET, ds.getAdditionalProperty("boundary.targetId"))
        }
    }

    fun testFallbackKeepsANewerTargetSelection() {
        fallback(1)
        val manager = LocalDataSourceManager.getInstance(project)
        val app = ApplicationManager.getApplication()
        val snapshot = object : DatabaseConnectionPoint by ds {
            override fun getAdditionalProperty(key: String): String? =
                if (key == "boundary.targetId") TARGET else ds.getAdditionalProperty(key)
        }
        app.invokeAndWait {
            ds.setAdditionalProperty("boundary.targetId", "ttcp_0000000003")
            manager.addDataSource(ds)
        }
        try {
            val attempt = proto(source = snapshot)
            assertTrue(runBlocking { auth.interceptConnection(attempt, false) })
            terminate(attempt)
            app.invokeAndWait { assertEquals("ttcp_0000000003", ds.getAdditionalProperty("boundary.targetId")) }
        } finally {
            app.invokeAndWait { manager.removeDataSource(ds) }
        }
    }

    fun testSignedOutOffersOneSignInNotification() {
        val signedOut = FakeResponse("""{"status_code":401,"api_error":{"kind":"Unauthenticated"}}""", exit = 1)
        installFake { respond("targets authorize-session", signedOut, signedOut) }
        val shown = CopyOnWriteArrayList<Notification>()
        project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) {
                if (notification.groupId == "Boundary") shown.add(notification)
            }
        })
        try {
            fails(BoundaryFailure.SignedOut) { auth.interceptConnection(proto(), false) }
            fails(BoundaryFailure.SignedOut) { auth.interceptConnection(proto(), true) }
            await { shown.isNotEmpty() }
            Thread.sleep(300)
            val notification = shown.single()
            assertEquals(BoundaryFailure.SignedOut.message(), notification.content)
            assertEquals(listOf("Sign in"), notification.actions.map { it.templatePresentation.text })
        } finally {
            shown.forEach(Notification::expire)
        }
    }

    fun testAmbiguousTargetRefuses() {
        fallback(2)
        fails(BoundaryFailure.TargetNotFound) { auth.interceptConnection(proto(), false) }
        assertEquals(TARGET, ds.getAdditionalProperty("boundary.targetId"))
    }

    fun testMalformedIdDoesNotStartDiscovery() {
        fallback(1)
        ds.setAdditionalProperty("boundary.targetId", "not-an-id")
        val proto = proto()
        try {
            fails(BoundaryFailure.TargetNotFound) { auth.interceptConnection(proto, false) }
        } finally {
            if ("password" in proto.connectionProperties) terminate(proto)
        }
        assertTrue(script.invocations().isEmpty())
    }

    fun testCancelledAttemptClearsPasswordAndReleasesSession() {
        installFake()
        val proto = proto()
        try {
            runBlocking {
                assertTrue(auth.interceptConnection(proto, false))
                throw CancellationException("Cancelled before JDBC")
            }
        } catch (_: CancellationException) {
            awaitStopped()
            assertFalse("password" in proto.connectionProperties)
        }
    }

    fun testDisposeCancelsAfterProductModeBecomesUnavailable() {
        var disposing = false
        val guard = IdeEnvironmentGuard({ check(!disposing); false }, { check(!disposing); false })
        installFake(guard = guard)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val owner = BoundaryConnections(scope)
        ApplicationManager.getApplication().replaceService(BoundaryConnections::class.java, owner, testRootDisposable)
        val attempt = open()
        disposing = true
        scope.cancel()
        owner.dispose()
        assertEquals(listOf("s_0000000001"), cancelled())
        assertFalse(proxies.single().isAlive)
        assertFalse("password" in attempt.connectionProperties)
        assertNull(guard.check())
    }

    fun testProfileRefusalEndsSession() {
        installFake()
        ds.url = "$URL;integratedSecurity=true"
        fails(BoundaryFailure.UnsupportedSqlServerSetting("integratedSecurity")) {
            auth.interceptConnection(proto(), false)
        }
        awaitStopped()
    }

    fun testRetryRewritesSameProto() = retry { RuntimeException(login) }

    fun testDeadProxyRetriesWithoutLoginFailure() = retry {
        assertTrue(proxies.single().destroyForcibly().waitFor(5, TimeUnit.SECONDS))
        SQLException("Synthetic connection failure", "08006")
    }

    private fun retry(failure: () -> Throwable) {
        installFake()
        val proto = open()
        assertTrue(runBlocking { auth.handleConnectionFailure(proto, failure(), false, 0) })
        try {
            val second = script.listeners()[1]
            assertTrue(proto.url.startsWith("jdbc:sqlserver://127.0.0.1:${second.port};"))
            assertEquals("synthetic-user-2", proto.connectionProperties["user"])
            assertTrue(proto.connectionProperties["password"] == "SENTINEL-PASSWORD-2")
        } finally {
            terminate(proto)
        }
        awaitStopped(2)
    }

    fun testSecondFailureThrows() {
        installFake()
        val proto = open()
        assertTrue(runBlocking { auth.handleConnectionFailure(proto, login, false, 0) })
        fails(BoundaryFailure.RetryExhausted) { auth.handleConnectionFailure(proto, login, false, 1) }
        assertFalse("password" in proto.connectionProperties)
        awaitStopped(2)
    }

    fun testOtherFailureThrowsWithoutRetry() {
        installFake(completeInProcess = false)
        val proto = open()
        fails(BoundaryFailure.ConnectionFailed("42000")) {
            auth.handleConnectionFailure(proto, SQLException(TOKEN, "42000"), false, 0)
        }
        assertFalse("password" in proto.connectionProperties)
        awaitStopped()
    }

    fun testNullConnectionThrows() {
        installFake()
        terminate(open())
        awaitStopped()
    }

    fun testUnexpectedFailureLogsStackWithoutThrowableMessages() {
        val warnings = mutableListOf<String>()
        val capture = object : LoggedErrorProcessor() {
            override fun processWarn(category: String, message: String, t: Throwable?): Boolean {
                if ("BoundaryAuthProvider" in category) warnings.add(message + t?.stackTraceToString().orEmpty())
                return super.processWarn(category, message, t)
            }
        }
        val broken = stub<ProtoConnection> { method, _ ->
            if (method == "getConnectionProperties") mutableMapOf<String, String>()
            else throw AssertionError(TOKEN, IllegalStateException("SENTINEL-PASSWORD-1"))
        }
        LoggedErrorProcessor.executeWith<Exception>(capture) {
            fails(BoundaryFailure.ConnectionFailed(null)) { auth.interceptConnection(broken, false) }
        }
        val warning = warnings.single()
        assertTrue("java.lang.AssertionError" in warning && "BoundaryAuthProvider.kt:" in warning)
        assertFalse(TOKEN in warning || "SENTINEL-PASSWORD-1" in warning)
    }

    private fun attach(connection: DatabaseConnection) {
        val proto = open()
        runBlocking { auth.handleConnected(connection, proto) }
        assertFalse("password" in proto.connectionProperties)
    }

    fun testLateSuccessClosesWhenTheOriginalSessionAlreadyEnded() {
        installFake()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        Disposer.register(testRootDisposable) { scope.cancel() }
        ApplicationManager.getApplication().replaceService(
            BoundaryConnections::class.java, BoundaryConnections(scope, 500.milliseconds), testRootDisposable,
        )
        val attempt = open()
        awaitStopped()
        var closed = false
        val remote = stub<RemoteConnection> { method, _ -> check(method == "close"); closed = true }
        val connection = stub<DatabaseConnection> { method, _ -> check(method == "getRemoteConnection"); remote }
        runBlocking { auth.handleConnected(connection, attempt) }
        assertTrue(closed)
    }

    fun testHandleConnectedAttachesProvisional() {
        installFake()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        Disposer.register(testRootDisposable) { scope.cancel() }
        ApplicationManager.getApplication().replaceService(
            BoundaryConnections::class.java,
            BoundaryConnections(scope, 3.minutes, provisionalInterval = 100.milliseconds),
            testRootDisposable,
        )
        val checks = AtomicInteger()
        attach(connection {
            if (checks.incrementAndGet() == 1) throw java.rmi.RemoteException("Inconclusive")
            true
        })
        awaitStopped(seconds = 25)
        assertEquals(2, checks.get())
    }

    fun testProvisionalCheckSurvivesBlockedAndThrowingDriver() {
        installFake()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        Disposer.register(testRootDisposable) { scope.cancel() }
        val owner = BoundaryConnections(scope, 3.minutes, 100.milliseconds, 100.milliseconds, 300.milliseconds)
        ApplicationManager.getApplication().replaceService(BoundaryConnections::class.java, owner, testRootDisposable)
        val unblock = CountDownLatch(1)
        val checks = AtomicInteger()
        val preparing = connection {
            when (checks.incrementAndGet()) {
                1 -> { unblock.await(); false }
                2 -> throw CancellationException("Driver cancelled its own check")
                else -> true
            }
        }
        attach(preparing)
        try {
            awaitStopped(seconds = 10)
            assertEquals(3, checks.get())
        } finally {
            unblock.countDown()
            events.connectionChanged(preparing, false)
        }
    }

    fun testListenerAddedConfirms() {
        installFake()
        val confirmed = connection()
        attach(confirmed)
        events.connectionChanged(confirmed, true)
        val registry = service<BoundaryConnections>().registry
        assertFalse(runBlocking { registry.checkProvisional(confirmed) { error("Already confirmed") } })
        assertTrue(cancelled().isEmpty())
        events.connectionChanged(confirmed, false)
        awaitStopped()
    }

    fun testListenerReleasesExactConnection() {
        installFake()
        val first = connection()
        val second = connection()
        for (c in listOf(first, second)) {
            attach(c)
            events.connectionChanged(c, true)
        }
        events.connectionChanged(first, false)
        events.connectionChanged(first, false)
        assertTrue(cancelled().isEmpty())
        events.connectionChanged(second, false)
        awaitStopped()
    }

    fun testSecretsNotInPersistedProperties() {
        installFake(completeInProcess = false)
        val proto = open()
        try {
            assertEquals(setOf("boundary.targetId"), ds.additionalPropertiesNames)
            assertEquals(TARGET, ds.getAdditionalProperty("boundary.targetId"))
            assertFalse("password" in ds.driverProperties)
            assertEquals(URL, ds.url)
        } finally {
            terminate(proto)
        }
    }
}

private inline fun <reified T> stub(crossinline answer: (String, Array<out Any?>) -> Any?): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { instance, method, args ->
        when (method.name) {
            "toString" -> "Synthetic connection"
            "hashCode" -> System.identityHashCode(instance)
            "equals" -> instance === args?.first()
            else -> answer(method.name, args ?: emptyArray())
        }
    } as T
