package com.homeruntech.boundary.client

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.format.DateTimeParseException

data class Target(
    val id: String,
    val name: String?,
    val description: String?,
    val type: String,
    val address: String?,
    val scopeId: String,
    val scopeName: String?,
    val parentScopeId: String?,
    val defaultPort: Int?,
    val sessionConnectionLimit: Int?,
    val sessionMaxSeconds: Long?,
    val canAuthorizeSession: Boolean?,
)

data class AuthMethod(
    val id: String,
    val type: String,
    val scopeId: String,
    val isPrimary: Boolean,
    val name: String?,
)

class Authorization(
    val sessionId: String,
    val authorizationToken: String,
    val expiration: Instant,
    val connectionLimit: Int,
    val username: String,
    val password: String,
) {
    override fun toString(): String = "Authorization(sessionId=${validatedSessionId(sessionId) ?: "unknown"})"
}

sealed interface AuthorizationResult {
    class Usable(val authorization: Authorization) : AuthorizationResult
    class Unusable(val sessionId: String?, val part: ResponsePart) : AuthorizationResult
}

data class ProxyStartup(
    val address: String,
    val port: Int,
    val sessionId: String,
    val expiration: Instant?,
    val connectionLimit: Int?,
)

class CliOutput(val exitCode: Int, val stdout: String, val stderr: String) {
    override fun toString(): String =
        "CliOutput(exitCode=$exitCode, stdoutLength=${stdout.length}, stderrLength=${stderr.length})"
}

object BoundaryJson {
    fun parseTargets(stdout: String): List<Target> = readItems(stdout, ResponsePart.TARGETS).mapNotNull { entry ->
        val target = entry as? JsonObject ?: return@mapNotNull null
        val id = target.nonBlankString("id") ?: return@mapNotNull null
        val type = target.nonBlankString("type") ?: return@mapNotNull null
        val scopeId = target.nonBlankString("scope_id") ?: return@mapNotNull null
        val scope = target["scope"] as? JsonObject
        val attributes = target["attributes"] as? JsonObject
        val actions = target["authorized_actions"] as? JsonArray

        Target(
            id = id,
            name = target.string("name"),
            description = target.string("description"),
            type = type,
            address = target.string("address"),
            scopeId = scopeId,
            scopeName = scope?.string("name"),
            parentScopeId = scope?.string("parent_scope_id"),
            defaultPort = attributes?.int("default_port"),
            sessionConnectionLimit = target.int("session_connection_limit"),
            sessionMaxSeconds = target.number("session_max_seconds")?.toLongOrNull(),
            canAuthorizeSession = actions?.contains(JsonPrimitive("authorize-session")),
        )
    }

    fun parseScopes(stdout: String): Map<String, String> =
        readItems(stdout, ResponsePart.SCOPES).mapNotNull { entry ->
            val scope = entry as? JsonObject ?: return@mapNotNull null
            val id = scope.nonBlankString("id") ?: return@mapNotNull null
            val name = scope.string("name") ?: return@mapNotNull null
            id to name
        }.toMap()

    fun parseAuthMethods(stdout: String): List<AuthMethod> {
        val part = ResponsePart.AUTH_METHODS
        return readItems(stdout, part).map { entry ->
            val method = entry as? JsonObject ?: unreadable(part)
            val id = method.string("id")?.takeIf(boundaryId::matches) ?: unreadable(part)
            val type = method.nonBlankString("type") ?: unreadable(part)
            val scopeId = method.string("scope_id")?.takeIf { it == "global" || boundaryId.matches(it) }
                ?: unreadable(part)
            val name = method.string("name")
            if (name == null && method.hasValue("name")) unreadable(part)

            // The CLI omits is_primary when it is false.
            val isPrimary = when (method["is_primary"]) {
                null, JsonPrimitive(false) -> false
                JsonPrimitive(true) -> true
                else -> unreadable(part)
            }
            AuthMethod(id, type, scopeId, isPrimary, name)
        }
    }

