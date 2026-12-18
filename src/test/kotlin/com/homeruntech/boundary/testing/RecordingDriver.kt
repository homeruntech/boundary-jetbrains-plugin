package com.homeruntech.boundary.testing

import java.lang.reflect.Proxy
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.Driver
import java.sql.DriverPropertyInfo
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.util.Properties
import java.util.logging.Logger

class RecordingDriver : Driver {
    override fun acceptsURL(url: String) = url.startsWith("jdbc:sqlserver:")
    override fun getMajorVersion() = 13
    override fun getMinorVersion() = 2
    override fun jdbcCompliant() = false
    override fun getParentLogger(): Logger = Logger.getGlobal()
    override fun getPropertyInfo(url: String, info: Properties) = emptyArray<DriverPropertyInfo>()

    override fun connect(url: String, info: Properties): Connection? {
        if (!acceptsURL(url)) return null
        val port = url.substringAfter("jdbc:sqlserver://127.0.0.1:").substringBefore(';').toInt()
        val file = Path.of(info.getProperty("recordingFile"))
        val failures = info.getProperty("loginFailures").toInt()
        val attempt = Files.readAllLines(file).size
        val session = minOf(attempt, failures) + 1
        val user = info.getProperty("user") == "synthetic-user-$session"
        val password = info.getProperty("password") == "SENTINEL-PASSWORD-$session"
        val socket = Socket("127.0.0.1", port)
        try {
            Files.writeString(file, "$port $user $password\n", APPEND)
            info.getProperty("loginDelayMs")?.let { Thread.sleep(it.toLong()) }
            if (attempt < failures) throw SQLException("Login failed for user 'synthetic-user'.", "28000", 18456)
            return connection(socket, info, file)
        } catch (failure: Exception) {
            socket.close()
            throw failure
        }
    }

    private fun connection(socket: Socket, info: Properties, file: Path): Connection {
        lateinit var connection: Connection
        val metadata = jdbc<DatabaseMetaData> { method, _ ->
            when (method) {
                "getConnection" -> connection
                "getDatabaseProductName" -> "Microsoft SQL Server"
                "getDriverName" -> "Recording JDBC"
                "getDriverVersion", "getDatabaseProductVersion" -> "16.0.1000"
                "getDatabaseMajorVersion" -> 16
                "getIdentifierQuoteString" -> "\""
                "getURL" -> "jdbc:sqlserver://127.0.0.1"
                "getUserName" -> "synthetic-user"
                else -> null
            }
        }
        connection = jdbc { method, args ->
            when (method) {
                "close", "abort" -> socket.close()
                "isClosed" -> socket.isClosed
                "isValid", "getAutoCommit" -> !socket.isClosed
                "getMetaData" -> metadata
                "getCatalog" -> "master"
                "getSchema" -> "dbo"
                "createStatement" -> statement(connection, null, socket, info, file)
                "prepareStatement" -> statement(connection, args[0] as String, socket, info, file)
                else -> null
            }
        }
        return connection
    }

    private fun statement(
        connection: Connection,
        prepared: String?,
        socket: Socket,
        info: Properties,
        file: Path,
    ) = jdbc<PreparedStatement> { method, args ->
        when (method) {
            "getConnection" -> connection
            "getUpdateCount" -> -1
            "execute", "executeQuery", "executeUpdate" -> {
                val sql = prepared ?: args[0] as String
                if ("fail_init" in sql) throw SQLException("Synthetic initialization failure", "42000")
                if ("slow_init" in sql) Thread.sleep(12_000)
                if (sql == "SELECT name FROM sys.databases WHERE HAS_DBACCESS(name) = 1 ORDER BY name") {
                    if (info.getProperty("failDatabaseList").toBoolean()) {
                        throw SQLException("Unsafe driver detail: SENTINEL-PASSWORD-1", "42000")
                    }
                    if (info.getProperty("holdDatabaseList").toBoolean()) {
                        socket.soTimeout = 30_000
                        Files.writeString(file, "query\n", APPEND)
                        socket.getInputStream().read()
                    }
                    databaseNames()
                } else null
            }
            else -> null
        }
    }

    private inline fun <reified T> jdbc(crossinline answer: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { instance, method, args ->
            when (method.name) {
                "toString" -> "Recording JDBC"
                "hashCode" -> System.identityHashCode(instance)
                "equals" -> instance === args?.first()
                else -> answer(method.name, args ?: emptyArray()) ?: when (method.returnType) {
                    Boolean::class.java -> false
                    Int::class.java -> 0
                    Long::class.java -> 0L
                    String::class.java -> ""
                    ResultSet::class.java -> emptyResults()
                    else -> null
                }
            }
        } as T

    private fun emptyResults(): ResultSet = jdbc { _, _ -> null }

    private fun databaseNames(): ResultSet {
        val names = listOf("synthetic_alpha", "synthetic_beta")
        var row = -1
        return jdbc { method, _ ->
            when (method) {
                "next" -> ++row < names.size
                "getString" -> names[row]
                else -> null
            }
        }
    }
}
