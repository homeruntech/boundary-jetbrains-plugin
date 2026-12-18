package com.homeruntech.boundary.client

import com.homeruntech.boundary.fake.FakeBoundaryScript
import com.homeruntech.boundary.fake.FakeResponse
import com.homeruntech.boundary.fake.FakeStartup
import com.homeruntech.boundary.fake.javaExecutable
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class BoundaryCliTest {
    @get:Rule
    val temp = TemporaryFolder.builder().assureDeletion().build()
    private val processes = mutableListOf<Process>()

    @After
    fun stopTestProcesses() {
        for (process in processes) {
            process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
            process.destroyForcibly()
            process.waitFor(10, TimeUnit.SECONDS)
        }
    }

    @Test
    fun listTargetsGetsControllerAndCleanEnvironment() = runBlocking {
        val fake = fake("targets list", FakeResponse(stdout = TARGETS))
        val result = cli(fake, omitParentVariables = setOf("PATH")).listTargets()

        assertEquals(TARGET_ID, result.value.single().id)
        assertTrue(result.signedIn)
        val call = fake.invocations().single()
        assertEquals(listOf("targets", "list", "-recursive", "-format", "json"), call.arguments)
        assertTrue(call.controllerMatches)
        assertTrue(call.proxyTokenMatches)
        assertEquals(true, call.removedVariables["PATH"])
        assertEquals(true, call.removedVariables["BOUNDARY_TOKEN"])
        assertEquals(true, call.removedVariables["BOUNDARY_CONNECT_EXEC"])
        assertTrue(call.removedVariables.values.all { it })
    }

    @Test
    fun authorizeSessionArgs() = runBlocking {
        val fake = fake(
            "targets authorize-session",
            FakeResponse(stdout = authorizationJson(SESSION_ID)),
            FakeResponse(stdout = authorizationJson("s_ZYXWVUTSRQ")),
        )
        val cli = cli(fake)
        val first = cli.authorizeSession(TARGET_ID, null) as AuthorizationResult.Usable
        val second = cli.authorizeSession(TARGET_ID, HOST_ID) as AuthorizationResult.Usable

        assertEquals(SESSION_ID, first.authorization.sessionId)
        assertEquals("s_ZYXWVUTSRQ", second.authorization.sessionId)
        assertEquals(
            listOf(
                listOf("targets", "authorize-session", "-id", TARGET_ID, "-format", "json"),
                listOf("targets", "authorize-session", "-id", TARGET_ID, "-host-id", HOST_ID, "-format", "json"),
            ),
            fake.invocations().map { it.arguments },
        )
        assertTrue(fake.invocations().all { it.proxyTokenMatches })
    }

    @Test
    fun proxyGetsTokenFromEnvironmentNotArgs() = runBlocking {
        val fake = fake("connect", FakeResponse(startup = STARTUP))
        val proxy = cli(fake).startProxy(authorization(), null)
        try {
            val call = fake.invocations().single()
            assertTrue(call.proxyTokenMatches)
            assertEquals(listOf("connect", "-listen-addr", "127.0.0.1", "-listen-port", "0", "-format", "json"), call.arguments)
            assertFalse(fake.recordText().contains(TOKEN))
            assertFalse(fake.recordText().contains(PASSWORD))
        } finally {
            proxy.stop()
        }
    }

    @Test(timeout = 20_000)
    fun proxyUsesPortZeroAndStartupPort() = runBlocking {
        listener().use { destination ->
            val received = CompletableFuture.supplyAsync {
                destination.soTimeout = 5_000
                destination.accept().use { connection ->
                    connection.soTimeout = 5_000
                    val request = connection.getInputStream().read()
                    connection.getOutputStream().write(37)
                    request
                }
            }
            val fake = fake("connect", FakeResponse(startup = STARTUP, forwardTo = destination.localPort))
            val proxy = cli(fake).startProxy(authorization(), null)
            try {
                assertEquals("0", fake.invocations().single().arguments[4])
                assertEquals(fake.recordedPort(), proxy.port)
                assertEquals(SESSION_ID, proxy.sessionId)
                assertEquals(0, fake.acceptedConnections())
                assertTrue(proxy.isAlive())
                Socket("127.0.0.1", proxy.port).use { connection ->
                    connection.soTimeout = 5_000
                    connection.getOutputStream().write(71)
                    assertEquals(37, connection.getInputStream().read())
                }
                assertEquals(71, received.get(5, TimeUnit.SECONDS).toInt())
                assertEquals(1, fake.acceptedConnections())
            } finally {
                proxy.stop()
                proxy.stop()
            }
            assertFalse(proxy.isAlive())
        }
    }

    @Test(timeout = 20_000)
    fun proxyStopsItsDescendants() = runBlocking {
        val fake = fake("connect", FakeResponse(startup = STARTUP, spawnChild = true))
        val proxy = cli(fake).startProxy(authorization(), null)
        val children = processes.single().descendants().use { it.toList() }
        try {
            val childPid = fake.spawnedPid()
            val child = children.single { it.pid() == childPid }
            assertTrue(child.isAlive)
            proxy.stop()
            assertFalse(proxy.isAlive())
            assertFalse(child.isAlive)
        } finally {
            children.filter { it.isAlive }.forEach { it.destroyForcibly() }
            proxy.stop()
        }
    }

    @Test
    fun proxyRejectsForeignSession() = runBlocking {
        assertRejectedStartup(STARTUP.copy(sessionId = "s_ZYXWVUTSRQ"))
    }

    @Test
    fun proxyRejectsNonLoopbackAddress() = runBlocking {
        for (address in listOf("0.0.0.0", "localhost", "127.0.0.2")) {
            assertRejectedStartup(STARTUP.copy(address = address))
        }
    }

    @Test
    fun proxyRejectsWrongPort() = runBlocking {
        for (port in listOf(0, 70000)) {
            assertRejectedStartup(STARTUP.copy(announcedPort = port))
        }
        val fixedPort = listener().use { it.localPort }
        val wrongPort = if (fixedPort == 65535) 65534 else fixedPort + 1
        assertRejectedStartup(STARTUP.copy(announcedPort = wrongPort), fixedPort)
    }

    @Test
    fun fixedPortInUse() = runBlocking {
        listener().use { heldPort ->
            val fake = fake("connect", FakeResponse(startup = STARTUP))
            val failure = assertFailsWith<BoundaryException> { cli(fake).startProxy(authorization(), heldPort.localPort) }

            assertEquals(BoundaryFailure.FixedPortInUse(heldPort.localPort), failure.failure)
            assertFalse(processes.single().isAlive)
            heldPort.soTimeout = 250
            assertFailsWith<SocketTimeoutException> { heldPort.accept().close() }
        }
        Unit
    }

    @Test(timeout = 15_000)
    fun proxyStartupTimeout() = runBlocking {
        val fake = fake("connect", FakeResponse(delayMs = 60_000))
        val failure = assertFailsWith<BoundaryException> {
            cli(fake).startProxy(authorization(), null, 500.milliseconds)
        }

        assertEquals(BoundaryFailure.ProxyStartTimeout, failure.failure)
        assertFalse(processes.single().isAlive)
    }

    @Test(timeout = 20_000)
    fun proxyKeepsRunningWithChattyOutput() = runBlocking {
        val chatter = ("Synthetic diagnostic " + "x".repeat(1000) + "\n").repeat(1100)
        val fake = fake("connect", FakeResponse(startup = STARTUP, stdout = chatter, stderr = chatter))
        val proxy = cli(fake).startProxy(authorization(), null)
        try {
            assertTrue(fake.awaitOutputWritten())
            assertTrue(proxy.isAlive())
        } finally {
            proxy.stop()
        }
    }

    @Test
    fun cancelSessionArgs() = runBlocking {
        val fake = fake("sessions cancel", FakeResponse())

        assertTrue(cli(fake).cancelSession(SESSION_ID))
        assertEquals(listOf("sessions", "cancel", "-id", SESSION_ID, "-format", "json"), fake.invocations().single().arguments)
        assertTrue(fake.invocations().single().proxyTokenMatches)
    }

    @Test
    fun cancelTreatsMissingOrEndedSessionsAsDoneButNotOtherRefusals() = runBlocking {
        val script = FakeBoundaryScript(CONTROLLER, TOKEN).respond(
            "sessions cancel",
            FakeResponse(stderr = """{"api_error":{"kind":"NotFound"}}""", exit = 2),
            FakeResponse(stdout = """{"item":{"status":"terminated"}}"""),
            FakeResponse(stdout = """{"item":{"status":"canceling"}}"""),
            FakeResponse(stdout = """{"api_error":{"kind":"PermissionDenied","message":"already terminated"}}""", exit = 2),
        ).writeTo(temp.newFolder().toPath())
        val cli = cli(script)
        repeat(3) { assertTrue(cli.cancelSession(SESSION_ID)) }
        assertFalse(cli.cancelSession(SESSION_ID))
    }

    @Test(timeout = 15_000)
    fun cancelSessionHangIsBounded() = runBlocking {
        val fake = fake("sessions cancel", FakeResponse(delayMs = 60_000))

        assertFalse(cli(fake).cancelSession(SESSION_ID, 500.milliseconds))
        assertFalse(processes.single().isAlive)
    }

    @Test
    fun listReportsSignedOutOnSuccess() = runBlocking {
        val fake = FakeBoundaryScript(CONTROLLER, TOKEN)
            .respond("targets list", FakeResponse(stdout = TARGETS, stderr = NO_TOKEN))
            .respond("scopes list", FakeResponse(stdout = """{"items":[{"id":"p_ABCDEFGHIJ","name":"Project"}]}""", stderr = NO_TOKEN))
            .writeTo(temp.newFolder().toPath())
        val cli = cli(fake)

        assertFalse(cli.listTargets().signedIn)
        val scopes = cli.listScopes()
        assertFalse(scopes.signedIn)
        assertEquals(mapOf("p_ABCDEFGHIJ" to "Project"), scopes.value)
        assertEquals(listOf("scopes", "list", "-recursive", "-format", "json"), fake.invocations().last().arguments)
    }

    @Test
    fun signInDiscardsOutput() = runBlocking {
        val fake = fake("authenticate oidc", FakeResponse(stdout = TOKEN, stderr = PASSWORD))
        val process = cli(fake).startSignIn("amoidc_ABCDEFGHIJ")
        val result = process.await()

        assertEquals(0, result.exitCode)
        assertTrue(result.markers.isEmpty())
        assertFalse(result.toString().contains(TOKEN))
        assertFalse(result.toString().contains(PASSWORD))
        assertFalse(process.toString().contains(TOKEN))
        assertEquals(
            listOf("authenticate", "oidc", "-format", "table", "-auth-method-id", "amoidc_ABCDEFGHIJ"),
            fake.invocations().single().arguments,
        )
    }

    @Test
    fun signInMarkers() = runBlocking {
        val fake = fake(
            "authenticate oidc",
            FakeResponse(stderr = "The token was not successfully saved to a system keyring. The token is:\n\n$TOKEN"),
            FakeResponse(
                stderr = "Error looking up primary auth method in scope 'global': got 'ampw_ABCDEFGHIJ' " +
                    "but the command requires an auth method prefix of 'amoidc'.",
                exit = 2,
            ),
        )
        val cli = cli(fake)

        assertEquals(setOf(SignInMarker.NO_CREDENTIAL_STORE), cli.startSignIn(null).await().markers)
        val wrongMethod = cli.startSignIn(null).await()
        assertEquals(2, wrongMethod.exitCode)
        assertEquals(setOf(SignInMarker.NOT_OIDC), wrongMethod.markers)
        assertEquals(listOf("authenticate", "oidc", "-format", "table"), fake.invocations().last().arguments)
    }

    @Test
    fun signInTimeoutIsSignInFailed() = runBlocking {
        // The browser step was never finished: the developer gets the sign-in repair, not a network one.
        val fake = fake("authenticate oidc", FakeResponse(delayMs = 30_000))
        val failure = assertFailsWith<BoundaryException> { cli(fake).startSignIn(null).await(1.seconds) }.failure
        assertEquals(BoundaryFailure.SignInFailed, failure)
    }

    @Test
    fun signedOutFromStderr() = runBlocking {
        val fake = fake(
            "targets list",
            FakeResponse(stderr = "$NO_TOKEN\n" + """{"status_code":403,"api_error":{"kind":"PermissionDenied"}}""", exit = 2),
        )

        assertEquals(BoundaryFailure.SignedOut, assertFailsWith<BoundaryException> { cli(fake).listTargets() }.failure)
    }

    @Test
    fun exitCodeTwoClientError() = runBlocking {
        val fake = fake("targets list", FakeResponse(stderr = """{"error":"dial tcp: lookup controller.example: no such host"}""", exit = 2))

        assertEquals(BoundaryFailure.ControllerUnreachable, assertFailsWith<BoundaryException> { cli(fake).listTargets() }.failure)
    }

    @Test
    fun realProcessFromSpacedPath() = runBlocking {
        val copy = temp.newFolder("Boundary Desktop").toPath()
        val jdk = Path.of(System.getProperty("java.home"))
        Files.walk(jdk).use { paths ->
            paths.forEach { source ->
                val destination = copy.resolve(jdk.relativize(source))
                if (Files.isDirectory(source) && !Files.isSymbolicLink(source)) {
                    Files.createDirectories(destination)
                } else {
                    Files.copy(source, destination, StandardCopyOption.COPY_ATTRIBUTES, NOFOLLOW_LINKS)
                }
            }
        }
        val fake = fake("targets list", FakeResponse(stdout = TARGETS))
        val executable = javaExecutable(copy)

        assertTrue(Files.isExecutable(executable))
        assertEquals(TARGET_ID, cli(fake, java = executable).listTargets().value.single().id)
        assertEquals(listOf("targets", "list", "-recursive", "-format", "json"), fake.invocations().single().arguments)
    }

    @Test
    fun exceptionsNeverContainSecrets() = runBlocking {
        val secretText = "$TOKEN $PASSWORD"
        val fake = FakeBoundaryScript(CONTROLLER, TOKEN)
            .respond(
                "targets list",
                FakeResponse(stderr = """{"error":"$secretText"}""", exit = 2),
                FakeResponse(stderr = """{"api_error":{"kind":"$secretText","message":"$secretText"}}""", exit = 2),
                FakeResponse(stdout = """{"items":"$secretText"}"""),
            )
            .respond("connect", FakeResponse(stdout = """{"address":"$secretText"}"""))
            .writeTo(temp.newFolder().toPath())
        val cli = cli(fake)
        repeat(3) { assertSanitized(assertFailsWith<BoundaryException> { cli.listTargets() }) }
        assertSanitized(assertFailsWith<BoundaryException> { cli.startProxy(authorization(), null) })
        val brokenLauncher = object : ProcessLauncher {
            override fun start(spec: LaunchSpec): Process = throw IOException(secretText, IOException(secretText))
        }
        assertSanitized(assertFailsWith<BoundaryException> { cli(fake, launcher = brokenLauncher).listTargets() })
    }

    @Test
    fun invalidIdsLaunchNothing() = runBlocking {
        val noLaunch = object : ProcessLauncher {
            override fun start(spec: LaunchSpec): Process = throw AssertionError("A command was started with an invalid id")
        }
        val fake = fake("version", FakeResponse())
        val cli = cli(fake, launcher = noLaunch)
        for (id in listOf("x;whoami", "x&whoami", "s_ABCDEFGHIJ ", "s_\"ABCDEFGHIJ\"", "-format", "")) {
            assertEquals(BoundaryFailure.TargetNotFound, assertFailsWith<BoundaryException> { cli.authorizeSession(id, null) }.failure)
            assertEquals(BoundaryFailure.TargetNotFound, assertFailsWith<BoundaryException> { cli.authorizeSession(TARGET_ID, id) }.failure)
            assertFalse(cli.cancelSession(id))
            assertEquals(BoundaryFailure.UnsupportedAuthMethod, assertFailsWith<BoundaryException> { cli.startSignIn(id) }.failure)
        }
        assertEquals(
            BoundaryFailure.UnsupportedAuthMethod,
            assertFailsWith<BoundaryException> { cli.startSignIn("ampw_ABCDEFGHIJ") }.failure,
        )
        assertTrue(fake.invocations().isEmpty())
    }

    private suspend fun assertRejectedStartup(startup: FakeStartup, fixedPort: Int? = null) {
        val fake = fake("connect", FakeResponse(startup = startup))
        val failure = assertFailsWith<BoundaryException> { cli(fake).startProxy(authorization(), fixedPort) }
        assertEquals(BoundaryFailure.Unreadable(ResponsePart.PROXY_STARTUP), failure.failure)
        assertFalse(processes.last().isAlive)
    }

    private fun assertSanitized(exception: BoundaryException) {
        assertNotNull(exception.message)
        assertNull(exception.cause)
        assertEquals(0, exception.suppressed.size)
        for (value in listOf(exception.message.orEmpty(), exception.toString(), exception.failure.toString())) {
            assertFalse(value.contains(PASSWORD))
            assertFalse(value.contains(TOKEN))
        }
    }

    private fun fake(command: String, vararg responses: FakeResponse) =
        FakeBoundaryScript(CONTROLLER, TOKEN).respond(command, *responses).writeTo(temp.newFolder().toPath())

    private fun cli(
        fake: FakeBoundaryScript.Run,
        java: Path = javaExecutable(),
        launcher: ProcessLauncher = object : ProcessLauncher {
            override fun start(spec: LaunchSpec): Process = SystemProcessLauncher().start(spec).also(processes::add)
        },
        omitParentVariables: Set<String> = emptySet(),
    ): BoundaryCli {
        val hostile = CommandEnvironmentTest.HOSTILE_VARIABLES.associateWith { "SENTINEL-HOSTILE-ENV" }
        val inherited = System.getenv().filterKeys { name ->
            !name.startsWith("BOUNDARY_", ignoreCase = true) && omitParentVariables.none { it.equals(name, ignoreCase = true) }
        }
        val removed = hostile.keys - "BOUNDARY_ADDR" - "BOUNDARY_CONNECT_AUTHZ_TOKEN" + omitParentVariables
        return BoundaryCli(
            fake.executable(java),
            CONTROLLER,
            launcher,
            CommandEnvironment(inherited + hostile + fake.environment(removed)),
            30.seconds,
        )
    }

    private fun authorization() = Authorization(SESSION_ID, TOKEN, Instant.parse(EXPIRATION), -1, "synthetic-user", PASSWORD)

    private fun authorizationJson(id: String): String = """
        {"item":{"session_id":"$id","authorization_token":"$TOKEN","expiration":"$EXPIRATION","connection_limit":-1,
        "credentials":[{"credential":{"username":"synthetic-user","password":"$PASSWORD"}}]}}
    """.trimIndent()

    private fun listener() = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }

    private companion object {
        const val CONTROLLER = "https://controller.example"
        const val TOKEN = "at_SENTINELTOKEN"
        const val PASSWORD = "SENTINEL-PASSWORD-7f3a"
        const val TARGET_ID = "ttcp_ABCDEFGHIJ"
        const val HOST_ID = "hst_ABCDEFGHIJ"
        const val SESSION_ID = "s_ABCDEFGHIJ"
        const val EXPIRATION = "2026-12-18T19:29:16Z"
        const val NO_TOKEN = "No saved credential found, continuing without\nno token found"
        const val TARGETS = """{"items":[{"id":"ttcp_ABCDEFGHIJ","name":"Example","type":"tcp","scope_id":"p_ABCDEFGHIJ"}]}"""
        val STARTUP = FakeStartup(SESSION_ID, EXPIRATION)
    }
}

private inline fun <reified T : Throwable> assertFailsWith(action: () -> Unit): T {
    try {
        action()
    } catch (error: Throwable) {
        if (error is T) return error
        throw error
    }
    throw AssertionError("Expected ${T::class.java.simpleName}")
}
