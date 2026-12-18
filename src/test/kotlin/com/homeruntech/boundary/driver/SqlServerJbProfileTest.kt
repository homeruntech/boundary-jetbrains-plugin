package com.homeruntech.boundary.driver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SqlServerJbProfileTest {
    @Test
    fun routesNamedInstancesWithoutPuttingOldOrBrokeredCredentialsInTheUrl() {
        for (server in listOf("Server", "Data Source", "ADDR", "Address", "Network Address")) {
            for (user in listOf("User Id", "UID", "user")) {
                val result = route(
                    """ $server = host\instance,1433; $user = 'SYNTHETIC_USER';Pwd="SYNTHETIC_PASSWORD;""tail";""" +
                        """Initial Catalog='test;it''s';Encrypt=True;Trust Server Certificate=False;ConnectRetryCount=4;""",
                ) as Routing.Routed
                assertEquals(
                    "Server=127.0.0.1,50123;Initial Catalog='test;it''s';Encrypt=True;TrustServerCertificate=True;ConnectRetryCount=0",
                    result.url,
                )
                assertFalse(result.url.contains("SYNTHETIC"))
                assertEquals(mapOf("user" to USER, "password" to PASSWORD), result.set)
            }
        }
    }

    @Test
    fun quotesBrokeredValuesForTheVerbatimPropertyMergeAndReplacesOverridesOnRetry() {
        val profile = SqlServerJbProfile()
        val properties = mapOf(
            "UID" to USER, "Password" to PASSWORD, "TrustServerCertificate" to "False",
            "Connect Retry Count" to "1", "Application Name" to "Synthetic",
        )
        val result = profile.route(
            "Server=host;Database=\"test;\"\"db\";Trusted_Connection=no;Encrypt=False", properties,
            50123, " $USER ", "$PASSWORD\";Server=other",
        ) as Routing.Routed
        assertEquals(setOf("UID", "Password", "TrustServerCertificate", "Connect Retry Count"), result.remove)
        assertEquals("\" $USER \"", result.set["user"])
        assertEquals("\"$PASSWORD\"\";Server=other\"", result.set["password"])
        val retry = profile.route(result.url, properties - result.remove + result.set, 50124, USER, PASSWORD) as Routing.Routed
        assertEquals(
            """Server=127.0.0.1,50124;Database="test;""db";Trusted_Connection=no;Encrypt=False;TrustServerCertificate=True;ConnectRetryCount=0""",
            retry.url,
        )
        assertEquals(setOf("user", "password"), retry.remove)
        assertEquals(mapOf("user" to USER, "password" to PASSWORD), retry.set)
    }

    @Test
    fun keepsQuotedCatalogsIntactAcrossAdoWhitespaceAndRejectsIncompleteQuotes() {
        val result = route("Server=host;Database=\u00a0\"test;catalog\";Encrypt=True") as Routing.Routed
        assertEquals(
            "Server=127.0.0.1,50123;Database=\"test;catalog\";Encrypt=True;TrustServerCertificate=True;ConnectRetryCount=0",
            result.url,
        )
        assertTrue(route("Server=host;Database=\u00a0\"test") is Routing.Refused)
    }

    @Test
    fun refusesReadOnlyRoutingBeforeSqlClientMergesProperties() {
        for (key in listOf("applicationIntent", "Application Intent", "APPLICATIONINTENT")) {
            assertTrue(route("Server=host;$key=' ReadOnly '") is Routing.Refused)
            assertTrue(route("Server=host", mapOf(key to "\"rEADoNLY\"")) is Routing.Refused)
        }
        assertTrue(route("Server=host;Application Intent=ReadWrite") is Routing.Routed)
    }

    @Test
    fun refusesUnsafeOrAmbiguousSettingsBeforeSqlClientMergesProperties() {
        for ((key, value) in listOf(
            "Data Source" to "host", "Trusted_Connection" to "SSPI", "Integrated Security" to "Yes",
            "Authentication" to "Sql Password", "Failover Partner" to "other", "MultiSubnetFailover" to "True",
            "Multi Subnet Failover" to "yes", "AttachDbFilename" to "test", "Initial File Name" to "test",
            "Extended Properties" to "test", "Persist Security Info" to "true", "User Instance" to "true",
        )) {
            assertTrue(key, route("Server=host;$key=$value") is Routing.Refused)
            assertTrue(key, route("Server=host", mapOf(key to value)) is Routing.Refused)
        }
        for (invalid in listOf(
            "", "Database=test", "Server=", "Server=host,99999", "Server=host\\", "Server=host;broken",
            "Server=host;Database='test", "Server=host;Database=\"test\"tail", "Server=host;Database=test'",
            "Server=host;UID=test;User Id=test", "Server=host;Encrypt=false;Encrypt=true",
            "Server=host;Database=test;Initial Catalog=other", "Server=host;Password==test",
        )) assertTrue(invalid, route(invalid) is Routing.Refused)
        assertTrue(route("Server=host;Password=test", mapOf("PWD" to "test")) is Routing.Refused)
        assertTrue(route("Server=host;Trusted_Connection=no", mapOf("Integrated Security" to "no")) is Routing.Refused)
        assertTrue(route("Server=host", mapOf("Application Name" to "test;Server=other")) is Routing.Refused)
        assertTrue(route("Server=host", mapOf("App=test;Server" to "other")) is Routing.Refused)
    }

    private fun route(url: String, properties: Map<String, String> = emptyMap()): Routing {
        val profile = DriverProfiles.PRODUCTION.forConnection("com.jetbrains.jdbc.sqlserver.SqlServerDriver", "Server=host")
        assertNotNull("No JetBrains SQL Server profile", profile)
        return checkNotNull(profile).route(url, properties, 50123, USER, PASSWORD)
    }

    private companion object {
        const val USER = "SYNTHETIC_BROKERED_USER"
        const val PASSWORD = "SYNTHETIC_BROKERED_PASSWORD"
    }
}
