package com.homeruntech.boundary.client

import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class Controller(val address: String, val source: ControllerSource)

enum class ControllerSource { DATA_SOURCE, SETTINGS, ENVIRONMENT, DESKTOP }

class ControllerAddressResolver(
    private val environment: LocatorEnvironment,
    private val readFile: (Path) -> String?,
) {
    fun resolve(dataSourceValue: String?, settingsValue: String?): Controller? =
        controller(dataSourceValue, ControllerSource.DATA_SOURCE)
            ?: controller(settingsValue, ControllerSource.SETTINGS)
            ?: controller(environment.env("BOUNDARY_ADDR"), ControllerSource.ENVIRONMENT)
            ?: controller(desktopClusterUrl(), ControllerSource.DESKTOP)

    private fun desktopClusterUrl(): String? {
        val path = desktopConfigPath() ?: return null
        val content = try {
            readFile(path)
        } catch (_: IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        } ?: return null
        val config = try {
            Json.parseToJsonElement(content) as? JsonObject
        } catch (_: SerializationException) {
            return null
        }
        val clusterUrl = config?.get("clusterUrl") as? JsonPrimitive
        return clusterUrl?.takeIf { it.isString }?.content
    }

    private fun desktopConfigPath(): Path? {
        // Join the components using the selected OS before handing the complete path to the reader.
        val path = if (environment.os == Os.WINDOWS) {
            val appData = environment.env("APPDATA")?.takeIf { it.isNotBlank() } ?: return null
            appData.replace('/', '\\').trimEnd('\\') + """\Boundary\config.json"""
        } else {
            val home = environment.home
            val homeDirectory = home.toString().replace(home.fileSystem.separator, "/").trimEnd('/')
            val directory = if (environment.os == Os.MAC) {
                "$homeDirectory/Library/Application Support"
            } else {
                environment.env("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() } ?: "$homeDirectory/.config"
            }
            "${directory.trimEnd('/')}/Boundary/config.json"
        }
        return try {
            Path.of(path)
        } catch (_: InvalidPathException) {
            null
        }
    }

    private fun controller(value: String?, source: ControllerSource): Controller? {
        if (value == null || !(value.startsWith("https://") || value.startsWith("http://"))) return null

        val address = value.trimEnd('/')
        return try {
            val uri = URI(address)
            // The address appears in logs and messages, so it may carry nothing but scheme, host, port and path.
            val plain = uri.host != null && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null
            if (plain) Controller(address, source) else null
        } catch (_: URISyntaxException) {
            null
        }
    }
}
