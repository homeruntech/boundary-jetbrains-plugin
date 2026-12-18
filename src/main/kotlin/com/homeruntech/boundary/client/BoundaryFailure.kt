package com.homeruntech.boundary.client

import com.homeruntech.boundary.BoundaryBundle
import kotlinx.serialization.json.JsonObject

enum class ResponsePart { TARGETS, SCOPES, AUTH_METHODS, AUTHORIZATION, CREDENTIALS, PROXY_STARTUP, VERSION, ERROR }

sealed interface BoundaryFailure {
    val messageKey: String
    fun message(): String = BoundaryBundle.message(messageKey)

    data object SignedOut : BoundaryFailure {
        override val messageKey = "failure.signedOut"
    }

    data object PermissionDenied : BoundaryFailure {
        override val messageKey = "failure.permissionDenied"
    }

    data object TargetNotFound : BoundaryFailure {
        override val messageKey = "failure.targetNotFound"
    }

    data object NoWorker : BoundaryFailure {
        override val messageKey = "failure.noWorker"
    }

    class OtherApiRefusal(kind: String?) : BoundaryFailure {
        val kind: String? = kind?.takeIf(knownApiKinds::contains)
        override val messageKey = "failure.otherApiRefusal"
        override fun message(): String = BoundaryBundle.message(messageKey, kind ?: "unknown reason")
    }

    data object ControllerUnreachable : BoundaryFailure {
        override val messageKey = "failure.controllerUnreachable"
    }

    data class Unreadable(val part: ResponsePart) : BoundaryFailure {
        override val messageKey = "failure.unreadable"
        override fun message(): String = BoundaryBundle.message(messageKey, part.name.lowercase().replace('_', ' '))
    }

    data object ClientMissing : BoundaryFailure {
        override val messageKey = "failure.clientMissing"
    }

    data class ClientTooOld(val found: String, val minimum: String) : BoundaryFailure {
        override val messageKey = "failure.clientTooOld"
        override fun message(): String = BoundaryBundle.message(messageKey, found, minimum)
    }

    data object NoController : BoundaryFailure {
        override val messageKey = "failure.noController"
    }

    data object SshTunnelEnabled : BoundaryFailure {
        override val messageKey = "failure.sshTunnelEnabled"
    }

    data object JtdsLoggingUnsafe : BoundaryFailure {
        override val messageKey = "failure.jtdsLoggingUnsafe"
    }

    data object UnsupportedEnvironment : BoundaryFailure {
        override val messageKey = "failure.unsupportedEnvironment"
    }

    data class UnsupportedDriver(val driverName: String) : BoundaryFailure {
        override val messageKey = "failure.unsupportedDriver"
        override fun message(): String = BoundaryBundle.message(messageKey, driverName)
    }

    data class FixedPortInUse(val port: Int) : BoundaryFailure {
        override val messageKey = "failure.fixedPortInUse"
        override fun message(): String = BoundaryBundle.message(messageKey, port.toString())
    }

    data object ProxyStartTimeout : BoundaryFailure {
        override val messageKey = "failure.proxyStartTimeout"
    }

    data object RetryExhausted : BoundaryFailure {
        override val messageKey = "failure.retryExhausted"
    }

    data object CredentialsInUrl : BoundaryFailure {
        override val messageKey = "failure.credentialsInUrl"
    }

    data object SignInFailed : BoundaryFailure {
        override val messageKey = "failure.signInFailed"
    }

    data object NoCredentialStore : BoundaryFailure {
        override val messageKey = "failure.noCredentialStore"
    }

    data object UnsupportedAuthMethod : BoundaryFailure {
        override val messageKey = "failure.unsupportedAuthMethod"
    }

    data object AuthMethodAmbiguous : BoundaryFailure {
        override val messageKey = "failure.authMethodAmbiguous"
    }

    data object MissingTarget : BoundaryFailure {
        override val messageKey = "failure.missingTarget"
    }

    class UnsupportedSqlServerSetting(setting: String) : BoundaryFailure {
        val setting: String = sqlServerSettingNames[setting.lowercase()] ?: "an unsupported SQL Server setting"
        override val messageKey = "failure.unsupportedSqlServerSetting"
        override fun message(): String = BoundaryBundle.message(messageKey, setting)
    }

    data object ControllerMismatch : BoundaryFailure {
        override val messageKey = "failure.controllerMismatch"
    }

