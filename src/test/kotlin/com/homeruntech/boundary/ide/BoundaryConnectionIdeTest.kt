package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.driver.DriverProfiles
import com.homeruntech.boundary.driver.SqlServerProfile
import com.homeruntech.boundary.testing.RecordingDriver
import com.intellij.database.access.DatabaseCredentials
import com.intellij.database.console.JdbcDriverManager
import com.intellij.database.dataSource.DatabaseAuthProvider
import com.intellij.database.dataSource.DatabaseConnection
import com.intellij.database.dataSource.DatabaseConnectionCore
import com.intellij.database.dataSource.DatabaseConnectionInterceptor
import com.intellij.database.dataSource.DatabaseConnectionInterceptor.ProtoConnection
import com.intellij.database.dataSource.DatabaseConnectionManager
import com.intellij.database.dataSource.DatabaseConnectionPoint
import com.intellij.database.dataSource.DatabaseDriverImpl
import com.intellij.database.dataSource.DatabaseDriverManager
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.database.dataSource.LocalDataSourceManager
import com.intellij.database.dataSource.SyncQueue
import com.intellij.database.Dbms
import com.intellij.database.util.GuardedRef
import com.intellij.database.util.TreePatternUtils
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.replaceService
import com.intellij.util.ui.classpath.SimpleClasspathElementFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

abstract class DriverTest : DatabaseTest() {
    protected lateinit var ds: LocalDataSource

    protected fun configure(driverClass: String, jarPath: String, target: String) {
        val driver = (DatabaseDriverManager.getInstance().getDriver("sqlserver.ms") as DatabaseDriverImpl)
            .copy("test-driver", false)
        driver.setArtifacts(emptyList())
        driver.setDriverClass(driverClass)
        driver.setAdditionalClasspathElements(SimpleClasspathElementFactory.createElements(jarPath))
        ds = LocalDataSource.create("Synthetic", driverClass, URL, null).also {
            it.databaseDriver = driver
            // Light projects can reuse the first test's already deleted base directory.
            it.workingDir = Path.of(System.getProperty("boundary.recording.jar")).parent.toString()
            it.authProviderId = "boundary"
            it.setAdditionalProperty("boundary.targetId", target)
        }
    }

    protected fun connect(): GuardedRef<DatabaseConnection> {
        return checkNotNull(DatabaseConnectionManager.getInstance().build(project, ds).createBlockingNonCancellable())
    }

    override fun tearDown() {
        try {
            if (::ds.isInitialized) {
                DatabaseConnectionManager.getInstance().terminateConnections(ds, null)
                val drivers = JdbcDriverManager.getDriverManager(project)
                drivers.releaseDriver(ds, null).get(15, TimeUnit.SECONDS)
                await { drivers.getActiveConfigurations(ds).isEmpty() }
            }
        } finally {
            super.tearDown()
        }
    }
}

class BoundaryConnectionIdeTest : FakeDatabaseTest() {
    private val driverClass = RecordingDriver::class.java.name
    private lateinit var peer: ServerSocket
    private lateinit var file: Path
    private val added = CopyOnWriteArrayList<DatabaseConnection>()
    private val removed = CopyOnWriteArrayList<DatabaseConnection>()
    private val failures = CopyOnWriteArrayList<Throwable>()
    private val intercepted = CopyOnWriteArrayList<ProtoConnection>()
    private val failed = CopyOnWriteArrayList<ProtoConnection>()
    private val connected = CopyOnWriteArrayList<DatabaseConnectionCore>()

