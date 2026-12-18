package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.LaunchSpec
import com.homeruntech.boundary.client.ProcessLauncher
import com.homeruntech.boundary.client.ResponsePart
import com.homeruntech.boundary.client.SystemProcessLauncher
import com.homeruntech.boundary.fake.FakeBoundaryScript
import com.homeruntech.boundary.fake.FakeResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path

class SignInTest {
    @get:Rule
    val temp = TemporaryFolder.builder().assureDeletion().build()

    @Test
    fun automaticSignInPrefersOrganizationPrimaryWithTheSameName() = runBlocking {
        val fake = fake(methods = FakeResponse(stdout = TWO_PRIMARIES, stderr = "no token found"))

        assertNull(signIn(fake, ""))

        assertEquals(
            listOf(
                listOf("version"),
                listOf("auth-methods", "list", "-recursive", "-format", "json"),
                listOf("authenticate", "oidc", "-format", "table", "-auth-method-id", "amoidc_TESTORG001"),
                listOf("scopes", "list", "-recursive", "-format", "json"),
            ),
            fake.invocations().map { it.arguments },
        )
    }

    @Test
    fun configuredMethodWinsWithoutListing() = runBlocking {
        val fake = fake(methods = FakeResponse(stdout = TWO_PRIMARIES))

        assertNull(signIn(fake, "amoidc_ABCDEFGHIJ"))

        val calls = fake.invocations()
        assertEquals(
            listOf(
                listOf("version"),
                listOf("authenticate", "oidc", "-format", "table", "-auth-method-id", "amoidc_ABCDEFGHIJ"),
                listOf("scopes", "list", "-recursive", "-format", "json"),
            ),
            calls.map { it.arguments },
        )
        assertTrue(calls.drop(1).all { it.controllerMatches && it.proxyTokenMatches })
    }

    @Test
    fun nonOidcMethodRefusedWithoutLaunch() = runBlocking {
        val fake = fake()

        assertEquals(BoundaryFailure.UnsupportedAuthMethod, signIn(fake, "ampw_ABCDEFGHIJ"))
        assertTrue(fake.invocations().isEmpty())
    }

    @Test
    fun automaticSignInUsesGlobalPrimaryWhenNoOrganizationOidcMethodIsPrimary() = runBlocking {
        val fake = fake(methods = FakeResponse(stdout = """{"items":[
            {"id":"amoidc_TESTGLOB01","type":"oidc","scope_id":"global","is_primary":true},
            {"id":"ampw_TESTORG001","type":"password","scope_id":"o_TESTORG001","is_primary":true},
            {"id":"amoidc_TESTORG001","type":"oidc","scope_id":"o_TESTORG001"}
        ]}"""))

        assertNull(signIn(fake))
        assertEquals(
            listOf("authenticate", "oidc", "-format", "table", "-auth-method-id", "amoidc_TESTGLOB01"),
            fake.invocations().single { it.arguments.first() == "authenticate" }.arguments,
        )
    }

    @Test
    fun multipleOrganizationPrimariesRequireAnExplicitChoice() = runBlocking {
        val fake = fake(methods = FakeResponse(stdout = """{"items":[
            {"id":"amoidc_TESTGLOB01","type":"oidc","scope_id":"global","is_primary":true},
            {"id":"amoidc_TESTORG001","type":"oidc","scope_id":"o_TESTORG001","is_primary":true},
            {"id":"amoidc_TESTORG002","type":"oidc","scope_id":"o_TESTORG002","is_primary":true}
        ]}"""))

        val failure = signIn(fake)
        assertEquals(BoundaryFailure.AuthMethodAmbiguous, failure)
        assertEquals(
            "Several Boundary sign-in methods are available. Choose one in Settings | Tools | Boundary, then sign in again.",
            failure?.message(),
        )
        assertTrue(fake.invocations().none { it.arguments.first() == "authenticate" })
    }

    @Test
    fun noOidcMethodIsUnsupported() = runBlocking {
        val fake = fake(methods = FakeResponse(stdout = """{"items":[
            {"id":"ampw_TESTGLOB01","type":"password","scope_id":"global","is_primary":true}
        ]}"""))

        assertEquals(BoundaryFailure.UnsupportedAuthMethod, signIn(fake))
        assertTrue(fake.invocations().none { it.arguments.first() == "authenticate" })
    }

    @Test
    fun authMethodListingFailurePreventsSignIn() = runBlocking {
        for ((response, expected) in listOf(
            FakeResponse(stderr = "no token found\n" + """{"error":"Synthetic network error"}""", exit = 1) to
                BoundaryFailure.ControllerUnreachable,
            FakeResponse(stdout = """{"status_code":401,"api_error":{"kind":"Unauthenticated"}}""", exit = 1) to
                BoundaryFailure.SignInFailed,
        )) {
            val fake = fake(methods = response)

            assertEquals(expected, signIn(fake))
            assertTrue(fake.invocations().none { it.arguments.first() == "authenticate" })
        }
    }

