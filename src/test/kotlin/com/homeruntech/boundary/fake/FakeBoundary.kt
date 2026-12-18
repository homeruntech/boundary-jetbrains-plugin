package com.homeruntech.boundary.fake

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlin.system.exitProcess

internal val FAKE_COMMANDS = setOf(
    "version", "targets list", "scopes list", "auth-methods list", "targets authorize-session", "connect", "sessions cancel",
    "authenticate oidc",
)

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--hold"))) {
        Thread.sleep(60_000)
        return
    }
    val invocation = prepareInvocation(args.toList(), System.getenv()) ?: exitProcess(2)
    Runtime.getRuntime().addShutdownHook(Thread(invocation::ended))
    val response = invocation.response ?: exitProcess(2)
    Thread.sleep(response.getValue("delayMs").jsonPrimitive.long)
    if (invocation.command == "connect") {
        val startup = response["startup"]?.jsonObject
        if (startup != null || response.getValue("bindFails").jsonPrimitive.boolean) {
            exitProcess(connect(args, invocation.record, invocation.index, response, startup))
        }
    }
    writeOutput(response)
    exitProcess(response.getValue("exit").jsonPrimitive.int)
}

internal class RecordedInvocation(
    val command: String,
    val index: Int,
    val record: FakeRecord,
    val response: JsonObject?,
) {
    fun ended() = record.event("ended", command, index)
}

internal fun prepareInvocation(args: List<String>, environment: Map<String, String>): RecordedInvocation? {
    val script = Json.parseToJsonElement(Files.readString(Path.of(environment.getValue("FAKE_BOUNDARY_SCRIPT")))).jsonObject
    val record = FakeRecord(Path.of(environment.getValue("FAKE_BOUNDARY_RECORD")))
    val command = FAKE_COMMANDS.firstOrNull { args.take(it.count { c -> c == ' ' } + 1).joinToString(" ") == it }
        ?: return null
    val expectedToken = script.getValue("proxyToken").jsonPrimitive.content
    val removed = environment["FAKE_BOUNDARY_REMOVED"].orEmpty().split(',').filter(String::isNotEmpty)
    val token = environment["BOUNDARY_CONNECT_AUTHZ_TOKEN"]
    val index = record.invocation(command) {
        put("arguments", JsonArray(args.map { JsonPrimitive(recordableArgument(it, expectedToken)) }))
        put("controllerMatches", environment["BOUNDARY_ADDR"] == script["controller"]?.jsonPrimitive?.content)
        put("proxyTokenMatches", if (command == "connect") token == expectedToken else token == null)
        put("removedVariables", buildJsonObject {
            for (name in removed) put(name, environment.keys.none { it.equals(name, ignoreCase = true) })
        })
    }
    val response = script.getValue("commands").jsonObject[command]?.jsonArray?.getOrNull(index)?.jsonObject
    return RecordedInvocation(command, index, record, response)
}

