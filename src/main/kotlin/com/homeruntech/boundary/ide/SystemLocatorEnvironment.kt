package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.CliProcess
import com.homeruntech.boundary.client.CommandEnvironment
import com.homeruntech.boundary.client.LaunchSpec
import com.homeruntech.boundary.client.LocatorEnvironment
import com.homeruntech.boundary.client.Os
import com.homeruntech.boundary.client.ProcessLauncher
import com.intellij.openapi.util.SystemInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

class SystemLocatorEnvironment(private val launcher: ProcessLauncher) : LocatorEnvironment {
    override val os: Os
        get() = when {
            SystemInfo.isWindows -> Os.WINDOWS
            SystemInfo.isMac -> Os.MAC
            else -> Os.LINUX
        }

    override val home: Path
        get() = Path.of(System.getProperty("user.home"))

    override fun env(name: String): String? = System.getenv(name)

    override fun isExecutable(path: Path): Boolean =
        path.isAbsolute && Files.isRegularFile(path) && Files.isExecutable(path) &&
            (os != Os.WINDOWS || path.fileName.toString().endsWith(".exe", ignoreCase = true))

    override fun realPath(path: Path): Path? =
        readFileMetadata { path.takeIf { it.isAbsolute }?.toRealPath() }

    override fun isOwnedByCurrentUser(path: Path): Boolean = readFileMetadata {
        val user = ProcessHandle.current().info().user().orElse(null) ?: return false
        val principal = path.fileSystem.userPrincipalLookupService.lookupPrincipalByName(user)
        Files.getOwner(path) == principal
    } == true

    private inline fun <T> readFileMetadata(read: () -> T): T? = try {
        read()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: UnsupportedOperationException) {
        null
    }

    override fun runningProcessPaths(): List<Path> = try {
        ProcessHandle.allProcesses().use { processes ->
            processes.iterator().asSequence()
                .mapNotNull { it.info().command().orElse(null) }
                .mapNotNull { command ->
                    try {
                        Path.of(command)
                    } catch (_: InvalidPathException) {
                        null
                    }
                }
                .toList()
        }
    } catch (_: SecurityException) {
        emptyList()
    }

    override fun versionOutput(path: Path): String? = try {
        // The version command is local and does not need a controller.
        val environment = CommandEnvironment(System.getenv()).forCommand("")
        runBlocking {
            var child: CliProcess? = null
            try {
                withTimeoutOrNull(10.seconds) {
                    withContext(Dispatchers.IO) {
                        val started = CliProcess(launcher.start(LaunchSpec(listOf(path.toString(), "version"), environment)))
                        child = started
                        val stdout = started.readStdout(BufferedReader::readText)
                        val stderr = started.readStderr { it.forEachLine {} }
                        val exit = started.exitCode()
                        stderr.await()
                        stdout.await().takeIf { exit == 0 }
                    }
                }
            } finally {
                child?.let { withContext(NonCancellable + Dispatchers.IO) { it.stop() } }
            }
        }
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (_: Exception) {
        null
    }
}
