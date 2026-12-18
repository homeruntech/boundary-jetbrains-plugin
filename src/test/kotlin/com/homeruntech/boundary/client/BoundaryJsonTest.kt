package com.homeruntech.boundary.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class BoundaryJsonTest {
    @Test
    fun parsesAuthorizeSession() {
        val result = BoundaryJson.parseAuthorization(authorizationJson()) as AuthorizationResult.Usable
        with(result.authorization) {
            assertEquals(SESSION_ID, sessionId)
            assertTrue(authorizationToken == TOKEN)
            assertEquals(Instant.parse(EXPIRATION), expiration)
            assertEquals(-1, connectionLimit)
            assertEquals("synthetic-user", username)
            assertTrue(password == PASSWORD)
        }
    }

    @Test
    fun parsesTargetsWithScopeAndActions() {
        val targets = BoundaryJson.parseTargets(
            """
            Example diagnostic before the response
              {"status_code":200,"items":[
                {"id":"ttcp_TEST000001","type":"tcp","scope_id":"p_TEST000001",
                 "name":"Example SQL","description":"Synthetic target","address":"database.example.invalid",
                 "scope":{"id":"p_TEST000001","name":"Example project","parent_scope_id":"o_TEST000001"},
                 "attributes":{"default_port":1433},"session_connection_limit":-1,"session_max_seconds":86400,
                 "authorized_actions":["read","authorize-session"]},
                {"id":"ttcp_TEST000002","type":"tcp","scope_id":"p_TEST000001","authorized_actions":["read"]},
                {"id":"ttcp_TEST000003","type":"tcp","scope_id":"p_TEST000001"},
                {"id":"ttcp_TEST000004","type":"tcp"}
              ]}
            """.trimIndent(),
        )

        assertEquals(
            listOf(
                Target(
                    "ttcp_TEST000001", "Example SQL", "Synthetic target", "tcp", "database.example.invalid",
                    "p_TEST000001", "Example project", "o_TEST000001", 1433, -1, 86400L, true,
                ),
                Target("ttcp_TEST000002", null, null, "tcp", null, "p_TEST000001", null, null, null, null, null, false),
                Target("ttcp_TEST000003", null, null, "tcp", null, "p_TEST000001", null, null, null, null, null, null),
            ),
            targets,
        )
    }

    @Test
    fun targetWithoutScopeName() {
        val target = BoundaryJson.parseTargets(
            """{"items":[{"id":"ttcp_TEST000001","type":"tcp","scope_id":"p_TEST000001","scope":{"id":"p_TEST000001","parent_scope_id":"o_TEST000001"}}]}""",
        ).single()

        assertEquals("p_TEST000001", target.scopeId)
        assertNull(target.scopeName)
        assertEquals("o_TEST000001", target.parentScopeId)
    }

    @Test
    fun parsesScopes() {
        assertEquals(
            mapOf("o_TEST000001" to "Example org", "p_TEST000001" to "Example project"),
            BoundaryJson.parseScopes(
                """
                {"status_code":200,"items":[
                  {"id":"o_TEST000001","name":"Example org","type":"org","scope_id":"global"},
                  {"id":"p_TEST000001","name":"Example project","type":"project","scope_id":"o_TEST000001"}
                ]}
                """.trimIndent(),
            ),
        )
        // Boundary's formatter can omit items when the API has no rows.
        assertEquals(emptyMap<String, String>(), BoundaryJson.parseScopes("""{"status_code":200}"""))
        assertEquals(emptyList<Target>(), BoundaryJson.parseTargets("""{"status_code":200,"items":null}"""))
    }

    @Test
    fun parsesProxyStartup() {
        val startup = BoundaryJson.parseProxyStartup(
            """{"address":"127.0.0.1","connection_limit":-1,"expiration":"$EXPIRATION","port":54321,"protocol":"tcp","session_id":"$SESSION_ID"}""",
        )

        assertEquals(ProxyStartup("127.0.0.1", 54321, SESSION_ID, Instant.parse(EXPIRATION), -1), startup)
        assertEquals(
            ProxyStartup("127.0.0.1", 54321, SESSION_ID, null, null),
            BoundaryJson.parseProxyStartup("""{"address":"127.0.0.1","port":54321,"session_id":"$SESSION_ID"}"""),
        )
    }

    @Test
    fun credentialsMissingKeepsSessionId() {
        val result = BoundaryJson.parseAuthorization(authorizationJson(credentials = "")) as AuthorizationResult.Unusable

        assertEquals(SESSION_ID, result.sessionId)
        assertEquals(ResponsePart.CREDENTIALS, result.part)
    }

    @Test
    fun malformedNearSecrets() {
        val malformed = """
            {"item":{"session_id" : "$SESSION_ID","authorization_token":"$TOKEN",
              "credentials":[{"credential":{"username":"synthetic-user","password":"$PASSWORD"
        """.trimIndent()
        val result = BoundaryJson.parseAuthorization(malformed) as AuthorizationResult.Unusable

        assertEquals(SESSION_ID, result.sessionId)
        assertEquals(ResponsePart.AUTHORIZATION, result.part)
        assertNoSecrets(result.toString())
        val invalidId = BoundaryJson.parseAuthorization(malformed.replace(SESSION_ID, "s_SENTINEL-PASSWORD")) as
            AuthorizationResult.Unusable
        assertNull(invalidId.sessionId)

        val parsers = mapOf(
            ResponsePart.TARGETS to BoundaryJson::parseTargets,
            ResponsePart.SCOPES to BoundaryJson::parseScopes,
            ResponsePart.PROXY_STARTUP to BoundaryJson::parseProxyStartup,
        )
        for ((part, parse) in parsers) {
            val exception = assertThrows(BoundaryException::class.java) { parse(malformed) }
            assertEquals(part, (exception.failure as BoundaryFailure.Unreadable).part)
            assertNull(exception.cause)
            assertEquals(0, exception.suppressed.size)
            assertNoSecrets(exception.toString())
        }
    }

    @Test
    fun malformedExpiration() {
        val result = BoundaryJson.parseAuthorization(authorizationJson(expiration = PASSWORD)) as AuthorizationResult.Unusable

        assertEquals(SESSION_ID, result.sessionId)
        assertEquals(ResponsePart.AUTHORIZATION, result.part)
        assertNoSecrets(result.toString())
        val exception = assertThrows(BoundaryException::class.java) {
            BoundaryJson.parseProxyStartup(
                """{"address":"127.0.0.1","port":54321,"session_id":"$SESSION_ID","expiration":"$TOKEN"}""",
            )
        }
        assertEquals(ResponsePart.PROXY_STARTUP, (exception.failure as BoundaryFailure.Unreadable).part)
        assertNull(exception.cause)
        assertNoSecrets(exception.toString())
    }

    @Test
    fun authorizationToStringHidesSecrets() {
        val authorization = Authorization(SESSION_ID, TOKEN, Instant.parse(EXPIRATION), 1, "synthetic-user", PASSWORD)

        assertEquals("Authorization(sessionId=$SESSION_ID)", authorization.toString())
        val unusableInput = Authorization(PASSWORD, TOKEN, Instant.parse(EXPIRATION), 1, "synthetic-user", PASSWORD)
        assertNoSecrets(unusableInput.toString())
        assertNoSecrets(CliOutput(2, TOKEN, PASSWORD).toString())
    }

    private fun authorizationJson(
        expiration: String = EXPIRATION,
        credentials: String = ""","credentials":[{"credential":{"username":"synthetic-user","password":"$PASSWORD"}}]""",
    ): String =
        """{"status_code":200,"item":{"session_id":"$SESSION_ID","authorization_token":"$TOKEN","expiration":"$expiration","connection_limit":-1$credentials}}"""

    private fun assertNoSecrets(text: String) {
        assertFalse(text.contains(TOKEN))
        assertFalse(text.contains(PASSWORD))
    }

    private companion object {
        const val SESSION_ID = "s_TEST000001"
        const val TOKEN = "at_SENTINELTOKEN"
        const val PASSWORD = "SENTINEL-PASSWORD-7f3a"
        const val EXPIRATION = "2040-01-02T03:04:05Z"
    }
}
