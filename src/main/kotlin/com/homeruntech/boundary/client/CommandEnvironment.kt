package com.homeruntech.boundary.client

class CommandEnvironment(private val inherited: Map<String, String>) {
    fun forCommand(controller: String): Map<String, String> = buildMap {
        for ((name, value) in inherited) {
            when {
                name.equals("BOUNDARY_KEYRING_TYPE", ignoreCase = true) -> put("BOUNDARY_KEYRING_TYPE", value)
                !name.startsWith("BOUNDARY_", ignoreCase = true) -> put(name, value)
            }
        }
        put("BOUNDARY_ADDR", controller)
    }

    fun forProxy(controller: String, authorizationToken: String): Map<String, String> =
        forCommand(controller) + ("BOUNDARY_CONNECT_AUTHZ_TOKEN" to authorizationToken)
}
