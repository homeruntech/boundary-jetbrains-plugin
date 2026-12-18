package com.homeruntech.boundary.client

import java.nio.file.AccessDeniedException
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ControllerAddressTest {
    @Test
    fun dataSourceValueWins() {
        val resolver = linuxWithDesktop(mapOf("BOUNDARY_ADDR" to "https://environment.example"))

        assertEquals(
            Controller("https://source.example", ControllerSource.DATA_SOURCE),
            resolver.resolve("https://source.example", "https://settings.example"),
        )
    }

    @Test
    fun settingsBeforeEnvironment() {
        val resolver = linuxWithDesktop(mapOf("BOUNDARY_ADDR" to "https://environment.example"))

        assertEquals(
            Controller("https://settings.example", ControllerSource.SETTINGS),
            resolver.resolve(null, "https://settings.example"),
        )
    }

    @Test
    fun boundaryAddrUsed() {
        val resolver = linuxWithDesktop(mapOf("BOUNDARY_ADDR" to "https://environment.example"))

        assertEquals(
            Controller("https://environment.example", ControllerSource.ENVIRONMENT),
            resolver.resolve(null, null),
        )
    }

    @Test
    fun desktopConfigClusterUrlOnWindows() {
        val environment = FakeLocatorEnvironment(
            Os.WINDOWS,
            mapOf("AppData" to """C:\Users\tester\AppData\Roaming"""),
        )

        assertDesktopController(environment, """C:\Users\tester\AppData\Roaming\Boundary\config.json""")
    }

    @Test
    fun desktopConfigClusterUrlOnMac() {
        assertDesktopController(
            FakeLocatorEnvironment(Os.MAC),
            "/Users/tester/Library/Application Support/Boundary/config.json",
        )
    }

    @Test
    fun desktopConfigClusterUrlOnLinuxWithXdgConfigHome() {
        val environment = FakeLocatorEnvironment(Os.LINUX, mapOf("XDG_CONFIG_HOME" to "/custom/config"))

        assertDesktopController(environment, "/custom/config/Boundary/config.json")
    }

    @Test
    fun desktopConfigClusterUrlOnLinuxWithoutXdgConfigHome() {
        assertDesktopController(FakeLocatorEnvironment(Os.LINUX), "/home/tester/.config/Boundary/config.json")
    }

    @Test
    fun desktopConfigWithoutClusterUrlIgnored() {
        for (config in listOf("""{"logLevel":"info"}""", """{"clusterUrl":null}""", """{"clusterUrl":""")) {
            assertNull(linuxWithDesktop(config = config).resolve(null, null))
        }
    }

    @Test
    fun unreadableDesktopConfigIgnored() {
        val expectedPath = Path.of("/home/tester/.config/Boundary/config.json")
        val attemptedPaths = mutableListOf<Path>()
        val resolver = ControllerAddressResolver(FakeLocatorEnvironment(Os.LINUX)) { path ->
            attemptedPaths.add(path)
            throw AccessDeniedException(path.toString())
        }

        assertNull(resolver.resolve(null, null))
        assertEquals(listOf(expectedPath), attemptedPaths)
    }

    @Test
    fun trailingSlashRemoved() {
        val resolver = linuxWithDesktop(config = """{"clusterUrl":"https://controller.example///"}""")

        assertEquals(
            Controller("https://settings.example", ControllerSource.SETTINGS),
            resolver.resolve(null, "https://settings.example/"),
        )
        assertEquals(
            Controller("https://controller.example", ControllerSource.DESKTOP),
            resolver.resolve(null, null),
        )
    }

    @Test
    fun onlyHttpsOrHttpAccepted() {
        val resolver = linuxWithDesktop(mapOf("BOUNDARY_ADDR" to "ftp://environment.example"))

        assertEquals(
            Controller("http://settings.example:9200", ControllerSource.SETTINGS),
            resolver.resolve("ftp://source.example", "http://settings.example:9200"),
        )
        assertEquals(
            Controller("https://controller.example", ControllerSource.DESKTOP),
            resolver.resolve("https://", "settings.example"),
        )
        assertNull(linuxWithDesktop(config = """{"clusterUrl":"file:///example"}""").resolve(null, null))
    }

    @Test
    fun addressWithCredentialsQueryOrFragmentIgnored() {
        val resolver = linuxWithDesktop()
        for (value in listOf(
            "https://user:SENTINEL-PASSWORD-7f3a@source.example",
            "https://source.example/?token=at_SENTINELTOKEN",
            "https://source.example/#fragment",
        )) {
            assertEquals(ControllerSource.DESKTOP, resolver.resolve(value, null)?.source)
        }
    }

    @Test
    fun noneReturnsNull() {
        val resolver = ControllerAddressResolver(FakeLocatorEnvironment(Os.LINUX)) { null }

        assertNull(resolver.resolve(null, null))
    }

    private fun assertDesktopController(environment: LocatorEnvironment, configPath: String) {
        val files = mapOf(Path.of(configPath) to desktopConfig)
        val resolver = ControllerAddressResolver(environment, files::get)

        assertEquals(Controller("https://controller.example", ControllerSource.DESKTOP), resolver.resolve(null, null))
    }

    private fun linuxWithDesktop(
        variables: Map<String, String> = emptyMap(),
        config: String = desktopConfig,
    ): ControllerAddressResolver {
        val files = mapOf(Path.of("/home/tester/.config/Boundary/config.json") to config)
        return ControllerAddressResolver(FakeLocatorEnvironment(Os.LINUX, variables), files::get)
    }

    private class FakeLocatorEnvironment(
        override val os: Os,
        private val variables: Map<String, String> = emptyMap(),
    ) : LocatorEnvironment {
        override val home: Path = Path.of(
            when (os) {
                Os.WINDOWS -> """C:\Users\tester"""
                Os.MAC -> "/Users/tester"
                Os.LINUX -> "/home/tester"
            },
        )

        override fun env(name: String): String? = if (os == Os.WINDOWS) {
            variables.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        } else {
            variables[name]
        }

        override fun isExecutable(path: Path): Boolean = error("Controller resolution does not probe executables")

        override fun runningProcessPaths(): List<Path> = error("Controller resolution does not inspect processes")

        override fun versionOutput(path: Path): String? = error("Controller resolution does not probe versions")
    }

    private companion object {
        const val desktopConfig = """{"logLevel":"info","clusterUrl":"https://controller.example"}"""
    }
}
