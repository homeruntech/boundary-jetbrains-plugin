package com.homeruntech.boundary.driver

class SqlServerJbProfile : DriverProfile {
    override val id = "sqlserver.jb"
    override val displayName = "SQL Server (JetBrains .NET)"
    override val defaultPort = 1433

    override fun supports(driverClass: String?) = driverClass == "com.jetbrains.jdbc.sqlserver.SqlServerDriver"

    override fun matches(driverClass: String?, url: String) =
        supports(driverClass) && '=' in url && !url.trimStart().startsWith("jdbc:", ignoreCase = true)

    override fun hasUrlCredentials(url: String) = parseAdo(url)?.any { isCredentialKey(it.name) }

    override fun initialUrl(port: Int, database: String?, host: String): String? {
        val url = "Server=$host,$port"
        if (database.isNullOrBlank()) return url
        if (database.any(Char::isISOControl)) return null
        return "$url;Database=${adoValue(database)}"
    }

    override fun route(url: String, properties: Map<String, String>, port: Int, username: String, password: String): Routing {
        if (port !in 1..65535) return refuse("port")
        val settings = parseAdo(url) ?: return refuse("URL")
        val seen = mutableMapOf<String, String>()
        val retained = linkedMapOf<String, AdoSetting>()
        for (setting in settings) {
            setting.check(seen)?.let { return it }
            if (setting.key !in replaced) retained.putIfAbsent(setting.key, setting)
        }
        // ConnectionStringUtils.Merge appends properties verbatim as key=value; after the URL.
        // A property must not introduce a second setting or swallow the next one.
        val remove = mutableSetOf<String>()
        for ((name, value) in properties) {
            if (!adoName.matches(name.trim())) return refuse("URL")
            val setting = parseAdo("$name=$value")?.singleOrNull() ?: return refuse("URL")
            setting.check(seen)?.let { return it }
            if (setting.key in replaced) remove += name
        }
        if ("server" !in seen) return refuse("server")
        val routed = buildString {
            append("Server=127.0.0.1,$port")
            for (setting in retained.values) append(";${setting.name}=${setting.encoded}")
            append(";TrustServerCertificate=True;ConnectRetryCount=0")
        }
        if ('\u0000' in username || '\u0000' in password) return refuse("password")
        return Routing.Routed(routed, mapOf("user" to adoValue(username), "password" to adoValue(password)), remove)
    }
}

private fun adoValue(value: String): String =
    if (value != value.trim() || value.any { it in ";\"'=" || it.isISOControl() }) {
        "\"" + value.replace("\"", "\"\"") + "\""
    } else value

private val replaced = setOf("server", "user", "password", "trustservercertificate", "connectretrycount")
private val unique = setOf("server", "user", "password", "integratedsecurity", "multisubnetfailover", "applicationintent")
private val disabledOnly = setOf("integratedsecurity", "multisubnetfailover", "persistsecurityinfo", "userinstance")
private val forbidden = setOf("authentication", "failoverpartner", "attachdbfilename", "accesstoken")
private val serverPattern = Regex("""(?:tcp:)?[^\\,;:=\s]+(?:\\[^\\,;:=\s]+)?(?:,([0-9]+))?""", RegexOption.IGNORE_CASE)

private fun adoKey(name: String) = when (val key = name.lowercase().replace(" ", "")) {
    "datasource", "addr", "address", "networkaddress" -> "server"
    "userid", "uid", "username" -> "user"
    "pwd" -> "password"
    "initialcatalog" -> "database"
    "trusted_connection" -> "integratedsecurity"
    "initialfilename", "extendedproperties" -> "attachdbfilename"
    "app" -> "applicationname"
    "connectiontimeout", "timeout" -> "connecttimeout"
    "language" -> "currentlanguage"
    "connectionlifetime" -> "loadbalancetimeout"
    "wsid" -> "workstationid"
    else -> key
}

private class AdoSetting(val name: String, val encoded: String) {
    val key = adoKey(name)

    fun check(seen: MutableMap<String, String>): Routing.Refused? {
        val quote = encoded.firstOrNull()
        val value = if (quote == '"' || quote == '\'') {
            encoded.drop(1).dropLast(1).replace("$quote$quote", "$quote")
        } else encoded
        val previous = seen.putIfAbsent(key, value)
        if (previous != null && (key in unique || previous != value)) return refuse(key)
        if (key == "applicationintent" && !value.trim().equals("ReadWrite", ignoreCase = true)) return refuse(key)
        if (key in forbidden || (key in disabledOnly && value.lowercase() !in setOf("false", "no"))) return refuse(key)
        if (key == "server") {
            val server = serverPattern.matchEntire(value) ?: return refuse("server")
            val port = server.groups[1]?.value
            if (port != null && port.toIntOrNull() !in 1..65535) return refuse("port")
        }
        return null
    }
}

// A quoted value can contain semicolons. A pair of its opening quotes encodes one literal quote.
private val adoName = Regex("[A-Za-z][A-Za-z0-9_ ]*")
private val adoPair = Regex("""(?U)(${adoName.pattern})=\s*+("(?:""|[^"])*+"|'(?:''|[^'])*+'|(?!["'=])[^;]*+)\s*+(?=;|\z)""")

private fun parseAdo(url: String): List<AdoSetting>? {
    if ('\u0000' in url) return null
    val settings = mutableListOf<AdoSetting>()
    var offset = 0
    while (offset < url.length) {
        if (url[offset] == ';' || url[offset].isWhitespace()) {
            offset++
            continue
        }
        val pair = adoPair.matchAt(url, offset) ?: return null
        val encoded = pair.groupValues[2].trim()
        if ((encoded.endsWith('"') || encoded.endsWith('\'')) && encoded.first() != encoded.last()) return null
        settings += AdoSetting(pair.groupValues[1].trim(), encoded)
        offset = pair.range.last + 1
    }
    return settings
}
