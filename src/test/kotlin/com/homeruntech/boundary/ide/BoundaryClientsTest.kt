package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.BoundaryException
import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.Controller
import com.homeruntech.boundary.client.ControllerSource
import com.homeruntech.boundary.client.LaunchSpec
import com.homeruntech.boundary.client.LocatorEnvironment
import com.homeruntech.boundary.client.Os
import com.homeruntech.boundary.client.ProcessLauncher
import com.intellij.util.xmlb.XmlSerializer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream
import java.nio.file.Path
import java.util.stream.Stream

class BoundaryClientsTest {
    private val configuredClient = Path.of("test tools", "boundary").toAbsolutePath()
    private val pathClient = Path.of("/path-tools/boundary")
    private val settings = BoundarySettings.State(
        clientPath = configuredClient.toString(),
        controllerAddress = "https://selected.example.test/",
        authMethodId = "amoidc_0123456789",
    )

    @Test
    fun settingsNeverStoreToken() {
        val component = BoundarySettings()
        component.loadState(settings)

        val stored = XmlSerializer.serialize(component.getState())

        assertTrue(stored.attributes.isEmpty())
        assertEquals(
            mapOf(
                "clientPath" to configuredClient.toString(),
                "controllerAddress" to "https://selected.example.test/",
                "authMethodId" to "amoidc_0123456789",
            ),
            stored.children.associate { it.getAttributeValue("name") to it.getAttributeValue("value") },
        )
        assertEquals(3, stored.children.size)
    }

    @Test
    fun resolveClientUsesSettingsPathFirst() {
        val launcher = RecordingLauncher { command ->
            check(command == listOf(configuredClient.toString(), "version") || command == listOf(pathClient.toString(), "version"))
            ExitedProcess("Version Number: 0.21.3\n")
        }

        assertEquals(configuredClient, clients(launcher, setOf(configuredClient, pathClient)).resolveClient())
        assertEquals(listOf(configuredClient.toString(), "version"), launcher.calls.single().command)
    }

    @Test
    fun resolveClientMissing() {
        val launcher = RecordingLauncher()

        val failure = assertThrows(BoundaryException::class.java) { clients(launcher).resolveClient() }

        assertSame(BoundaryFailure.ClientMissing, failure.failure)
        assertTrue(launcher.calls.isEmpty())
    }

    @Test
    fun resolveClientTooOld() {
        val launcher = RecordingLauncher { ExitedProcess("Version Number: 0.19.4\n") }

        val failure = assertThrows(BoundaryException::class.java) {
            clients(launcher, setOf(configuredClient)).resolveClient()
        }

        assertEquals(BoundaryFailure.ClientTooOld("0.19.4", "0.19.5"), failure.failure)
    }

    @Test
    fun cliAtDoesNoDiscovery() = runBlocking {
        val launcher = RecordingLauncher { ExitedProcess("""{"items":[]}""") }
        val clients = clients(launcher, setOf(configuredClient))

        assertTrue(clients.cliAt(pathClient, "https://original.example.test").listTargets().value.isEmpty())

        val call = launcher.calls.single()
        assertEquals(listOf(pathClient.toString(), "targets", "list", "-recursive", "-format", "json"), call.command)
        assertEquals("https://original.example.test", call.environment["BOUNDARY_ADDR"])
        assertEquals("pass", call.environment["BOUNDARY_KEYRING_TYPE"])
        assertTrue("BOUNDARY_CLI_FORMAT" !in call.environment)
    }

    @Test
    fun dataSourceControllerMustMatch() {
        val launcher = RecordingLauncher()
        val clients = clients(launcher)

        assertEquals(Controller("https://selected.example.test", ControllerSource.SETTINGS), clients.controllerFor(null))
        assertEquals(
            Controller("https://selected.example.test", ControllerSource.DATA_SOURCE),
            clients.controllerFor("https://selected.example.test/"),
        )
        for (value in listOf("https://different.example.test", "invalid-controller")) {
            val failure = assertThrows(BoundaryException::class.java) { clients.controllerFor(value) }
            assertSame(BoundaryFailure.ControllerMismatch, failure.failure)
        }
        assertTrue(launcher.calls.isEmpty())
    }

    @Test
    fun storedControllerCannotReplaceAnUnconfiguredDefault() {
        val clients = clients(RecordingLauncher(), state = BoundarySettings.State())

        val failure = assertThrows(BoundaryException::class.java) {
            clients.controllerFor("https://selected.example.test")
        }

        assertSame(BoundaryFailure.NoController, failure.failure)
    }

    private fun clients(
        launcher: RecordingLauncher,
        executables: Set<Path> = emptySet(),
        state: BoundarySettings.State = settings,
    ) = BoundaryClients(
        settings = { state },
        guard = EnvironmentGuard { null },
        launcher = launcher,
        inherited = mapOf("BOUNDARY_CLI_FORMAT" to "table", "Boundary_Keyring_Type" to "pass"),
        locatorEnvironment = { guarded ->
            testLocatorEnvironment(SystemLocatorEnvironment(guarded), executables, mapOf("PATH" to "/path-tools"))
        },
        readFile = { null },
    )
}

internal fun testLocatorEnvironment(
    system: SystemLocatorEnvironment,
    executables: Set<Path>,
    variables: Map<String, String> = emptyMap(),
): LocatorEnvironment = object : LocatorEnvironment {
    override val os = Os.LINUX
    override val home: Path = Path.of("/test-home")
    override fun env(name: String): String? = variables[name]
    override fun isExecutable(path: Path): Boolean = path in executables
    override fun runningProcessPaths(): List<Path> = emptyList()
    override fun versionOutput(path: Path): String? = system.versionOutput(path)
}

internal class RecordingLauncher(
    private val startProcess: (List<String>) -> Process = { error("Unexpected process launch") },
) : ProcessLauncher {
    val calls = mutableListOf<LaunchSpec>()

    override fun start(spec: LaunchSpec): Process {
        calls += spec
        return startProcess(spec.command)
    }
}

internal class ExitedProcess(stdout: String = "", private val exitCode: Int = 0) : Process() {
    private val output = stdout.byteInputStream()
    private val error = "".byteInputStream()

    override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
    override fun getInputStream() = output
    override fun getErrorStream() = error
    override fun waitFor(): Int = exitCode
    override fun exitValue(): Int = exitCode
    override fun destroy() = Unit
    override fun descendants(): Stream<ProcessHandle> = Stream.empty()
}
