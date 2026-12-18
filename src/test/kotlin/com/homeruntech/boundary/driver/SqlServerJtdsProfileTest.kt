package com.homeruntech.boundary.driver

import com.homeruntech.boundary.client.BoundaryFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SqlServerJtdsProfileTest {
    @Test
    fun refusesProtocolsWithoutSslNegotiationInEitherChannel() {
        for (ssl in listOf("require", "AUTHENTICATE", "request")) {
            for (version in listOf("4.2", "5.0", "7.0")) {
                for (result in listOf(
                    route("$URL;TDS=[$version];ssl=$ssl"),
                    route(URL, mapOf("sSl" to ssl, "tds" to version)),
                    route("$URL;ssl=$ssl", mapOf("TdS" to version)),
                    route("$URL;tds=$version", mapOf("SSL" to ssl)),
                )) {
                    val failure = (result as? Routing.Refused)?.failure
                    assertTrue(failure is BoundaryFailure.UnsupportedSqlServerSetting && failure.setting == "TDS")
                }
            }
            assertTrue(route("$URL;tds=8.0;ssl=$ssl") is Routing.Routed)
        }
        assertTrue(route("$URL;tds=7.0;ssl=off") is Routing.Routed)
        assertTrue(route("$URL;tds=7.0") is Routing.Routed)
    }

    @Test
    fun routesThroughTheProxyWithoutCredentialsInstanceOrTlsDowngrade() {
        for ((ssl, expected) in listOf(
            "authenticate" to "require", "require" to "require", "request" to "request", "off" to "off",
        )) {
            val result = route(
                "$URL:1433/test;UsEr=SYNTHETIC_OLD_USER;PASSWORD=[SYNTHETIC_OLD_PASSWORD;tail];" +
                    "instance=original;ssl=$ssl;appName=test",
            ) as Routing.Routed
            assertEquals("jdbc:jtds:sqlserver://127.0.0.1:50123/test;ssl=$expected;appName=test", result.url)
            assertFalse(result.url.contains("SYNTHETIC"))
            assertEquals(mapOf("user" to USER, "password" to PASSWORD), result.set)
        }
    }

    @Test
    fun replacesOverridesInPropertiesAndKeepsTheTlsRequirementOnRetry() {
        val props = mapOf(
            "UseR" to "SYNTHETIC_USER", "password" to "SYNTHETIC_PASSWORD", "Instance" to "original",
            "PORTNUMBER" to "1433", "sSl" to "AUTHENTICATE", "namedPipe" to "false", "appName" to "test",
        )
        val first = route("$URL/[test;db]", props) as Routing.Routed
        assertEquals("jdbc:jtds:sqlserver://127.0.0.1:50123/[test;db]", first.url)
        assertEquals(setOf("UseR", "password", "Instance", "PORTNUMBER", "sSl"), first.remove)
        assertEquals(mapOf("user" to USER, "password" to PASSWORD, "ssl" to "require"), first.set)
        val second = route(first.url, props - first.remove + first.set) as Routing.Routed
        assertEquals(first.url, second.url)
        assertEquals("require", (first.set - second.remove + second.set)["ssl"])
    }

    @Test
    fun refusesAmbiguousRoutingWindowsAuthenticationAndUnreadableUrls() {
        for ((name, value) in listOf(
            "Domain" to "test", "NAMEDPIPE" to "True", "serverName" to "host", "portNumber" to "1433",
            "ssl" to "typo", "ssl" to "require ", "serverType" to "2",
        )) {
            assertTrue(name, route("$URL:1433;$name=$value") is Routing.Refused)
            assertTrue(name, route("$URL:1433", mapOf(name to value)) is Routing.Refused)
        }
        for (url in listOf(
            "jdbc:jtds:sybase://host", "jdbc:jtds:sqlserver://", "$URL:0", "$URL:65536", "$URL:abc",
            "$URL\\instance", "$URL/db/other", "$URL;broken", "$URL;password=[open", "$URL;u[ser]=test",
            "$URL;appName=x:y;ssl=require", "$URL;instance=x;INSTANCE=x", "$URL;user=test;USER=test",
            "$URL;ssl=authenticate;SSL=off", "$URL/db;databaseName=other",
        )) assertTrue(url, route(url) is Routing.Refused)
        assertTrue(route("$URL;ssl=require", mapOf("Ssl" to "off")) is Routing.Refused)
        assertTrue(route("$URL;password=test", mapOf("PASSWORD" to "test")) is Routing.Refused)
        assertTrue(route(URL, mapOf("INSTANCE" to "test", "Instance" to "test")) is Routing.Refused)
    }

    private fun route(url: String, properties: Map<String, String> = emptyMap()): Routing {
        val profile = DriverProfiles.PRODUCTION.forConnection("net.sourceforge.jtds.jdbc.Driver", URL)
        assertNotNull("No jTDS SQL Server profile", profile)
        return checkNotNull(profile).route(url, properties, 50123, USER, PASSWORD)
    }

    private companion object {
        const val URL = "jdbc:jtds:sqlserver://host"
        const val USER = "SYNTHETIC_BROKERED_USER"
        const val PASSWORD = "SYNTHETIC_BROKERED_PASSWORD"
    }
}