    class CancelFailed(sessionId: String) : BoundaryFailure {
        val sessionId: String = validatedSessionId(sessionId) ?: "<session-id>"
        override val messageKey = "failure.cancelFailed"
        override fun message(): String = BoundaryBundle.message(messageKey, sessionId)
    }

    class ConnectionFailed(sqlState: String?) : BoundaryFailure {
        val sqlState: String? = sqlState?.takeIf(sqlStatePattern::matches)
        override val messageKey = "failure.connectionFailed"
        override fun message(): String = BoundaryBundle.message(messageKey, sqlState ?: "unknown")
    }
}

class BoundaryException(val failure: BoundaryFailure) : Exception(failure.message(), null)

fun classify(output: CliOutput): BoundaryFailure? {
    if (output.exitCode == 0) return null

    val stderr = readJsonObject(jsonDocument(output.stderr))
    val stderrError = stderr?.string("error")
    if (output.stderr.lineSequence().any { isUnavailableKeyring(it.trim()) } ||
        stderrError?.let(::isUnavailableKeyring) == true
    ) {
        return BoundaryFailure.NoCredentialStore
    }
    val stdout = readJsonObject(jsonDocument(output.stdout))
    val apiError = stdout?.get("api_error") as? JsonObject ?: stderr?.get("api_error") as? JsonObject
    // A signed-out client that cannot reach the controller prints the no-token lines and a client error. Signing
    // in cannot work until the controller is reachable, so the network repair comes first.
    if (apiError == null && (stdout?.string("error") != null || stderrError != null)) {
        return BoundaryFailure.ControllerUnreachable
    }
    if (hasNoTokenDiagnostic(output.stderr)) return BoundaryFailure.SignedOut

    if (apiError != null) {
        return when (val kind = apiError.string("kind")) {
            "Unauthenticated" -> BoundaryFailure.SignedOut
            "PermissionDenied" -> BoundaryFailure.PermissionDenied
            "NotFound" -> BoundaryFailure.TargetNotFound
            "FailedPrecondition" -> BoundaryFailure.NoWorker
            else -> BoundaryFailure.OtherApiRefusal(kind)
        }
    }

    return if (stdout?.string("error") != null || stderrError != null) {
        BoundaryFailure.ControllerUnreachable
    } else {
        BoundaryFailure.Unreadable(ResponsePart.ERROR)
    }
}

fun hasNoTokenDiagnostic(stderr: String): Boolean = stderr.lineSequence().any { line ->
    line.trim() in noTokenDiagnostics
}

private val noTokenDiagnostics = setOf(
    "No saved credential found, continuing without",
    "no token found",
    "base.ReadTokenFromKeyring: failed to get token from keyring: The specified item could not be found in the keyring",
)

private val unavailableLinuxKeyring = Regex(
    """Keyring type "(pass|secret-service)" is not available on this machine\. For help with setting up keyrings, see https://www\.boundaryproject\.io/docs/api-clients/cli\.""",
)

internal fun isUnavailableKeyring(text: String): Boolean =
    text == "base.ReadTokenFromKeyring: failed to open keyring: Specified keyring backend not available" ||
        unavailableLinuxKeyring.matches(text.removePrefix("Error creating API client: "))

// The v0.21.3 controller uses gRPC code names; api/apierror.go also defines a list-token error.
private val knownApiKinds = setOf(
    "Canceled", "Unknown", "InvalidArgument", "DeadlineExceeded", "NotFound", "AlreadyExists",
    "PermissionDenied", "ResourceExhausted", "FailedPrecondition", "Aborted", "OutOfRange",
    "Unimplemented", "Internal", "Unavailable", "DataLoss", "Unauthenticated", "invalid list token",
)

private val sqlStatePattern = Regex("[0-9A-Z]{5}")
private val sqlServerSettingNames = listOf(
    "failoverPartner", "multiSubnetFailover", "integratedSecurity", "authentication", "authenticationScheme",
    "accessToken", "serverName", "server", "portNumber", "port", "instanceName", "user", "userName", "password",
    "databaseName", "database", "encrypt", "trustServerCertificate", "connectRetryCount", "URL",
    "attachDbFilename", "persistSecurityInfo", "userInstance", "domain", "namedPipe", "instance", "ssl", "TDS",
    "applicationIntent",
).associateBy { it.lowercase() }
