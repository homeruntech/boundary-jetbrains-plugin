package com.homeruntech.boundary.fake

import com.homeruntech.boundary.client.LaunchSpec
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class FakeResponse(
    val stdout: String = "",
    val stderr: String = "",
    val exit: Int = 0,
    val delayMs: Long = 0,
    val startup: FakeStartup? = null,
    val bindFails: Boolean = false,
    val forwardTo: Int? = null,
    val spawnChild: Boolean = false,
) {
    internal fun json(): JsonObject = buildJsonObject {
        put("stdout", stdout)
        put("stderr", stderr)
        put("exit", exit)
        put("delayMs", delayMs)
        startup?.let { put("startup", it.json()) }
        put("bindFails", bindFails)
        forwardTo?.let { put("forwardTo", it) }
        put("spawnChild", spawnChild)
    }
}

data class FakeStartup(
    val sessionId: String,
    val expiration: String,
    val connectionLimit: Int = -1,
    val address: String = "127.0.0.1",
    val announcedPort: Int? = null,
) {
    internal fun json(): JsonObject = buildJsonObject {
        put("address", address)
        announcedPort?.let { put("port", it) }
        put("protocol", "tcp")
        put("expiration", expiration)
        put("connection_limit", connectionLimit)
        put("session_id", sessionId)
    }
}

class FakeBoundaryScript(private val controller: String, private val proxyToken: String) {
    private val queues = mutableMapOf<String, MutableList<FakeResponse>>()

    fun respond(command: String, vararg responses: FakeResponse): FakeBoundaryScript = apply {
        require(command in FAKE_COMMANDS)
        queues.getOrPut(command, ::mutableListOf).addAll(responses)
    }

    fun writeTo(directory: Path): Run {
        val file = directory.resolve("fake-boundary.json")
        Files.writeString(file, buildJsonObject {
            put("controller", controller)
            put("proxyToken", proxyToken)
            put("commands", JsonObject(queues.mapValues { (_, responses) -> JsonArray(responses.map(FakeResponse::json)) }))
        }.toString())
        return Run(file, Files.createDirectory(directory.resolve("records")))
    }

    class Run(private val script: Path, private val record: Path) {
        fun executable(java: Path = javaExecutable()): List<String> =
            // Several short-lived JVMs can overlap with the test IDE and live proxies on CI.
            listOf(java.toString(), "-Xms8m", "-Xmx64m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
                "-cp", fakeClasspath, "com.homeruntech.boundary.fake.FakeBoundaryKt")

        fun environment(removedVariables: Set<String> = emptySet()): Map<String, String> = mapOf(
            "FAKE_BOUNDARY_SCRIPT" to script.toString(),
            "FAKE_BOUNDARY_RECORD" to record.toString(),
            "FAKE_BOUNDARY_REMOVED" to removedVariables.joinToString(","),
        )

        /** Use only for immediate responses. OS environment, streaming and lifetime tests need the executable. */
        internal fun completeCommand(spec: LaunchSpec): Process {
            val arguments = spec.command.drop(1)
            check(arguments.first() !in setOf("connect", "authenticate"))
            check(spec.environment["FAKE_BOUNDARY_REMOVED"].isNullOrEmpty())
            val invocation = prepareInvocation(arguments, spec.environment + environment()) ?: return ExitedProcess(exitCode = 2)
            val response = invocation.response
            invocation.ended()
            if (response == null) return ExitedProcess(exitCode = 2)
            check(response.getValue("delayMs").jsonPrimitive.long == 0L)
            return ExitedProcess(
                stdout = response.getValue("stdout").jsonPrimitive.content,
                stderr = response.getValue("stderr").jsonPrimitive.content,
                exitCode = response.getValue("exit").jsonPrimitive.int,
            )
        }

        fun recordText(): String = FakeRecord(record).read().joinToString("\n")

        fun invocations(): List<FakeInvocation> = events("invocation").map { entry ->
            FakeInvocation(
                entry.getValue("arguments").jsonArray.map { it.jsonPrimitive.content },
                entry.getValue("controllerMatches").jsonPrimitive.boolean,
                entry.getValue("proxyTokenMatches").jsonPrimitive.boolean,
                entry.getValue("removedVariables").jsonObject.mapValues { it.value.jsonPrimitive.boolean },
            )
        }

        fun recordedPort(): Int = events("listening").single().getValue("port").jsonPrimitive.int

        fun listeners(): List<Listener> = events("listening").map {
            Listener(it.getValue("port").jsonPrimitive.int, it.getValue("sessionId").jsonPrimitive.content)
        }

        class Listener(val port: Int, val sessionId: String)

        fun spawnedPid(): Long = events("spawned").single().getValue("pid").jsonPrimitive.long

        fun acceptedConnections(): Int = events("accepted").lastOrNull()?.getValue("count")?.jsonPrimitive?.int ?: 0

        fun awaitOutputWritten(): Boolean {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (System.nanoTime() < deadline) {
                if (events("output-written").isNotEmpty()) return true
                Thread.sleep(20)
            }
            return false
        }

        private fun events(event: String): List<JsonObject> = FakeRecord(record).read()
            .map { Json.parseToJsonElement(it).jsonObject }
            .filter { it["event"]?.jsonPrimitive?.content == event }
    }
}

class FakeInvocation(
    val arguments: List<String>,
    val controllerMatches: Boolean,
    val proxyTokenMatches: Boolean,
    val removedVariables: Map<String, Boolean>,
)

fun javaExecutable(home: Path = Path.of(System.getProperty("java.home"))): Path = home.resolve(
    if (System.getProperty("os.name").startsWith("Windows")) "bin/java.exe" else "bin/java",
)

private val fakeClasspath: String by lazy {
    listOf(FakeBoundaryScript::class.java, Unit::class.java, Json::class.java, KSerializer::class.java)
        .map { type ->
            val name = type.name.replace('.', '/') + ".class"
            val resource = checkNotNull(type.getResource("/$name")) { "Missing class resource: $name" }
            if (resource.protocol == "jar") {
                Path.of(URI.create(resource.file.substringBefore("!/")))
            } else {
                var root = Path.of(resource.toURI())
                repeat(name.count { it == '/' } + 1) { root = root.parent }
                root
            }
        }
        .distinct()
        .joinToString(File.pathSeparator)
}