    override fun setUp() {
        super.setUp()
        val auth = provider()
        val observing = object : DatabaseAuthProvider by auth {
            override suspend fun interceptConnection(proto: ProtoConnection, silent: Boolean): Boolean {
                intercepted.add(proto)
                return auth.interceptConnection(proto, silent)
            }

            override suspend fun handleConnected(connection: DatabaseConnectionCore, proto: ProtoConnection) {
                auth.handleConnected(connection, proto)
                connected.add(connection)
            }

            override suspend fun handleConnectionFailure(proto: ProtoConnection, e: Throwable, silent: Boolean, attempt: Int): Boolean {
                failed.add(proto)
                return auth.handleConnectionFailure(proto, e, silent, attempt)
            }
        }
        val ep = DatabaseConnectionInterceptor.EP_NAME
        ExtensionTestUtil.maskExtensions(ep, ep.extensionList.map { if (it === auth) observing else it }, testRootDisposable)
        val app = ApplicationManager.getApplication()
        app.replaceService(DriverProfiles::class.java,
            DriverProfiles(listOf(SqlServerProfile(setOf(MICROSOFT, driverClass)))), testRootDisposable)
        peer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        installFake(peer.localPort)
        configure(driverClass, System.getProperty("boundary.recording.jar"), TARGET)
        file = Files.createTempFile("recording", ".txt")
        ds.driverProperties["recordingFile"] = file.toString()
        ds.driverProperties["loginFailures"] = "0"
        app.messageBus.connect(testRootDisposable).subscribe(DatabaseConnectionManager.TOPIC,
            object : DatabaseConnectionManager.Listener {
                override fun connectionChanged(connection: DatabaseConnection, added: Boolean) {
                    if (connection.connectionPoint.dataSource === ds) {
                        (if (added) this@BoundaryConnectionIdeTest.added else removed).add(connection)
                    }
                }

                override fun connectionFailed(project: Project, connectionPoint: DatabaseConnectionPoint, th: Throwable) {
                    if (connectionPoint.dataSource === ds) failures.add(th)
                }
            })
    }

    override fun tearDown() {
        try {
            if (::peer.isInitialized) peer.close()
            if (::file.isInitialized) Files.deleteIfExists(file)
        } finally {
            super.tearDown()
        }
    }

    private fun sessions(): List<String> {
        val listeners = script.listeners()
        return Files.readAllLines(file).map { record ->
            val (port, user, password) = record.split(' ')
            assertEquals("true", user)
            assertEquals("true", password)
            listeners.single { it.port == port.toInt() }.sessionId
        }
    }

    fun testTwoConsolesShareOneSession() {
        connect().use { first ->
            connect().use { second ->
                assertNotSame(first.get(), second.get())
                await { added.size == 2 }
                assertEquals(listOf("s_0000000001", "s_0000000001"), sessions())
                assertEquals(2, intercepted.size)
            }
            await { removed.size == 1 }
            assertTrue(cancelled().isEmpty())
            assertFalse(first.get().remoteConnection.isClosed)
        }
        awaitStopped()
    }

    fun testLoginFailureRetriesOnSameProtoWithNewSession() {
        ds.driverProperties["loginFailures"] = "1"
        connect().use {
            assertEquals(listOf("s_0000000001", "s_0000000002"), sessions())
            assertSame(intercepted.single(), failed.single())
        }
        awaitStopped(2)
    }

