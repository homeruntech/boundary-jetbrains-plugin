package com.homeruntech.boundary.driver

import com.homeruntech.boundary.client.BoundaryFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SqlServerProfileTest {
    private val profile = SqlServerProfile()

    @Test
    fun routesExplicitHostAndPort() {
        val result = routed("jdbc:sqlserver://192.0.2.10:1433;databaseName=ExampleDb;encrypt=false")

        assertEquals(
            "jdbc:sqlserver://127.0.0.1:50123;databaseName=ExampleDb;encrypt=false;trustServerCertificate=true",
            result.url,
        )
    }

    @Test
    fun routesHostWithoutPort() {
        val result = routed("jdbc:sqlserver://sql.example.invalid;database=ExampleDb")

        assertEquals("jdbc:sqlserver://127.0.0.1:50123;database=ExampleDb;trustServerCertificate=true", result.url)
    }

    @Test
    fun disablesDriverReconnectEvenWhenEnabledInBothChannels() {
        val result = routed("jdbc:sqlserver://host;CONNECTRETRYCOUNT=3", mapOf("ConnectRetryCount" to "3"))
        assertEquals(PROXY_URL, result.url)
        assertEquals(setOf("ConnectRetryCount"), result.remove)
        assertEquals("0", result.set["connectRetryCount"])
    }

    @Test
    fun replacesExistingTrustServerCertificateInBothChannels() {
        val result = routed(
            "jdbc:sqlserver://host;TrUsTsErVeRcErTiFiCaTe=false",
            mapOf("TRUSTSERVERCERTIFICATE" to "false"),
        )

        assertEquals(PROXY_URL, result.url)
        assertEquals(setOf("TRUSTSERVERCERTIFICATE"), result.remove)
        assertEquals("true", result.set["trustServerCertificate"])
    }

    @Test
    fun removesNamedInstanceFromAuthority() {
        val result = routed("jdbc:sqlserver://host\\INSTANCE:1433;databaseName=ExampleDb")

        assertEquals("jdbc:sqlserver://127.0.0.1:50123;databaseName=ExampleDb;trustServerCertificate=true", result.url)
    }

    @Test
    fun removesHostAndPortFromUrlProperties() {
        val result = routed("jdbc:sqlserver://;serverName=x;portNumber=1;databaseName=ExampleDb")

        assertEquals("jdbc:sqlserver://127.0.0.1:50123;databaseName=ExampleDb;trustServerCertificate=true", result.url)
    }

    @Test
    fun removesCredentialAliasesFromUrlAndKeepsBrokeredCredentialsInProperties() {
        for (userKey in listOf("UsEr", "uSeRnAmE", "UiD")) {
            val result = routed("jdbc:sqlserver://host;$userKey=$OLD_USER;PaSsWoRd={$OLD_PASSWORD;tail}")

            assertEquals(PROXY_URL, result.url)
            for (sentinel in listOf(OLD_USER, OLD_PASSWORD, BROKERED_USER, BROKERED_PASSWORD)) {
                assertFalse(result.url.contains(sentinel))
            }
            assertEquals(BROKERED_USER, result.set["user"])
            assertEquals(BROKERED_PASSWORD, result.set["password"])
        }
    }

    @Test
    fun replacesDriverRoutingAndCredentialsWhileKeepingOtherProperties() {
        for ((server, port) in listOf("serverName" to "portNumber", "server" to "port")) {
            val properties = mapOf(
                server to "host", port to "1433", "instanceName" to "INSTANCE",
                "USER" to OLD_USER, "Password" to OLD_PASSWORD, "databaseName" to "ExampleDb", "encrypt" to "false",
            )
            val result = routed("jdbc:sqlserver://", properties)

            assertEquals(PROXY_URL, result.url)
            assertEquals(setOf(server, port, "instanceName", "USER", "Password"), result.remove)
            assertEquals(
                mapOf("user" to BROKERED_USER, "password" to BROKERED_PASSWORD, "trustServerCertificate" to "true",
                    "connectRetryCount" to "0"),
                result.set,
            )
        }
    }

    @Test
    fun comparesRoutingKeysWithoutCaseAcrossChannels() {
        val result = routed("jdbc:sqlserver://;SERVERNAME=x", mapOf("PortNumber" to "1"))

        assertEquals(PROXY_URL, result.url)
        assertEquals(setOf("PortNumber"), result.remove)
    }

    @Test
    fun refusesReadOnlyRoutingInEitherChannel() {
        for (key in listOf("applicationIntent", "Application Intent", "APPLICATIONINTENT")) {
            assertEquals("applicationIntent", refusal("jdbc:sqlserver://host;$key={ ReadOnly }").setting)
            assertEquals("applicationIntent", refusal("jdbc:sqlserver://host", mapOf(key to "rEADoNLY")).setting)
        }
        assertTrue(routed("jdbc:sqlserver://host;applicationIntent=ReadWrite").url.contains("applicationIntent=ReadWrite"))
    }

    @Test
    fun refusesUnsupportedFailoverAndAuthenticationSettingsInEitherChannel() {
        val settings = listOf(
            Triple("FAILOVERpartner", "backup", "failoverPartner"),
            Triple("MultiSubnetFailover", "TrUe", "multiSubnetFailover"),
            Triple("IntegratedSECURITY", "TRUE", "integratedSecurity"),
            Triple("TRUSTED_CONNECTION", "true", "integratedSecurity"),
            Triple("AUTHENTICATION", "SqlPassword", "authentication"),
            Triple("authenticationSCHEME", "JavaKerberos", "authenticationScheme"),
            Triple("AccessTOKEN", "synthetic-token-sentinel", "accessToken"),
        )
        for ((key, value, canonical) in settings) {
            assertEquals(canonical, refusal("jdbc:sqlserver://host;$key=$value").setting)
            assertEquals(canonical, refusal("jdbc:sqlserver://host", mapOf(key to value)).setting)
        }
    }

    @Test
    fun retainsExplicitlyDisabledFailoverAndIntegratedSecurity() {
        val result = routed("jdbc:sqlserver://host;multiSubnetFailover=false;integratedSecurity=False")

        assertEquals(
            "jdbc:sqlserver://127.0.0.1:50123;multiSubnetFailover=false;integratedSecurity=False;trustServerCertificate=true",
            result.url,
        )
    }

    @Test
    fun refusesDuplicateRoutingCredentialAndAuthenticationKeysEvenWithTheSameValue() {
        val duplicates = listOf(
            Triple("serverName", "SERVER", "x"),
            Triple("portNumber", "PORT", "1"),
            Triple("instanceName", "INSTANCENAME", "INSTANCE"),
            Triple("user", "userName", OLD_USER),
            Triple("user", "UID", OLD_USER),
            Triple("password", "PASSWORD", OLD_PASSWORD),
            Triple("integratedSecurity", "INTEGRATEDSECURITY", "false"),
            Triple("integratedSecurity", "trusted_connection", "false"),
        )
        for ((first, second, value) in duplicates) {
            refusal("jdbc:sqlserver://;$first=$value;$second=$value")
            refusal("jdbc:sqlserver://;$first=$value", mapOf(second to value))
            refusal("jdbc:sqlserver://", mapOf(first to value, second to value))
        }
    }

    @Test
    fun refusesRoutingKeysThatDuplicateAuthorityComponents() {
        assertEquals("serverName", refusal("jdbc:sqlserver://host;serverName=host").setting)
        assertEquals("portNumber", refusal("jdbc:sqlserver://host:1433", mapOf("port" to "1433")).setting)
        assertEquals("instanceName", refusal("jdbc:sqlserver://host\\INSTANCE;instanceName=INSTANCE").setting)
    }

    @Test
    fun refusesConflictingOtherSettingsIncludingAliasesAndTrustOverrides() {
        assertEquals("databaseName", refusal("jdbc:sqlserver://host;databaseName=ExampleDb;DATABASE=Other").setting)
        assertEquals(
            "encrypt",
            refusal("jdbc:sqlserver://host;encrypt=false", mapOf("ENCRYPT" to "true")).setting,
        )
        assertEquals(
            "trustServerCertificate",
            refusal("jdbc:sqlserver://host;trustServerCertificate=false", mapOf("TrustServerCertificate" to "true")).setting,
        )
        refusal("jdbc:sqlserver://host", mapOf("applicationName" to "one", "APP" to "two"))
    }

    @Test
    fun acceptsEqualOtherSettingsAndDecodesBraceEscapingForComparison() {
        val result = routed(
            "jdbc:sqlserver://host;databaseName={ExampleDb;{demo}}};DATABASE={ExampleDb;{demo}}};encrypt=false;",
            mapOf("Database" to "ExampleDb;{demo}"),
        )

        assertEquals(
            "jdbc:sqlserver://127.0.0.1:50123;databaseName={ExampleDb;{demo}}};encrypt=false;trustServerCertificate=true",
            result.url,
        )
        assertTrue(result.remove.isEmpty())
    }

    @Test
    fun refusesUnreadableUrls() {
        for (url in listOf(
            "jdbc:sqlserver:host;databaseName=ExampleDb",
            "jdbc:sqlserver://host;databaseName={ExampleDb;encrypt=false",
            "jdbc:sqlserver://host;databaseName={ExampleDb}suffix",
            "jdbc:sqlserver://host;databaseName",
            "jdbc:sqlserver://host:not-a-port",
            "jdbc:sqlserver://host\\:1433",
        )) {
            assertEquals("URL", refusal(url).setting)
        }
    }

    @Test
    fun refusesCustomSocketFactoryAndTokenCallbackInEitherChannel() {
        for (key in listOf("socketFactoryClass", "accessTokenCallbackClass")) {
            refusal("jdbc:sqlserver://host;$key=example.Unconfigured")
            refusal("jdbc:sqlserver://host", mapOf(key to "example.Unconfigured"))
        }
    }

    @Test
    fun productionOffersOnlyTheSqlServerDefaultPort() {
        val production = DriverProfiles.PRODUCTION
        val choices = production.forDefaultPort(1433)
        assertEquals(setOf("sqlserver.ms", "sqlserver.jb", "sqlserver.jtds"), choices.map { it.id }.toSet())
        val match = choices.single { it.id == "sqlserver.ms" }
        assertSame(match, production.forConnection(MICROSOFT_DRIVER, "jdbc:sqlserver://host"))
        assertTrue(production.forDefaultPort(5432).isEmpty())
        assertTrue(production.forDefaultPort(null).isEmpty())
    }

    @Test
    fun productionConnectionMatchingRequiresBothTheClassAndUrl() {
        val production = DriverProfiles.PRODUCTION

        assertNull(production.forConnection("example.OtherDriver", "jdbc:sqlserver://host"))
        assertNull(production.forConnection(null, "jdbc:sqlserver://host"))
        assertNull(production.forConnection(MICROSOFT_DRIVER, "jdbc:jtds:sqlserver://host"))
        assertNull(production.forConnection("com.jetbrains.jdbc.sqlserver.SqlServerDriver", "jdbc:sqlserver://host"))
        assertNull(production.forConnection("net.sourceforge.jtds.jdbc.Driver", "jdbc:jtds:sybase://host"))
        assertTrue(SqlServerProfile(setOf("example.TestDriver")).matches("example.TestDriver", "jdbc:sqlserver://host"))
    }

    private fun routed(url: String, properties: Map<String, String> = emptyMap()): Routing.Routed =
        profile.route(url, properties, 50123, BROKERED_USER, BROKERED_PASSWORD) as Routing.Routed

    private fun refusal(url: String, properties: Map<String, String> = emptyMap()): BoundaryFailure.UnsupportedSqlServerSetting {
        val result = profile.route(url, properties, 50123, BROKERED_USER, BROKERED_PASSWORD) as Routing.Refused
        return result.failure as BoundaryFailure.UnsupportedSqlServerSetting
    }

    private companion object {
        const val MICROSOFT_DRIVER = "com.microsoft.sqlserver.jdbc.SQLServerDriver"
        const val PROXY_URL = "jdbc:sqlserver://127.0.0.1:50123;trustServerCertificate=true"
        const val OLD_USER = "synthetic-old-user-sentinel"
        const val OLD_PASSWORD = "synthetic-old-password-sentinel"
        const val BROKERED_USER = "synthetic-brokered-user-sentinel"
        const val BROKERED_PASSWORD = "synthetic-brokered-password-sentinel"
    }
}
