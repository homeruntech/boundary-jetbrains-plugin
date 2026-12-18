package com.homeruntech.boundary.client

import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class BoundaryClientLocatorTest {
    @Test
    fun settingsPathWins() {
        val settings = Path.of("/custom/bin/boundary")
        val onPath = Path.of("/shell/bin/boundary")
        val known = Path.of("/usr/bin/boundary")
        val desktop = Path.of("/opt/Boundary/resources/cli/boundary")
        val environment = FakeLocatorEnvironment(
            os = Os.LINUX,
            variables = mapOf("PATH" to "/shell/bin"),
            versions = mapOf(
                settings to versionOutput("0.21.3"),
                onPath to versionOutput("0.21.3"),
                known to versionOutput("0.21.3"),
                desktop to versionOutput("1.2.0+ent"),
            ),
        )
        val locator = BoundaryClientLocator(environment)

        assertFound(settings, "0.21.3", ClientSource.SETTINGS, locator.locate(settings))
        assertFound(onPath, "0.21.3", ClientSource.PATH, locator.locate(null))
    }

    @Test
    fun pathSearchUsesPathextOnWindows() {
        // Only boundary.exe is accepted: .bat and .cmd run through cmd.exe, which re-parses arguments, and .com is
        // never how Boundary ships. PATHEXT order therefore cannot select another file type.
        val exe = Path.of("""C:\second\boundary.exe""")
        val path = """C:\first;C:\second"""
        val versions = mapOf(
            Path.of("""C:\first\boundary.com""") to versionOutput("0.21.3"),
            Path.of("""C:\first\boundary.cmd""") to versionOutput("0.21.3"),
            Path.of("""C:\first\boundary.bat""") to versionOutput("0.21.3"),
            Path.of("""C:\second\BOUNDARY.EXE""") to versionOutput("0.21.3"),
        )
        val environment = FakeLocatorEnvironment(
            os = Os.WINDOWS,
            variables = mapOf("Path" to path, "PATHEXT" to ".COM;.CMD;.BAT;.EXE"),
            versions = versions,
        )

        assertFound(exe, "0.21.3", ClientSource.PATH, BoundaryClientLocator(environment).locate(null))
    }

    @Test
    fun relativePathEntriesAreIgnored() {
        val absolute = Path.of("/shell/bin/boundary")
        val linux = FakeLocatorEnvironment(
            os = Os.LINUX,
            variables = mapOf("PATH" to ".:bin::/shell/bin"),
            versions = mapOf(
                Path.of("./boundary") to versionOutput("0.21.3"),
                Path.of("bin/boundary") to versionOutput("0.21.3"),
                absolute to versionOutput("0.21.3"),
            ),
        )
        assertFound(absolute, "0.21.3", ClientSource.PATH, BoundaryClientLocator(linux).locate(null))

        val windowsExe = Path.of("""C:\tools\boundary.exe""")
        val windows = FakeLocatorEnvironment(
            os = Os.WINDOWS,
            variables = mapOf("Path" to """.;tools;\rooted;C:relative;C:\tools"""),
            versions = mapOf(
                Path.of(""".\boundary.exe""") to versionOutput("0.21.3"),
                Path.of("""tools\boundary.exe""") to versionOutput("0.21.3"),
                Path.of("""\rooted\boundary.exe""") to versionOutput("0.21.3"),
                Path.of("""C:relative\boundary.exe""") to versionOutput("0.21.3"),
                windowsExe to versionOutput("0.21.3"),
            ),
        )
        assertFound(windowsExe, "0.21.3", ClientSource.PATH, BoundaryClientLocator(windows).locate(null))
    }

    @Test
    fun knownLocationsPerOs() {
        val windowsVariables = mapOf("LOCALAPPDATA" to """C:\Users\tester\AppData\Local""")

        assertLocations(
            Os.MAC,
            ClientSource.KNOWN_LOCATION,
            "/opt/homebrew/bin/boundary",
            "/usr/local/bin/boundary",
        )
        assertLocations(
            Os.LINUX,
            ClientSource.KNOWN_LOCATION,
            "/usr/bin/boundary",
            "/home/tester/.local/bin/boundary",
        )
        assertLocations(
            Os.WINDOWS,
            ClientSource.KNOWN_LOCATION,
            """C:\Users\tester\AppData\Local\Microsoft\WinGet\Links\boundary.exe""",
            """C:\Users\tester\scoop\shims\boundary.exe""",
            """C:\ProgramData\chocolatey\bin\boundary.exe""",
            variables = windowsVariables,
        )
    }

    @Test
    fun desktopNextToRunningProcess() {
        val expected = Path.of("""D:\Apps\Boundary Desktop\resources\cli\boundary.exe""")
        val environment = FakeLocatorEnvironment(
            os = Os.WINDOWS,
            variables = mapOf("LOCALAPPDATA" to """C:\Users\tester\AppData\Local"""),
            processes = listOf(
                Path.of("""D:\Other App\other.exe"""),
                Path.of("""D:\Apps\Boundary Desktop\BOUNDARY-DESKTOP.EXE"""),
            ),
            versions = mapOf(
                Path.of("""D:\Other App\resources\cli\boundary.exe""") to versionOutput("0.21.3"),
                expected to versionOutput("1.2.0+ent"),
                Path.of("""C:\Users\tester\AppData\Local\Programs\Boundary Desktop\resources\cli\boundary.exe""") to
                    versionOutput("1.2.0+ent"),
            ),
            ownedPaths = setOf(expected),
        )

        assertFound(expected, "1.2.0+ent", ClientSource.DESKTOP, BoundaryClientLocator(environment).locate(null))

        val linuxClient = Path.of("/custom/Boundary/resources/cli/boundary")
        val linux = FakeLocatorEnvironment(
            os = Os.LINUX,
            processes = listOf(Path.of("/custom/Boundary/boundary-desktop")),
            versions = mapOf(linuxClient to versionOutput("1.2.0+ent")),
            ownedPaths = setOf(linuxClient),
        )

        assertFound(linuxClient, "1.2.0+ent", ClientSource.DESKTOP, BoundaryClientLocator(linux).locate(null))
    }

    @Test
    fun untrustedRunningDesktopIsNeverProbed() {
        val untrusted = Path.of("/shared/Boundary/resources/cli/boundary")
        val known = Path.of("/opt/Boundary/resources/cli/boundary")
        val environment = FakeLocatorEnvironment(
            os = Os.LINUX,
            processes = listOf(Path.of("/shared/Boundary/boundary-desktop")),
            versions = mapOf(untrusted to versionOutput("1.2.0+ent"), known to versionOutput("0.21.3")),
        )

        assertFound(known, "0.21.3", ClientSource.DESKTOP, BoundaryClientLocator(environment).locate(null))
        assertEquals(listOf(known), environment.probedPaths)
    }

    @Test
    fun knownDesktopLocationDoesNotTrustAnUnownedLinkTarget() {
        val link = Path.of("/opt/Boundary/resources/cli/boundary")
        val untrusted = Path.of("/shared/Boundary/resources/cli/boundary")
        val environment = FakeLocatorEnvironment(
            os = Os.LINUX,
            processes = listOf(Path.of("/opt/Boundary/boundary-desktop")),
            versions = mapOf(link to versionOutput("1.2.0+ent"), untrusted to versionOutput("1.2.0+ent")),
            links = mapOf(link to untrusted),
        )

        assertSame(LocateResult.Missing, BoundaryClientLocator(environment).locate(null))
        assertEquals(emptyList<Path>(), environment.probedPaths)
    }

    @Test
    fun desktopKnownLocations() {
        assertLocations(
            Os.MAC,
            ClientSource.DESKTOP,
            "/Applications/Boundary.app/Contents/Resources/cli/boundary",
            "/Users/tester/Applications/Boundary.app/Contents/Resources/cli/boundary",
        )
        assertLocations(
            Os.WINDOWS,
            ClientSource.DESKTOP,
            """C:\Users\tester\AppData\Local\Programs\Boundary Desktop\resources\cli\boundary.exe""",
            """C:\Program Files\Boundary\resources\cli\boundary.exe""",
            variables = mapOf(
                "LOCALAPPDATA" to """C:\Users\tester\AppData\Local""",
                "ProgramFiles" to """C:\Program Files""",
            ),
        )
        assertLocations(
            Os.LINUX,
            ClientSource.DESKTOP,
            "/opt/Boundary/resources/cli/boundary",
            "/home/tester/.local/share/Boundary/resources/cli/boundary",
        )
    }

    @Test
    fun pathsWithSpacesWork() {
        val settings = Path.of("""C:\Program Files\Custom Boundary\boundary.exe""")
        val onPath = Path.of("""D:\Standalone Boundary\boundary.exe""")
        val environment = FakeLocatorEnvironment(
            os = Os.WINDOWS,
            variables = mapOf("PATH" to """"D:\Standalone Boundary""""),
            versions = mapOf(settings to versionOutput("0.21.3"), onPath to versionOutput("0.21.3")),
        )
        val locator = BoundaryClientLocator(environment)

        assertFound(settings, "0.21.3", ClientSource.SETTINGS, locator.locate(settings))
        assertFound(onPath, "0.21.3", ClientSource.PATH, locator.locate(null))
    }

    @Test
    fun tooOldIsSkippedAndReported() {
        val settings = Path.of("/custom/boundary")
        val onPath = Path.of("/old/bin/boundary")
        val known = Path.of("/usr/bin/boundary")
        val oldVersions = mapOf(settings to versionOutput("0.19.4"), onPath to versionOutput("0.9.99"))
        val variables = mapOf("PATH" to "/old/bin")
        val withFallback = FakeLocatorEnvironment(
            os = Os.LINUX,
            variables = variables,
            versions = oldVersions + (known to versionOutput("0.19.5")),
        )
        val withoutFallback = FakeLocatorEnvironment(os = Os.LINUX, variables = variables, versions = oldVersions)

        assertFound(known, "0.19.5", ClientSource.KNOWN_LOCATION, BoundaryClientLocator(withFallback).locate(settings))
        val result = BoundaryClientLocator(withoutFallback).locate(settings)
        check(result is LocateResult.TooOld) { "Expected TooOld, got ${result.javaClass.simpleName}" }
        assertEquals(settings, result.path)
        assertEquals("0.19.4", result.version)
    }

    @Test
    fun versionParsing() {
        assertEquals("0.21.3", parseClientVersion(versionOutput("0.21.3")))
        assertEquals("1.2.0+ent", parseClientVersion(versionOutput("1.2.0+ent")))
        assertEquals("0.19.5+custom.1", parseClientVersion(" \tVersion Number:\t  0.19.5+custom.1  \r\n"))
        assertNull(parseClientVersion("Boundary v0.21.3\nPlatform: windows/amd64"))
        assertNull(parseClientVersion("Version Number:\n0.21.3"))
        assertNull(parseClientVersion("Version Number: unrecognized"))
    }

    @Test
    fun versionWithEntSuffixCompares() {
        val path = Path.of("/custom/desktop/resources/cli/boundary")
        for (version in listOf("1.2.0+ent", "0.19.5+ent", "0.19.10+ent")) {
            val environment = FakeLocatorEnvironment(os = Os.LINUX, versions = mapOf(path to versionOutput(version)))

            assertFound(path, version, ClientSource.SETTINGS, BoundaryClientLocator(environment).locate(path))
        }
    }

    @Test
    fun failedOrHungProbeSkipsCandidate() {
        val settings = Path.of("/custom/boundary")
        val failed = Path.of("/failed/bin/boundary")
        val malformed = Path.of("/malformed/bin/boundary")
        val working = Path.of("/working/bin/boundary")
        val environment = FakeLocatorEnvironment(
            os = Os.LINUX,
            variables = mapOf("PATH" to "/failed/bin:/malformed/bin:/working/bin"),
            versions = mapOf(
                settings to null,
                failed to null,
                malformed to "not a version",
                working to versionOutput("0.21.3"),
            ),
        )

        assertFound(working, "0.21.3", ClientSource.PATH, BoundaryClientLocator(environment).locate(settings))
    }

    @Test
    fun nothingFoundIsMissing() {
        for (os in Os.entries) {
            val environment = FakeLocatorEnvironment(os)

            assertSame(LocateResult.Missing, BoundaryClientLocator(environment).locate(null))
        }
    }

    private fun assertLocations(
        os: Os,
        source: ClientSource,
        vararg paths: String,
        variables: Map<String, String> = emptyMap(),
    ) {
        for (path in paths.map { Path.of(it) }) {
            val environment = FakeLocatorEnvironment(os, variables, versions = mapOf(path to versionOutput("0.21.3")))

            assertFound(path, "0.21.3", source, BoundaryClientLocator(environment).locate(null))
        }
    }

    private fun assertFound(path: Path, version: String, source: ClientSource, result: LocateResult) {
        check(result is LocateResult.Found) { "Expected Found at $path, got ${result.javaClass.simpleName}" }
        assertEquals(LocatedClient(path, version, source), result.client)
    }

    private fun versionOutput(version: String): String = """

        Version information:
          Version Number:      $version
          Platform:            amd64
    """.trimIndent()

    private class FakeLocatorEnvironment(
        override val os: Os,
        private val variables: Map<String, String> = emptyMap(),
        private val processes: List<Path> = emptyList(),
        versions: Map<Path, String?> = emptyMap(),
        ownedPaths: Set<Path> = emptySet(),
        links: Map<Path, Path> = emptyMap(),
    ) : LocatorEnvironment {
        override val home: Path = Path.of(
            when (os) {
                Os.WINDOWS -> """C:\Users\tester"""
                Os.MAC -> "/Users/tester"
                Os.LINUX -> "/home/tester"
            },
        )
        private val outputs = versions.mapKeys { pathKey(it.key) }
        private val owners = ownedPaths.map(::pathKey).toSet()
        private val linkTargets = links.mapKeys { pathKey(it.key) }
        val probedPaths = mutableListOf<Path>()

        override fun env(name: String): String? = if (os == Os.WINDOWS) {
            variables.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        } else {
            variables[name]
        }

        override fun isExecutable(path: Path): Boolean = pathKey(path) in outputs

        override fun runningProcessPaths(): List<Path> = processes

        override fun realPath(path: Path): Path? = linkTargets[pathKey(path)] ?: path.takeIf(::isExecutable)

        override fun isOwnedByCurrentUser(path: Path): Boolean = pathKey(path) in owners

        override fun versionOutput(path: Path): String? {
            probedPaths.add(path)
            return outputs[pathKey(path)]
        }

        private fun pathKey(path: Path): String = if (os == Os.WINDOWS) {
            path.toString().replace('/', '\\').lowercase()
        } else {
            path.toString()
        }
    }
}
