package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.Authorization
import com.homeruntech.boundary.client.BoundaryException
import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.LaunchSpec
import com.homeruntech.boundary.fake.ExitedProcess
import com.intellij.testFramework.LoggedErrorProcessor
import com.intellij.testFramework.LoggedErrorProcessor.Action
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path
import java.time.Instant

class EnvironmentGuardTest {
    @Test
    fun guardRefusesBeforeAnyLaunch() {
        val client = Path.of("test tools", "boundary").toAbsolutePath()
        val launcher = RecordingLauncher()
        for ((remoteHost, thinClient) in listOf(true to false, false to true)) {
            assertRefused(client, launcher, IdeEnvironmentGuard({ remoteHost }, { thinClient }))
        }
    }

    private fun assertRefused(client: Path, launcher: RecordingLauncher, guard: IdeEnvironmentGuard) {
        val clients = BoundaryClients(
            settings = { BoundarySettings.State(clientPath = client.toString()) },
            guard = guard,
            launcher = launcher,
            inherited = emptyMap(),
            locatorEnvironment = { guarded -> testLocatorEnvironment(SystemLocatorEnvironment(guarded), setOf(client)) },
            readFile = { null },
        )
        val probe = SystemLocatorEnvironment(GuardedProcessLauncher(guard, launcher))
        val cli = clients.cliAt(client, "https://selected.example.test")
        val authorization = Authorization(
            "s_0123456789", "synthetic-proxy-token", Instant.EPOCH, -1, "test-user", "synthetic-brokered-password",
        )

        assertNull(probe.versionOutput(client))
        val failures = listOf(
            assertThrows(BoundaryException::class.java) { clients.resolveClient() },
            assertThrows(BoundaryException::class.java) { runBlocking { cli.listTargets() } },
            assertThrows(BoundaryException::class.java) { cli.startSignIn(null) },
            assertThrows(BoundaryException::class.java) { runBlocking { cli.startProxy(authorization, null) } },
        )
        failures.forEach { assertSame(BoundaryFailure.UnsupportedEnvironment, it.failure) }
        assertTrue(launcher.calls.isEmpty())
    }

    @Test
    fun guardAllowsLocalAndWsl() {
        // A local IDE, WSLg and a Windows IDE opening a WSL project have the same two platform mode flags.
        val guard = IdeEnvironmentGuard({ false }, { false })
        val command = listOf("test-boundary", "version")
        val process = ExitedProcess()
        val recording = RecordingLauncher { process }
        val launcher = GuardedProcessLauncher(guard, recording)

        assertSame(process, launcher.start(LaunchSpec(command, emptyMap())))
        assertEquals(command, recording.calls.single().command)
    }

    @Test
    fun versionProbeDiscardsOutputWhenTheProcessFails() {
        val client = Path.of("test tools", "boundary").toAbsolutePath()
        val recording = RecordingLauncher { ExitedProcess("Version Number: 0.21.3\n", exitCode = 1) }

        assertNull(SystemLocatorEnvironment(recording).versionOutput(client))
        assertEquals(listOf(client.toString(), "version"), recording.calls.single().command)
    }
}

class BoundaryApplicationServicesTest : BasePlatformTestCase() {
    override fun setUp() {
        // The 2026.2.5 test IDE reports an action group from an unloaded module.
        val ignoreMissingGroup = object : LoggedErrorProcessor() {
            override fun processError(category: String, message: String, details: Array<out String>, t: Throwable?): Set<Action> =
                if (message.contains("\"Internal.Java\" isn't registered")) emptySet() else super.processError(category, message, details, t)
        }
        LoggedErrorProcessor.executeWith<Exception>(ignoreMissingGroup) { super.setUp() }
    }

    fun testServicesLoadInLocalIde() {
        assertSame(BoundarySettings.getInstance(), BoundarySettings.getInstance())
        assertSame(BoundaryClients.getInstance(), BoundaryClients.getInstance())
        assertNull(IdeEnvironmentGuard().check())
    }
}
