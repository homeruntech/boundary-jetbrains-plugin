package com.homeruntech.boundary.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandEnvironmentTest {
    @Test
    fun removesHostileVariables() {
        val inherited = HOSTILE_VARIABLES.associateWith { SENTINEL } + ("PATH" to "synthetic-path")
        val environment = CommandEnvironment(inherited)

        assertEquals(mapOf("PATH" to "synthetic-path", "BOUNDARY_ADDR" to CONTROLLER), environment.forCommand(CONTROLLER))
        assertEquals(SENTINEL, inherited["BOUNDARY_TOKEN"])
    }

    @Test
    fun removesCaseVariants() {
        val environment = CommandEnvironment(mapOf("boundary_token" to SENTINEL, "Boundary_Connect_Exec" to SENTINEL))

        assertEquals(setOf("BOUNDARY_ADDR"), environment.forCommand(CONTROLLER).keys)
    }

    @Test
    fun keepsKeyringType() {
        val environment = CommandEnvironment(mapOf("boundary_keyring_type" to "pass"))

        assertEquals(mapOf("BOUNDARY_KEYRING_TYPE" to "pass", "BOUNDARY_ADDR" to CONTROLLER), environment.forCommand(CONTROLLER))
    }

    @Test
    fun tokenOnlyForProxy() {
        val environment = CommandEnvironment(mapOf("BOUNDARY_CONNECT_AUTHZ_TOKEN" to SENTINEL))

        assertEquals("at_SENTINELTOKEN", environment.forProxy(CONTROLLER, "at_SENTINELTOKEN")["BOUNDARY_CONNECT_AUTHZ_TOKEN"])
        assertFalse(environment.forCommand(CONTROLLER).containsKey("BOUNDARY_CONNECT_AUTHZ_TOKEN"))
    }

    @Test
    fun toStringShowsNoValues() {
        val spec = LaunchSpec(listOf("boundary", "sentinel-argument"), mapOf("EXAMPLE_ENV" to SENTINEL))

        assertTrue(spec.toString().contains("boundary"))
        assertTrue(spec.toString().contains("EXAMPLE_ENV"))
        assertFalse(spec.toString().contains("sentinel-argument"))
        assertFalse(spec.toString().contains(SENTINEL))
    }

    companion object {
        internal val HOSTILE_VARIABLES = listOf(
            "BOUNDARY_ADDR", "BOUNDARY_TOKEN", "BOUNDARY_TOKEN_NAME", "BOUNDARY_CONNECT_AUTHZ_TOKEN",
            "BOUNDARY_CONNECT_EXEC", "BOUNDARY_CONNECT_LISTEN_ADDR", "BOUNDARY_CONNECT_LISTEN_PORT",
            "BOUNDARY_CONNECT_TARGET_SCOPE_ID", "BOUNDARY_CONNECT_TARGET_SCOPE_NAME", "BOUNDARY_AUTH_METHOD_ID",
            "BOUNDARY_TLS_INSECURE", "BOUNDARY_CACERT", "BOUNDARY_SCOPE_ID", "BOUNDARY_FUTURE_OPTION",
        )
        private const val CONTROLLER = "https://controller.example"
        private const val SENTINEL = "SENTINEL-HOSTILE-ENV"
    }
}