    fun parseAuthorization(stdout: String): AuthorizationResult {
        val document = jsonDocument(stdout)
        val response = readJsonObject(document) ?: return AuthorizationResult.Unusable(
            document?.let(::recoverSessionId),
            ResponsePart.AUTHORIZATION,
        )
        val item = response["item"] as? JsonObject
        val sessionId = validatedSessionId(item?.string("session_id"))
        if (item == null || sessionId == null) return AuthorizationResult.Unusable(sessionId, ResponsePart.AUTHORIZATION)

        val token = item.nonBlankString("authorization_token")
        val expiration = parseInstant(item.string("expiration"))
        val limit = item.connectionLimit()
        if (token == null || expiration == null || limit == null) {
            return AuthorizationResult.Unusable(sessionId, ResponsePart.AUTHORIZATION)
        }

        val firstCredential = (item["credentials"] as? JsonArray)?.firstOrNull() as? JsonObject
        val credential = firstCredential?.get("credential") as? JsonObject
        val username = credential?.nonBlankString("username")
        val password = credential?.nonBlankString("password")
        if (username == null || password == null) {
            return AuthorizationResult.Unusable(sessionId, ResponsePart.CREDENTIALS)
        }
        return AuthorizationResult.Usable(Authorization(sessionId, token, expiration, limit, username, password))
    }

    fun parseProxyStartup(line: String): ProxyStartup {
        val response = readJsonObject(jsonDocument(line)) ?: unreadable(ResponsePart.PROXY_STARTUP)
        val address = response.nonBlankString("address") ?: unreadable(ResponsePart.PROXY_STARTUP)
        val port = response.int("port")?.takeIf { it in 1..65535 } ?: unreadable(ResponsePart.PROXY_STARTUP)
        val sessionId = validatedSessionId(response.string("session_id")) ?: unreadable(ResponsePart.PROXY_STARTUP)
        val expiration = parseInstant(response.string("expiration"))
        val limit = response.connectionLimit()
        if ((expiration == null && response.hasValue("expiration")) ||
            (limit == null && response.hasValue("connection_limit"))
        ) {
            unreadable(ResponsePart.PROXY_STARTUP)
        }
        return ProxyStartup(address, port, sessionId, expiration, limit)
    }

    private fun readItems(output: String, part: ResponsePart): List<JsonElement> {
        val response = readJsonObject(jsonDocument(output)) ?: unreadable(part)
        return when (val items = response["items"]) {
            is JsonArray -> items
            JsonNull -> emptyList()
            null -> {
                // Boundary's CLI formatter omits items if the API omitted them.
                if (response.int("status_code") in 200..299) emptyList() else unreadable(part)
            }
            else -> unreadable(part)
        }
    }
}

// Boundary's db.NewPublicId generates ten base62 characters after the resource prefix.
private const val SESSION_ID_FORM = "s_[A-Za-z0-9]{10}"
private val sessionIdPattern = Regex(SESSION_ID_FORM)
private val sessionIdField = Regex("(?<!\\\\)\"session_id\"\\s*:\\s*\"($SESSION_ID_FORM)\"")

internal fun validatedSessionId(id: String?): String? = id?.takeIf(sessionIdPattern::matches)

// A malformed response with conflicting ids gives no safe choice of session to cancel.
private fun recoverSessionId(document: String): String? =
    sessionIdField.findAll(document).map { it.groupValues[1] }.distinct().take(2).singleOrNull()

internal fun jsonDocument(output: String): String? {
    val document = output.lineSequence().dropWhile { !it.trimStart().startsWith('{') }.joinToString("\n")
    return document.trimStart().ifEmpty { null }
}

internal fun readJsonObject(document: String?): JsonObject? = try {
    document?.let { Json.parseToJsonElement(it) as? JsonObject }
} catch (_: SerializationException) {
    null
}

internal fun JsonObject.string(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.nonBlankString(key: String): String? = string(key)?.takeIf { it.isNotBlank() }

private fun JsonObject.number(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.content

private fun JsonObject.int(key: String): Int? = number(key)?.toIntOrNull()

private fun JsonObject.connectionLimit(): Int? = int("connection_limit")?.takeIf { it == -1 || it > 0 }

private fun JsonObject.hasValue(key: String): Boolean = get(key)?.let { it != JsonNull } == true

private fun parseInstant(value: String?): Instant? = try {
    value?.let(Instant::parse)
} catch (_: DateTimeParseException) {
    null
}

private fun unreadable(part: ResponsePart): Nothing = throw BoundaryException(BoundaryFailure.Unreadable(part))