    fun testStopDuringJdbcLoginEndsPendingSession() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        Disposer.register(testRootDisposable) { scope.cancel() }
        ApplicationManager.getApplication().replaceService(
            BoundaryConnections::class.java, BoundaryConnections(scope, 6.seconds), testRootDisposable,
        )
        ds.driverProperties["loginDelayMs"] = "3000"
        ds.driverProperties["loginFailures"] = "1"
        runBlocking {
            val attempt = launch(Dispatchers.IO) {
                DatabaseConnectionManager.getInstance().build(project, ds).create()?.use {
                    error("Cancelled login returned a connection")
                }
            }
            await(30) { Files.size(file) > 0 }
            assertTrue(attempt.isActive)
            assertTrue("password" in intercepted.single().connectionProperties)
            attempt.cancelAndJoin()
        }
        assertTrue(connected.isEmpty() && failed.isEmpty())
        awaitStopped(seconds = 12)
        assertFalse("password" in intercepted.single().connectionProperties)
    }

    private fun expectFailure(): SQLException {
        try {
            connect().use { error("Unexpected connection") }
        } catch (e: SQLException) {
            return e
        }
    }

    fun testTwoLoginFailuresThrowOurMessage() {
        ds.driverProperties["loginFailures"] = "2"
        val error = expectFailure()
        assertEquals(BoundaryFailure.RetryExhausted.message(), error.message)
        assertNull(error.cause)
        assertEquals(listOf("s_0000000001", "s_0000000002"), sessions())
        assertEquals(2, failed.size)
        assertTrue(failed.all { it === intercepted.single() })
        assertTrue(DatabaseCredentials.getInstance().loadPassword(ds) == null)
        awaitStopped(2)
    }

    fun testFailedPreparationEndsSession() {
        ds.initScript = "select fail_init"
        expectFailure()
        assertEquals(1, connected.size)
        awaitStopped(seconds = 25)
        assertTrue(added.isEmpty() && removed.isEmpty())
    }

    fun testSlowPreparationKeepsSession() {
        ds.initScript = "select slow_init"
        val start = TimeSource.Monotonic.markNow()
        connect().use {
            assertTrue(start.elapsedNow() >= 12.seconds)
            await { added.size == 1 }
            assertFalse(it.get().remoteConnection.isClosed)
            assertTrue(proxies.single().isAlive)
            assertTrue(cancelled().isEmpty())
        }
        awaitStopped()
    }

    fun testDisconnectCancelsSession() {
        connect().use { await { added.size == 1 } }
        await { removed.size == 1 }
        awaitStopped()
    }

    fun testFirstBoundaryConnectionRepairsAnEmptyScopeOnASavedSource() {
        val manager = LocalDataSourceManager.getInstance(project)
        val app = ApplicationManager.getApplication()
        SyncQueue.withSyncProcessorInterceptor(testRootDisposable) { processor ->
            if (processor.myTask.getKey() === ds) {
                throw kotlinx.coroutines.CancellationException("Isolate the first connection from introspection")
            }
        }
        app.invokeAndWait { manager.addDataSource(ds) }
        try {
            assertTrue(ds.introspectionScope.isEmpty)
            connect().use {
                await(5) {
                    var populated = false
                    app.invokeAndWait { populated = !ds.introspectionScope.isEmpty }
                    populated
                }
            }
            awaitStopped()
        } finally {
            app.invokeAndWait { manager.removeDataSource(ds) }
        }
    }

    fun testFirstBoundaryConnectionKeepsAnExplicitScope() {
        val app = ApplicationManager.getApplication()
        val manager = LocalDataSourceManager.getInstance(project)
        val selected = TreePatternUtils.parse(Dbms.MSSQL, "synthetic_catalog:synthetic_schema")
        app.invokeAndWait {
            ds.introspectionScope = selected
            assertFalse(ds.introspectionScope.isEmpty)
            manager.addDataSource(ds)
        }
        try {
            connect().use {
                app.invokeAndWait { assertEquals(selected, ds.introspectionScope) }
            }
            awaitStopped()
        } finally {
            app.invokeAndWait { manager.removeDataSource(ds) }
        }
    }

    fun testListenerConnectionIsTheConnectedOne() {
        connect().use {
            await { added.size == 1 }
            assertSame(connected.single(), added.single())
        }
        await { removed.size == 1 }
        assertSame(connected.single(), removed.single())
        awaitStopped()
    }

    fun testNoSecretsInIdeLog() {
        val records = CopyOnWriteArrayList<String>()
        val capture = object : Handler() {
            override fun publish(record: LogRecord) {
                if ("com.homeruntech.boundary" in record.loggerName.orEmpty()) {
                    records.add(record.message + record.thrown?.stackTraceToString().orEmpty())
                }
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val root = Logger.getLogger("")
        root.addHandler(capture)
        try {
            ds.driverProperties["loginFailures"] = "2"
            expectFailure()
            awaitStopped(2)
            await { failures.size == 2 }
            await { records.count { "session ended" in it } == 2 }
        } finally {
            root.removeHandler(capture)
        }
        assertTrue(records.any { "retry" in it && "login" in it })
        for ((index, listener) in script.listeners().withIndex()) {
            for (event in listOf("session opened", "session ended")) {
                assertTrue(records.any {
                    event in it && listener.sessionId in it && TARGET in it &&
                        "port=${listener.port}" in it && "pid=${proxies[index].pid()}" in it
                })
            }
        }
        val log = Files.readString(Path.of(PathManager.getLogPath(), "idea.log"))
        for (secret in listOf(TOKEN, "SENTINEL-PASSWORD-1", "SENTINEL-PASSWORD-2")) {
            assertTrue(records.none { secret in it })
            assertFalse(secret in log)
            assertTrue(failures.none { secret in it.stackTraceToString() })
        }
    }
}
