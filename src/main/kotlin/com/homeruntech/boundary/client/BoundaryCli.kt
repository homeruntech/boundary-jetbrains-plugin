package com.homeruntech.boundary.client

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class Listed<T>(val value: T, val signedIn: Boolean)

class BoundaryCli(
    private val executable: List<String>,
    private val controller: String,
    private val launcher: ProcessLauncher,
    private val environment: CommandEnvironment,
    private val timeout: Duration = 60.seconds,
) {
    suspend fun listTargets(): Listed<List<Target>> {
        val output = runCommand(listOf("targets", "list", "-recursive", "-format", "json"))
        return Listed(BoundaryJson.parseTargets(output.stdout), !hasNoTokenDiagnostic(output.stderr))
    }

    suspend fun listScopes(): Listed<Map<String, String>> {
        val output = runCommand(listOf("scopes", "list", "-recursive", "-format", "json"))
        return Listed(BoundaryJson.parseScopes(output.stdout), !hasNoTokenDiagnostic(output.stderr))
    }

    suspend fun listAuthMethods(): List<AuthMethod> {
        val output = runCommand(listOf("auth-methods", "list", "-recursive", "-format", "json"))
        return BoundaryJson.parseAuthMethods(output.stdout)
    }

    suspend fun authorizeSession(targetId: String, hostId: String?): AuthorizationResult {
        if (!boundaryId.matches(targetId) || (hostId != null && !boundaryId.matches(hostId))) {
            throw BoundaryException(BoundaryFailure.TargetNotFound)
        }
        val arguments = buildList {
            addAll(listOf("targets", "authorize-session", "-id", targetId))
            if (hostId != null) addAll(listOf("-host-id", hostId))
            addAll(listOf("-format", "json"))
        }
        return BoundaryJson.parseAuthorization(runCommand(arguments).stdout)
    }

    suspend fun startProxy(authorization: Authorization, fixedPort: Int?, startupTimeout: Duration = 15.seconds): ProxyProcess {
        val arguments = listOf("connect", "-listen-addr", LOOPBACK, "-listen-port", (fixedPort ?: 0).toString(), "-format", "json")
        val childEnvironment = environment.forProxy(controller, authorization.authorizationToken)
        return withProcess(arguments, childEnvironment, startupTimeout, BoundaryFailure.ProxyStartTimeout, keepRunning = true) { child ->
            val startupLine = Channel<String?>(1)
            val diagnostics = StartupDiagnostics()
            val stderr = child.readStderr { it.forEachLine(diagnostics::append) }
            child.readStdout { reader ->
                try {
                    startupLine.trySend(reader.readLine())
                } finally {
                    startupLine.close()
                }
                val buffer = CharArray(8192)
                while (reader.read(buffer) != -1) {
                    // Boundary can report connection counts and termination after the startup line.
                }
            }

            val line = startupLine.receiveCatching().getOrNull()
            if (line == null) {
                val exit = child.exitCode()
                stderr.await()
                throw BoundaryException(proxyExitFailure(exit, diagnostics.text(), fixedPort))
            }
            diagnostics.discard()
            val startup = BoundaryJson.parseProxyStartup(line)
            if (startup.address != LOOPBACK || startup.sessionId != authorization.sessionId ||
                (fixedPort != null && startup.port != fixedPort)
            ) {
                throw BoundaryException(BoundaryFailure.Unreadable(ResponsePart.PROXY_STARTUP))
            }
            ProxyProcess(startup.port, startup.sessionId, child)
        }
    }

    suspend fun cancelSession(sessionId: String, limit: Duration = 10.seconds): Boolean {
        if (!boundaryId.matches(sessionId)) return false
        return try {
            // Already canceling/terminated sessions return success. Ask for JSON so
            // a session removed by the controller is identifiable by kind, too.
            runCommand(listOf("sessions", "cancel", "-id", sessionId, "-format", "json"), limit)
            true
        } catch (e: BoundaryException) {
            e.failure == BoundaryFailure.TargetNotFound // API NotFound in the context of sessions cancel
        } catch (_: Exception) {
            false
        }
    }

    fun startSignIn(authMethodId: String?): SignInProcess {
        if (authMethodId != null && !isOidcAuthMethodId(authMethodId)) {
            throw BoundaryException(BoundaryFailure.UnsupportedAuthMethod)
        }
        val arguments = buildList {
            addAll(listOf("authenticate", "oidc", "-format", "table"))
            if (authMethodId != null) addAll(listOf("-auth-method-id", authMethodId))
        }
        return SignInProcess(start(arguments, environment.forCommand(controller)))
    }

    private suspend fun runCommand(arguments: List<String>, limit: Duration = timeout): CliOutput =
        withProcess(arguments, environment.forCommand(controller), limit, BoundaryFailure.ControllerUnreachable) { child ->
            val stdout = child.readStdout(BufferedReader::readText)
            val stderr = child.readStderr(BufferedReader::readText)
            val output = CliOutput(child.exitCode(), stdout.await(), stderr.await())
            classify(output)?.let { throw BoundaryException(it) }
            output
        }

    private fun start(arguments: List<String>, childEnvironment: Map<String, String>): CliProcess = try {
        CliProcess(launcher.start(LaunchSpec(executable + arguments, childEnvironment)))
    } catch (failure: BoundaryException) {
        throw failure
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw BoundaryException(BoundaryFailure.ClientMissing)
    }

    private suspend fun <T : Any> withProcess(
        arguments: List<String>,
        childEnvironment: Map<String, String>,
        limit: Duration,
        timeoutFailure: BoundaryFailure,
        keepRunning: Boolean = false,
        use: suspend (CliProcess) -> T,
    ): T {
        var child: CliProcess? = null
        var handedOff = false
        try {
            val result = withTimeoutOrNull(limit) {
                withContext(Dispatchers.IO) {
                    val started = start(arguments, childEnvironment)
                    child = started
                    use(started)
                }
            } ?: throw BoundaryException(timeoutFailure)
            handedOff = keepRunning
            return result
        } finally {
            if (!handedOff) child?.let { withContext(NonCancellable + Dispatchers.IO) { it.stop() } }
        }
    }
}

