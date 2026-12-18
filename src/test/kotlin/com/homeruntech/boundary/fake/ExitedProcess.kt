package com.homeruntech.boundary.fake

import java.io.OutputStream
import java.util.stream.Stream

internal class ExitedProcess(
    stdout: String = "",
    private val exitCode: Int = 0,
    stderr: String = "",
) : Process() {
    private val output = stdout.byteInputStream()
    private val error = stderr.byteInputStream()

    override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
    override fun getInputStream() = output
    override fun getErrorStream() = error
    override fun waitFor(): Int = exitCode
    override fun exitValue(): Int = exitCode
    override fun destroy() = Unit
    override fun descendants(): Stream<ProcessHandle> = Stream.empty()
}
