package com.homeruntech.boundary.driver

class SqlServerProfile(
    private val driverClasses: Set<String> = setOf("com.microsoft.sqlserver.jdbc.SQLServerDriver"),
) : DriverProfile {
    override val id = "sqlserver.ms"
    override val displayName = "SQL Server (Microsoft JDBC)"
    override val defaultPort = 1433

    override fun supports(driverClass: String?) = driverClass in driverClasses

    override fun matches(driverClass: String?, url: String): Boolean =
        supports(driverClass) && url.startsWith("jdbc:sqlserver:")

    override fun hasUrlCredentials(url: String): Boolean? {
        if ('@' in url.substringBefore(';')) return true
        return parseUrl(url)?.settings?.any { isCredentialKey(it.name) }
    }

    override fun initialUrl(port: Int, database: String?, host: String): String? {
        val url = "${URL_PREFIX}$host:$port"
        if (database.isNullOrBlank()) return url
        if ('}' in database || database.any(Char::isISOControl)) return null
        val escaped = database.any { it in ";={" } || database != database.trim()
        return "$url;databaseName=" + if (escaped) "{$database}" else database
    }

    override fun route(url: String, properties: Map<String, String>, port: Int, username: String, password: String): Routing {
        val parsed = parseUrl(url) ?: return refuse("URL")
        if (port !in 1..65535) return refuse("portNumber")

        // An authority component is already a routing key, even if also specified as a property.
        val seen = parsed.authorityKeys.associateWith { "" }.toMutableMap()
        val retained = linkedMapOf<String, UrlSetting>()
        for (setting in parsed.settings) {
            val key = canonicalKey(setting.name)
            checkSetting(key, setting.value, seen)?.let { return it }
            if (key !in replacedKeys) retained.putIfAbsent(key, setting)
        }

        val remove = mutableSetOf<String>()
        for ((name, value) in properties) {
            val key = canonicalKey(name)
            checkSetting(key, value, seen)?.let { return it }
            if (key in replacedKeys) remove.add(name)
        }

        val routedUrl = buildString {
            append("${URL_PREFIX}127.0.0.1:$port")
            for (setting in retained.values) {
                append(';').append(setting.name).append('=').append(setting.encodedValue)
            }
            append(";trustServerCertificate=true")
        }
        return Routing.Routed(
            routedUrl,
            mapOf(
                "user" to username, "password" to password, "trustServerCertificate" to "true",
                // Only intercepted attempts count against the proxy's connection budget.
                "connectRetryCount" to "0",
            ),
            remove,
        )
    }
}

private const val URL_PREFIX = "jdbc:sqlserver://"
private val authorityPattern = Regex("""([^\\:={}\[\]/\s]+)\s*(?:\\\s*([^\\:={}\[\]/\s]+)\s*)?(?::\s*([0-9]+))?""")

// Braces protect semicolons. A doubled closing brace inside an escaped value is a literal closing brace.
private val urlSettingPattern = Regex("""([^;={}]+)=([\x00-\x20]*\{((?:[^}]|}})*+)}[\x00-\x20]*|[^;{]*)(?=;|\z)""")

private val routingKeys = setOf("servername", "portnumber", "instancename")
private val credentialKeys = setOf("user", "password")
private val authenticationKeys = setOf("integratedsecurity", "authentication", "authenticationscheme", "accesstoken")
private val replacedKeys = routingKeys + credentialKeys + setOf("trustservercertificate", "connectretrycount")
private val uniqueKeys = routingKeys + credentialKeys + authenticationKeys + "applicationintent"
private val unsupportedKeys = setOf(
    "failoverpartner", "authentication", "authenticationscheme", "accesstoken", "accesstokencallbackclass",
    "socketfactoryclass",
)
private val disabledOnlyKeys = setOf("multisubnetfailover", "integratedsecurity")

private val aliases = mapOf(
    "server" to "servername",
    "port" to "portnumber",
    "username" to "user",
    "database" to "databasename",
    "domainname" to "domain",
    "uid" to "user",
    "trusted_connection" to "integratedsecurity",
    "app" to "applicationname",
    "application intent" to "applicationintent",
    "connecttimeout" to "logintimeout",
    "columnencryption" to "columnencryptionsetting",
    "quotedid" to "quotedidentifier",
)

private fun canonicalKey(name: String): String {
    val trimmed = name.trim { it <= ' ' }
    // Match the driver's equalsIgnoreCase semantics, including Unicode variants of ASCII letters.
    val key = buildString(trimmed.length) {
        for (character in trimmed) append(character.uppercaseChar().lowercaseChar())
    }
    return aliases[key] ?: key
}

private fun checkSetting(key: String, value: String, seen: MutableMap<String, String>): Routing.Refused? {
    val previous = seen.putIfAbsent(key, value)
    if (previous != null && (key in uniqueKeys || previous != value)) return refuse(key)
    if (key == "applicationintent" && !value.trim().equals("ReadWrite", ignoreCase = true)) return refuse(key)
    if (key in unsupportedKeys || (key in disabledOnlyKeys && !value.equals("false", ignoreCase = true))) {
        return refuse(key)
    }
    return null
}

private class ParsedUrl(val authorityKeys: Set<String>, val settings: List<UrlSetting>)
private class UrlSetting(val name: String, val encodedValue: String, val value: String)

private fun parseUrl(url: String): ParsedUrl? {
    if (!url.startsWith(URL_PREFIX)) return null
    var offset = url.indexOf(';', URL_PREFIX.length).let { if (it < 0) url.length else it }
    val authority = url.substring(URL_PREFIX.length, offset).trim { it <= ' ' }
    val authorityKeys = mutableSetOf<String>()
    if (authority.isNotEmpty()) {
        val match = authorityPattern.matchEntire(authority) ?: return null
        val (_, instance, port) = match.destructured
        authorityKeys.add("servername")
        if (instance.isNotEmpty()) authorityKeys.add("instancename")
        if (port.isNotEmpty()) {
            val number = port.toIntOrNull() ?: return null
            if (number !in 1..65535) return null
            authorityKeys.add("portnumber")
        }
    }

    val settings = mutableListOf<UrlSetting>()
    while (offset < url.length) {
        if (url[offset] == ';' || url[offset] <= ' ') {
            offset++
            continue
        }
        val match = urlSettingPattern.matchAt(url, offset) ?: return null
        val name = match.groupValues[1].trim { it <= ' ' }
        val encodedValue = match.groupValues[2].trim { it <= ' ' }
        val value = match.groups[3]?.value?.replace("}}", "}") ?: encodedValue
        settings.add(UrlSetting(name, encodedValue, value))
        offset = match.range.last + 1
    }
    return ParsedUrl(authorityKeys, settings)
}
