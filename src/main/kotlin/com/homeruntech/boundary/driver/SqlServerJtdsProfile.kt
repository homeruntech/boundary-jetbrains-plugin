package com.homeruntech.boundary.driver

class SqlServerJtdsProfile : DriverProfile {
    override val id = "sqlserver.jtds"
    override val displayName = "SQL Server (jTDS)"
    override val defaultPort = 1433

    override fun supports(driverClass: String?) = driverClass == "net.sourceforge.jtds.jdbc.Driver"

    override fun matches(driverClass: String?, url: String) =
        supports(driverClass) && url.startsWith(PREFIX, ignoreCase = true)

    override fun hasUrlCredentials(url: String): Boolean? {
        if ('@' in url.drop(PREFIX.length).substringBefore('/').substringBefore(';')) return true
        return parseJtds(url)?.settings?.any { isCredentialKey(it.name) }
    }

    override fun initialUrl(port: Int, database: String?, host: String): String? {
        val url = "${PREFIX}$host:$port"
        if (database.isNullOrBlank()) return url
        if (database.any { it in "[]" || it.isISOControl() }) return null
        val escaped = database.any { it in ";:/\\?=#" } || database != database.trim()
        return "$url/" + if (escaped) "[$database]" else database
    }

    override fun route(url: String, properties: Map<String, String>, port: Int, username: String, password: String): Routing {
        val parsed = parseJtds(url) ?: return refuse("URL")
        if (port !in 1..65535 || (parsed.port != null && parsed.port.toIntOrNull() !in 1..65535)) return refuse("port")
        val seen = mutableMapOf("servername" to "", "servertype" to "sqlserver")
        parsed.port?.let { seen["portnumber"] = it }
        parsed.database?.let { seen["databasename"] = it.removeSurrounding("[", "]") }
        val retained = linkedMapOf<String, JtdsSetting>()
        for (setting in parsed.settings) {
            setting.check(seen)?.let { return it }
            if (setting.key !in replaced) retained.putIfAbsent(setting.key, setting)
        }
        val routed = buildString {
            append("${PREFIX}127.0.0.1:$port")
            parsed.database?.let { append("/$it") }
            for (setting in retained.values) {
                append(";${setting.name}=")
                append(if (setting.authenticate) "require" else setting.encoded)
            }
        }
        val set = mutableMapOf("user" to username, "password" to password)
        val remove = mutableSetOf<String>()
        for ((name, value) in properties) {
            if (!propertyName.matches(name)) return refuse("URL")
            val setting = JtdsSetting(name, value, value)
            setting.check(seen)?.let { return it }
            if (setting.key in replaced || setting.authenticate) remove += name
            if (setting.authenticate) set["ssl"] = "require"
        }
        // jTDS 1.3.1 only negotiates SSL on TDS 8.0 (the SQL Server default).
        if (!seen.getOrDefault("ssl", "off").equals("off", true) && seen.getOrDefault("tds", "8.0") != "8.0") {
            return refuse("TDS")
        }
        return Routing.Routed(routed, set, remove)
    }
}

private const val PREFIX = "jdbc:jtds:sqlserver://"
private val replaced = setOf("user", "password", "instance", "servername", "portnumber")
private val unique = replaced + setOf("servertype", "namedpipe")
private val sslModes = setOf("off", "request", "require", "authenticate")
private val propertyName = Regex("[A-Za-z][A-Za-z0-9_.-]*")
private class JtdsUrl(val port: String?, val database: String?, val settings: List<JtdsSetting>)
private class JtdsSetting(val name: String, val encoded: String, val value: String = encoded.removeSurrounding("[", "]")) {
    val key = when (val key = name.lowercase()) {
        "server" -> "servername"
        "port" -> "portnumber"
        "instancename" -> "instance"
        "userid", "username", "uid" -> "user"
        "pwd" -> "password"
        "database" -> "databasename"
        else -> key
    }
    val authenticate = key == "ssl" && value.equals("authenticate", true)

    fun check(seen: MutableMap<String, String>): Routing.Refused? {
        val previous = seen.putIfAbsent(key, value)
        if (previous != null && (key in unique || previous != value)) return refuse(key)
        if (key == "domain" || (key == "namedpipe" && !value.equals("false", true))) return refuse(key)
        // jTDS can fall back to optional encryption for unrecognised modes.
        if (key == "ssl" && value.lowercase() !in sslModes) return refuse(key)
        return null
    }
}

// Driver.nextToken treats ':', '/' and ';' as delimiters outside square brackets.
private val authority = Regex("""(?:[A-Za-z0-9_.-]+|\[[0-9A-Fa-f:]+])(?::([0-9]+))?(?:/(\[[^\[\]]+]|[^;:/\\\[\]?=#]+))?""")
private val pair = Regex("""(${propertyName.pattern})=(\[[^\[\]]*]|[^;:/\[\]]*)(?=;|\z)""")

private fun parseJtds(url: String): JtdsUrl? {
    if (!url.startsWith(PREFIX, true) || url.any(Char::isISOControl)) return null
    val address = authority.matchAt(url, PREFIX.length) ?: return null
    var offset = address.range.last + 1
    val settings = mutableListOf<JtdsSetting>()
    while (offset < url.length) {
        if (url[offset++] != ';') return null
        val match = pair.matchAt(url, offset) ?: return null
        settings += JtdsSetting(match.groupValues[1], match.groupValues[2])
        offset = match.range.last + 1
    }
    return JtdsUrl(address.groups[1]?.value, address.groups[2]?.value, settings)
}
