package com.homeruntech.boundary.client

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.BufferedReader
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class LaunchSpec(val command: List<String>, val environment: Map<String, String>) {
    override fun toString(): String = "LaunchSpec(executable=${command.firstOrNull()}, environment=${environment.keys})"
}

interface ProcessLauncher {
    fun start(spec: LaunchSpec): Process
}

class SystemProcessLauncher : ProcessLauncher {
    override fun start(spec: LaunchSpec): Process =
        ProcessBuilder(spec.command).apply {
            environment().clear()
            environment().putAll(spec.environment)
        }.start()
}

internal class CliProcess(private val process: Process) {
    private var stopped = false
    val pid: Long get() = process.pid()

    fun isAlive(): Boolean = process.isAlive

    suspend fun exitCode(): Int = runInterruptible(Dispatchers.IO) { process.waitFor() }

    fun <T> readStdout(read: (BufferedReader) -> T): Deferred<T> = drain(process.inputStream, read)

    fun <T> readStderr(read: (BufferedReader) -> T): Deferred<T> = drain(process.errorStream, read)

    @Synchronized
    fun stop() {
        if (stopped) return
        stopped = true

        // Take the snapshot while the children still belong to this process.
        val children = try {
            process.descendants().use { it.toList() }
        } catch (_: SecurityException) {
            emptyList()
        }
        try {
            children.forEach { it.destroyForcibly() }
        } finally {
            process.destroyForcibly()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        try {
            // Wait on the launched Process's native handle, including on Windows where PID lookup can race teardown.
            process.waitFor(2, TimeUnit.SECONDS)
            val exits = children.map { it.onExit() }
            CompletableFuture.allOf(*exits.toTypedArray()).get(
                (deadline - System.nanoTime()).coerceAtLeast(0),
                TimeUnit.NANOSECONDS,
            )
        } catch (_: TimeoutException) {
            // The OS has already been asked to terminate every handle.
        } catch (_: ExecutionException) {
            // An exit notification can fail after the handle has been destroyed.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun <T> drain(stream: InputStream, read: (BufferedReader) -> T): Deferred<T> {
        val result = CompletableDeferred<T>()
        Thread.startVirtualThread {
            try {
                result.complete(stream.bufferedReader(Charsets.UTF_8).use(read))
            } catch (_: Exception) {
                result.completeExceptionally(BoundaryException(BoundaryFailure.ControllerUnreachable))
            }
        }
        return result
    }
}