    @Test
    fun malformedAuthMethodIdsAreUnreadable() = runBlocking {
        for ((id, scopeId) in listOf("SYNTHETIC_INVALID_ID" to "global", "amoidc_TESTORG001" to "SYNTHETIC_INVALID_SCOPE")) {
            val fake = fake(methods = FakeResponse(stdout = """{"items":[
                {"id":"$id","type":"oidc","scope_id":"$scopeId","is_primary":true}
            ]}"""))

            val failure = signIn(fake)

            assertEquals(BoundaryFailure.Unreadable(ResponsePart.AUTH_METHODS), failure)
            assertFalse(failure?.message().orEmpty().contains("SYNTHETIC_INVALID"))
            assertTrue(fake.invocations().none { it.arguments.first() == "authenticate" })
        }
    }

    @Test
    fun inheritedJsonFormatRemoved() = runBlocking {
        val fake = fake()

        assertNull(signIn(fake, inherited = mapOf("BOUNDARY_CLI_FORMAT" to "json")))

        val authenticate = fake.invocations().single { it.arguments.first() == "authenticate" }
        assertEquals(true, authenticate.removedVariables["BOUNDARY_CLI_FORMAT"])
    }

    @Test
    fun outputDiscarded() = runBlocking {
        val stdoutSentinel = "SYNTHETIC_SIGN_IN_STDOUT"
        val stderrSentinel = "SYNTHETIC_SIGN_IN_STDERR"
        val fake = fake(
            auth = FakeResponse(stdout = stdoutSentinel, stderr = stderrSentinel),
            scopes = FakeResponse(stdout = SCOPES, stderr = "no token found"),
        )
        val recordedOutput = ByteArrayOutputStream()
        val originalOut = System.out
        val originalErr = System.err
        val failure = PrintStream(recordedOutput).use { captured ->
            System.setOut(captured)
            System.setErr(captured)
            try {
                signIn(fake, useRealProcesses = true)
            } finally {
                System.setOut(originalOut)
                System.setErr(originalErr)
            }
        }

        assertEquals(BoundaryFailure.SignInFailed, failure)
        val visible = recordedOutput.toString() + fake.recordText() + failure?.message()
        assertFalse(visible.contains(stdoutSentinel))
        assertFalse(visible.contains(stderrSentinel))
    }

    @Test
    fun exitZeroIsNotEnough() = runBlocking {
        for (diagnostic in listOf(
            "No saved credential found, continuing without",
            "no token found",
            "base.ReadTokenFromKeyring: failed to get token from keyring: The specified item could not be found in the keyring",
        )) {
            val fake = fake(scopes = FakeResponse(stdout = SCOPES, stderr = diagnostic))

            assertEquals(BoundaryFailure.SignInFailed, signIn(fake))
            assertEquals("scopes", fake.invocations().last().arguments.first())
        }
    }

    @Test
    fun failedAuthenticationDoesNotReuseEarlierSignIn() = runBlocking {
        val fake = fake(
            auth = FakeResponse(stderr = "Synthetic authentication failure", exit = 1),
            scopes = FakeResponse(stdout = SCOPES),
        )

        assertEquals(BoundaryFailure.SignInFailed, signIn(fake))
    }

    @Test
    fun signedInWhenScopesListHasNoDiagnostics() = runBlocking {
        val fake = fake()

        assertNull(signIn(fake))
        assertEquals("scopes", fake.invocations().last().arguments.first())
    }

    @Test
    fun signedInButNoTargets() = runBlocking {
        val fake = fake(scopes = FakeResponse(stdout = """{"items":[]}"""))

        assertNull(signIn(fake))
        assertEquals(listOf("version", "auth-methods", "authenticate", "scopes"), fake.invocations().map { it.arguments.first() })
    }

    @Test
    fun noCredentialStoreReported() = runBlocking {
        for (diagnostic in listOf(
            "The token was not successfully saved to a system keyring.",
            "base.ReadTokenFromKeyring: failed to open keyring: Specified keyring backend not available",
            """Error creating API client: Keyring type "secret-service" is not available on this machine. For help with setting up keyrings, see https://www.boundaryproject.io/docs/api-clients/cli.""",
            """Keyring type "pass" is not available on this machine. For help with setting up keyrings, see https://www.boundaryproject.io/docs/api-clients/cli.""",
        )) {
            val fake = fake(auth = FakeResponse(stderr = diagnostic))

            assertEquals(BoundaryFailure.NoCredentialStore, signIn(fake))
        }
    }

