package com.homeruntech.boundary.client

import java.nio.file.InvalidPathException
import java.nio.file.Path

enum class Os { WINDOWS, MAC, LINUX }

interface LocatorEnvironment {
    val os: Os
    val home: Path

    /** Reads a variable according to [os], with case-insensitive names on Windows. */
    fun env(name: String): String?

    /** Checks executability using the path lookup rules of [os]. */
    fun isExecutable(path: Path): Boolean

    fun runningProcessPaths(): List<Path>

    /** Resolves an absolute path and its links, or returns null if it cannot be resolved. */
    fun realPath(path: Path): Path? = null

    fun isOwnedByCurrentUser(path: Path): Boolean = false

    /** Returns `boundary version` stdout, or null if the probe fails or exceeds 10 seconds. */
    fun versionOutput(path: Path): String?
}

data class LocatedClient(val path: Path, val version: String, val source: ClientSource)

enum class ClientSource { SETTINGS, PATH, KNOWN_LOCATION, DESKTOP }

sealed interface LocateResult {
    class Found(val client: LocatedClient) : LocateResult
    class TooOld(val path: Path, val version: String) : LocateResult
    object Missing : LocateResult
}

class BoundaryClientLocator(private val environment: LocatorEnvironment) {
    private val windows = environment.os == Os.WINDOWS
    private val separator = if (windows) '\\' else '/'
    private val executableName = if (windows) "boundary.exe" else "boundary"

    fun locate(settingsPath: Path?): LocateResult {
        var firstTooOld: LocateResult.TooOld? = null
        val candidates = candidates(settingsPath).distinctBy { (path, _) -> pathKey(path) }
        for ((path, source) in candidates) {
            if (!environment.isExecutable(path)) continue
            val output = environment.versionOutput(path) ?: continue
            val version = parseClientVersion(output) ?: continue
            if (meetsMinimumVersion(version)) {
                return LocateResult.Found(LocatedClient(path, version, source))
            }
            if (firstTooOld == null) firstTooOld = LocateResult.TooOld(path, version)
        }
        return firstTooOld ?: LocateResult.Missing
    }

    private fun pathKey(path: Path): String =
        if (windows) path.toString().replace('/', '\\').lowercase() else path.toString()

    private fun candidates(settingsPath: Path?): Sequence<Pair<Path, ClientSource>> = sequence {
        if (settingsPath != null) yield(settingsPath to ClientSource.SETTINGS)
        yieldAll(onPath().map { it to ClientSource.PATH })
        yieldAll(knownCliPaths().map { it to ClientSource.KNOWN_LOCATION })

        val known = knownDesktopPaths().toList()
        val knownKeys = known.map(::pathKey).toSet()
        for (candidate in runningDesktopPaths() + known.asSequence()) {
            // Neither a process name nor a link inside a known install location establishes trust.
            val path = environment.realPath(candidate) ?: continue
            if (pathKey(path) in knownKeys || environment.isOwnedByCurrentUser(path)) {
                yield(path to ClientSource.DESKTOP)
            }
        }
    }

    private fun onPath(): Sequence<Path> {
        val path = environment.env("PATH") ?: return emptySequence()
        // On Windows only boundary.exe is accepted, whatever PATHEXT says: a .bat or .cmd file runs through
        // cmd.exe, which re-parses its arguments, and arguments include values from data source settings.
        return path.splitToSequence(if (windows) ';' else ':')
            .map { if (windows) it.removeSurrounding("\"") else it }
            .filter { it.isNotBlank() && isAbsoluteDirectory(it) }
            .mapNotNull { childPath(it, executableName) }
    }

    // A relative PATH entry (".", "bin", "C:dir", "\dir") resolves against the IDE's working directory, which a
    // project could plant an executable in.
    private fun isAbsoluteDirectory(directory: String): Boolean =
        if (windows) {
            windowsAbsolute.matches(directory) || directory.startsWith("""\\""")
        } else {
            directory.startsWith('/')
        }

