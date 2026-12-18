package com.homeruntech.boundary.driver

import com.homeruntech.boundary.client.BoundaryFailure

sealed interface Routing {
    // Apply remove before set: an existing property can have the same spelling as its replacement.
    class Routed(val url: String, val set: Map<String, String>, val remove: Set<String>) : Routing
    class Refused(val failure: BoundaryFailure) : Routing
}

interface DriverProfile {
    val id: String
    val displayName: String
    val defaultPort: Int

    fun supports(driverClass: String?): Boolean
    fun matches(driverClass: String?, url: String): Boolean
    /**
     * The URL of a new Boundary data source. [host] is a placeholder that never resolves: the provider replaces it with
     * the proxy at every connection. Null when the driver cannot encode the database name as a single value.
     */
    fun initialUrl(port: Int, database: String?, host: String = PLACEHOLDER_HOST): String?
    /** Null for an unreadable URL. Conversion must refuse it before clearing saved credentials. */
    fun hasUrlCredentials(url: String): Boolean?
    fun route(url: String, properties: Map<String, String>, port: Int, username: String, password: String): Routing
}

const val PLACEHOLDER_HOST = "boundary.invalid"

/**
 * A readable placeholder host for a target, such as `orders-demo-ro.boundary.invalid` for `orders_demo_ro`: it shows
 * which target a data source uses, and the reserved `.invalid` top-level domain makes sure it never resolves.
 */
fun placeholderHost(targetName: String?): String {
    val label = targetName.orEmpty().lowercase()
        .map { if (it in 'a'..'z' || it in '0'..'9') it else '-' }
        .joinToString("")
        .replace(Regex("-+"), "-")
        .trim('-')
        .take(63)
        .trimEnd('-')
    return if (label.isEmpty()) PLACEHOLDER_HOST else "$label.$PLACEHOLDER_HOST"
}

internal fun refuse(setting: String): Routing.Refused =
    Routing.Refused(BoundaryFailure.UnsupportedSqlServerSetting(setting))

internal fun isCredentialKey(name: String): Boolean {
    val key = name.filterNot(Char::isWhitespace)
    return credentialNames.any { it.equals(key, ignoreCase = true) }
}

private val credentialNames = setOf("user", "userid", "username", "uid", "password", "pwd", "accesstoken")

class DriverProfiles(val all: List<DriverProfile>) {
    constructor() : this(PRODUCTION.all)

    fun forConnection(driverClass: String?, url: String): DriverProfile? =
        all.firstOrNull { it.matches(driverClass, url) }

    fun forDefaultPort(port: Int?): List<DriverProfile> =
        all.filter { it.defaultPort == port }

    fun supports(driverClass: String?): Boolean = all.any { it.supports(driverClass) }

    companion object {
        val PRODUCTION = DriverProfiles(listOf(SqlServerProfile(), SqlServerJbProfile(), SqlServerJtdsProfile()))
    }
}