    @Test
    fun failedScopesListDoesNotVerifySignIn() = runBlocking {
        val fake = fake(
            scopes = FakeResponse(stdout = """{"status_code":401,"api_error":{"kind":"Unauthenticated"}}""", exit = 1),
        )

        assertEquals(BoundaryFailure.SignInFailed, signIn(fake))
    }

    @Test
    fun cancellationStopsAuthenticationProcess() = runBlocking {
        val fake = fake(auth = FakeResponse(delayMs = 60_000))
        val started = CompletableDeferred<Process>()
        val signIn = launch { signIn(fake, onAuthenticate = { started.complete(it) }) }
        val process = withTimeout(10_000) { started.await() }
        try {
            withTimeout(10_000) {
                while (fake.invocations().none { it.arguments.first() == "authenticate" }) delay(20)
            }
            signIn.cancelAndJoin()

            assertFalse(process.isAlive)
            assertEquals(listOf("version", "auth-methods", "authenticate"), fake.invocations().map { it.arguments.first() })
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    @Test
    fun settingsUpdatePublishesAnIndependentCopy() {
        val settings = BoundarySettings()
        val saved = BoundarySettings.State("test tools/boundary", CONTROLLER, "amoidc_ABCDEFGHIJ")

        settings.update(saved)
        saved.controllerAddress = "https://other.example.test"
        settings.getState().clientPath = null

        assertEquals(
            BoundarySettings.State("test tools/boundary", CONTROLLER, "amoidc_ABCDEFGHIJ"),
            settings.getState(),
        )
    }

    private fun fake(
        auth: FakeResponse = FakeResponse(),
        scopes: FakeResponse = FakeResponse(stdout = SCOPES),
        methods: FakeResponse = FakeResponse(stdout = GLOBAL_PRIMARY),
    ): FakeBoundaryScript.Run =
        FakeBoundaryScript(CONTROLLER, "SYNTHETIC_UNUSED_PROXY_TOKEN")
            .respond("version", FakeResponse(stdout = "Version Number: 0.21.3\n"))
            .respond("auth-methods list", methods)
            .respond("authenticate oidc", auth)
            .respond("scopes list", scopes)
            .writeTo(temp.newFolder().toPath())

    private suspend fun signIn(
        fake: FakeBoundaryScript.Run,
        authMethodId: String? = null,
        inherited: Map<String, String> = emptyMap(),
        useRealProcesses: Boolean = false,
        onAuthenticate: (Process) -> Unit = {},
    ): BoundaryFailure? {
        val client = Path.of("test tools", "boundary").toAbsolutePath()
        val state = BoundarySettings.State(client.toString(), CONTROLLER, authMethodId)
        val system = SystemProcessLauncher()
        val fakeEnvironment = fake.environment(inherited.keys)
        val launcher = object : ProcessLauncher {
            override fun start(spec: LaunchSpec): Process {
                val arguments = spec.command.drop(1)
                if (!useRealProcesses && inherited.isEmpty() && arguments.first() != "authenticate") {
                    return fake.completeCommand(spec)
                }
                // The version probe builds its own environment from System.getenv().
                val environment = if (arguments.first() == "version") spec.environment + fakeEnvironment else spec.environment
                val process = system.start(LaunchSpec(fake.executable() + arguments, environment))
                if (arguments.first() == "authenticate") onAuthenticate(process)
                return process
            }
        }
        val clients = BoundaryClients(
            settings = { state },
            guard = EnvironmentGuard { null },
            launcher = launcher,
            inherited = inherited + fakeEnvironment,
            locatorEnvironment = { testLocatorEnvironment(SystemLocatorEnvironment(it), setOf(client)) },
            readFile = { null },
        )
        return SignIn.run(clients, authMethodId)
    }

    private companion object {
        const val CONTROLLER = "https://controller.example.test"
        const val SCOPES = """{"items":[{"id":"p_ABCDEFGHIJ","name":"Test project"}]}"""
        const val GLOBAL_PRIMARY = """{"items":[
            {"id":"amoidc_TESTGLOB01","type":"oidc","scope_id":"global","is_primary":true,"name":"Example SSO"}
        ]}"""
        const val TWO_PRIMARIES = """{"items":[
            {"id":"amoidc_TESTGLOB01","type":"oidc","scope_id":"global","is_primary":true,"name":"Example SSO"},
            {"id":"amoidc_TESTORG001","type":"oidc","scope_id":"o_TESTORG001","is_primary":true,"name":"Example SSO"}
        ]}"""
    }
}