    private fun knownCliPaths(): Sequence<Path> {
        val directories = when (environment.os) {
            Os.WINDOWS -> listOfNotNull(
                environmentDirectory("LOCALAPPDATA")?.let { "$it/Microsoft/WinGet/Links" },
                "${environment.home}/scoop/shims",
                "C:/ProgramData/chocolatey/bin",
            )
            Os.MAC -> listOf("/opt/homebrew/bin", "/usr/local/bin")
            Os.LINUX -> listOf("/usr/bin", "${environment.home}/.local/bin")
        }
        return directories.asSequence().mapNotNull { childPath(it, executableName) }
    }

    private fun runningDesktopPaths(): Sequence<Path> {
        val processName = if (windows) "boundary-desktop.exe" else "boundary-desktop"
        return environment.runningProcessPaths().asSequence().mapNotNull { process ->
            // A Windows path is opaque to Path.parent on a Unix host. Split using the selected OS's separator.
            val path = if (windows) {
                process.toString().replace('/', '\\')
            } else {
                process.toString().replace(process.fileSystem.separator, "/")
            }
            val lastSeparator = path.lastIndexOf(separator)
            if (lastSeparator < 0 || !path.substring(lastSeparator + 1).equals(processName, ignoreCase = windows)) {
                null
            } else {
                childPath(path.substring(0, lastSeparator + 1), "resources/cli/$executableName")
            }
        }
    }

    private fun knownDesktopPaths(): Sequence<Path> {
        val directories = when (environment.os) {
            Os.WINDOWS -> listOfNotNull(
                environmentDirectory("LOCALAPPDATA")?.let { "$it/Programs/Boundary Desktop/resources/cli" },
                environmentDirectory("ProgramFiles")?.let { "$it/Boundary/resources/cli" },
            )
            Os.MAC -> listOf(
                "/Applications/Boundary.app/Contents/Resources/cli",
                "${environment.home}/Applications/Boundary.app/Contents/Resources/cli",
            )
            Os.LINUX -> listOf(
                "/opt/Boundary/resources/cli",
                "${environment.home}/.local/share/Boundary/resources/cli",
            )
        }
        return directories.asSequence().mapNotNull { childPath(it, executableName) }
    }

    private fun environmentDirectory(name: String): String? = environment.env(name)?.takeIf { it.isNotBlank() }

    private fun childPath(directory: String, relative: String): Path? {
        val path = if (windows) {
            directory.replace('/', '\\').trimEnd('\\') + '\\' + relative.replace('/', '\\')
        } else {
            directory.trimEnd('/') + '/' + relative
        }
        return try {
            Path.of(path)
        } catch (_: InvalidPathException) {
            // A malformed directory from the environment must not prevent the next candidate from being tried.
            null
        }
    }
}

fun parseClientVersion(output: String): String? =
    output.lineSequence()
        .mapNotNull { versionLine.matchEntire(it)?.groupValues?.get(1) }
        .firstOrNull(clientVersion::matches)

const val MINIMUM_CLIENT_VERSION = "0.19.5"

private val windowsAbsolute = Regex("""[A-Za-z]:[\\/].*""")

private val versionLine = Regex("""\s*Version Number:\s*(\S+)\s*""")
private val clientVersion = Regex("""[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?""")
private val minimumVersionComponents = versionComponents(MINIMUM_CLIENT_VERSION)

private fun versionComponents(version: String) =
    version.substringBefore('+').substringBefore('-').split('.').map { it.toBigInteger() }

private fun meetsMinimumVersion(version: String): Boolean {
    val components = versionComponents(version)
    for (index in minimumVersionComponents.indices) {
        val comparison = components[index].compareTo(minimumVersionComponents[index])
        if (comparison != 0) return comparison > 0
    }
    // At the same numeric version, a pre-release is older than the minimum release.
    return '-' !in version.substringBefore('+')
}