private fun connect(args: Array<String>, record: FakeRecord, index: Int, response: JsonObject, startup: JsonObject?): Int {
    val port = args.getOrNull(args.indexOf("-listen-port") + 1)?.toIntOrNull() ?: return 2
    val address = args.getOrNull(args.indexOf("-listen-addr") + 1)
    if (address != "127.0.0.1") return 2

    ServerSocket().use { server ->
        try {
            if (response.getValue("bindFails").jsonPrimitive.boolean) throw BindException()
            server.bind(InetSocketAddress(address, port))
        } catch (_: BindException) {
            val reason = if (System.getProperty("os.name").startsWith("Windows")) {
                "bind: Only one usage of each socket address (protocol/network address/port) is normally permitted."
            } else {
                "bind: address already in use"
            }
            System.err.println("""{"error":"Could not create client proxy: listen tcp $address:$port: $reason"}""")
            return 2
        }
        if (startup == null) return 2
        if (response.getValue("spawnChild").jsonPrimitive.boolean) {
            val child = ProcessBuilder(
                javaExecutable().toString(), "-cp", System.getProperty("java.class.path"),
                "com.homeruntech.boundary.fake.FakeBoundaryKt", "--hold",
            ).apply { environment().clear() }.start()
            record.event("spawned", "connect", index) { put("pid", child.pid()) }
        }
        record.event("listening", "connect", index) {
            put("port", server.localPort)
            put("sessionId", startup.getValue("session_id"))
        }
        println(JsonObject(mapOf("port" to JsonPrimitive(server.localPort)) + startup))
        System.out.flush()
        writeOutput(response)
        record.event("output-written", "connect", index)
        val forwardTo = response["forwardTo"]?.jsonPrimitive?.int
        var accepted = 0
        while (true) {
            val incoming = server.accept()
            record.event("accepted", "connect", index) { put("count", ++accepted) }
            if (forwardTo == null) incoming.close() else Thread.startVirtualThread { forward(incoming, forwardTo) }
        }
    }
}

private fun writeOutput(response: JsonObject) {
    System.out.print(response.getValue("stdout").jsonPrimitive.content)
    System.err.print(response.getValue("stderr").jsonPrimitive.content)
}

private fun forward(incoming: Socket, port: Int) {
    incoming.use { client ->
        try {
            Socket("127.0.0.1", port).use { destination ->
                val upload = Thread.startVirtualThread { relay(client, destination) }
                relay(destination, client)
                upload.join()
            }
        } catch (_: IOException) {
            // The test peer can close either side while copying.
        }
    }
}

private fun relay(source: Socket, destination: Socket) {
    try {
        source.getInputStream().transferTo(destination.getOutputStream())
        destination.shutdownOutput()
    } catch (_: IOException) {
        // Closing the source unblocks the copy in the other direction.
        source.close()
    }
}

private val argumentId = Regex("[a-z]{1,10}_[A-Za-z0-9]{10}")
private val argumentPort = Regex("[0-9]{1,5}")
private val argumentWords = FAKE_COMMANDS.flatMap { it.split(' ') }.toSet() + setOf(
    "-recursive", "-format", "json", "table", "-id", "-host-id", "-auth-method-id",
    "-listen-addr", "-listen-port", "127.0.0.1",
)

private fun recordableArgument(value: String, expectedToken: String): String =
    if (value != expectedToken && (value in argumentWords || argumentId.matches(value) || argumentPort.matches(value))) {
        value
    } else {
        "<redacted>"
    }

/** Atomic claims work across JVMs. Readers only open completed, immutable records. */
internal class FakeRecord(private val directory: Path) {
    fun read(): List<String> = Files.list(directory).use { files ->
        files.filter { it.fileName.toString().endsWith(".json") }.sorted().map { Files.readString(it) }.toList()
    }

    fun invocation(command: String, fields: JsonObjectBuilder.() -> Unit): Int {
        val next = claim(command)
        append("invocation", command, next, fields)
        return next
    }

    fun event(event: String, command: String, index: Int, fields: JsonObjectBuilder.() -> Unit = {}) {
        append(event, command, index, fields)
    }

    private fun claim(queue: String): Int {
        var index = 0
        while (true) {
            try {
                Files.createFile(directory.resolve("$queue-$index.claim"))
                return index
            } catch (_: FileAlreadyExistsException) {
                index++
            }
        }
    }

    private fun append(event: String, command: String, index: Int, fields: JsonObjectBuilder.() -> Unit) {
        val entry = buildJsonObject {
            put("event", event)
            put("command", command)
            put("index", index)
            fields()
        }
        val sequence = claim("event").toString().padStart(8, '0')
        val staging = Files.writeString(directory.resolve("$sequence.tmp"), entry.toString())
        Files.move(staging, directory.resolve("$sequence.json"), ATOMIC_MOVE)
    }
}