class ProxyProcess internal constructor(val port: Int, val sessionId: String, private val child: CliProcess) {
    val pid: Long get() = child.pid
    fun isAlive(): Boolean = child.isAlive()
    fun stop() = child.stop()
}

class SignInProcess internal constructor(private val child: CliProcess) {
    private val stdout = child.readStdout(::readSignInMarkers)
    private val stderr = child.readStderr(::readSignInMarkers)

    suspend fun await(limit: Duration = 5.minutes): SignInEnd {
        try {
            return withTimeoutOrNull(limit) {
                SignInEnd(child.exitCode(), stdout.await() + stderr.await())
            } ?: throw BoundaryException(BoundaryFailure.SignInFailed) // the browser step was not finished in time
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { child.stop() }
        }
    }

    fun cancel() = child.stop()
}

class SignInEnd(val exitCode: Int, val markers: Set<SignInMarker>)

enum class SignInMarker { NO_CREDENTIAL_STORE, NOT_OIDC }

private const val LOOPBACK = "127.0.0.1"
internal val boundaryId = Regex("[a-z]{1,10}_[A-Za-z0-9]{10}")

internal fun isOidcAuthMethodId(id: String): Boolean = id.startsWith("amoidc_") && boundaryId.matches(id)

private fun proxyExitFailure(exit: Int, stderr: String, fixedPort: Int?): BoundaryFailure {
    if (exit != 0 && fixedPort != null && stderr.lineSequence().any(::isAddressInUse)) {
        return BoundaryFailure.FixedPortInUse(fixedPort)
    }
    return classify(CliOutput(exit, "", stderr)) ?: BoundaryFailure.Unreadable(ResponsePart.PROXY_STARTUP)
}

private fun isAddressInUse(line: String): Boolean =
    line.contains("bind: address already in use", ignoreCase = true) ||
        line.contains("bind: Only one usage of each socket address", ignoreCase = true)

private fun readSignInMarkers(reader: BufferedReader): Set<SignInMarker> = buildSet {
    reader.forEachLine { line ->
        val text = line.trim()
        if (isUnavailableKeyring(text) ||
            text.startsWith("The token was not successfully saved to a system keyring.") ||
            text.startsWith("Storing the token in a keyring was disabled.") ||
            text.startsWith("Error fetching keyring information:") ||
            text.startsWith("Error saving auth token to ") ||
            text.startsWith("Error storing token in ")
        ) {
            add(SignInMarker.NO_CREDENTIAL_STORE)
        }
        if (text.contains("the command requires an auth method prefix of 'amoidc'") ||
            text.contains("is not an OIDC auth method", ignoreCase = true)
        ) {
            add(SignInMarker.NOT_OIDC)
        }
    }
}

private class StartupDiagnostics {
    private var buffer: StringBuilder? = StringBuilder()

    @Synchronized
    fun append(line: String) {
        val text = buffer ?: return
        val remaining = 64 * 1024 - text.length
        if (remaining > 0) text.append(line, 0, minOf(line.length, remaining - 1)).append('\n')
    }

    @Synchronized
    fun text(): String = buffer?.toString().orEmpty()

    @Synchronized
    fun discard() {
        buffer = null
    }
}
