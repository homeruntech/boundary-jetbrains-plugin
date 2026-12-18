package com.homeruntech.boundary.ui

import com.homeruntech.boundary.client.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TargetTreeTest {
    @Test
    fun groupsByOrganizationThenProject() {
        val tree = buildTargetTree(
            listOf(
                target(), target(id = "ttcp_second", scopeId = "p_second"),
                target(id = "ttcp_other", scopeId = "p_other", parent = "o_other"),
            ),
            mapOf("o_example" to "Example", "p_demo" to "Demo", "p_second" to "Other project", "o_other" to "Other"),
        )

        assertEquals(setOf("Example", "Other"), tree.map { it.name }.toSet())
        val example = tree.single { it.name == "Example" }
        assertTrue(example.targets.isEmpty())
        assertEquals(
            mapOf("Demo" to "ttcp_demo", "Other project" to "ttcp_second"),
            example.children.associate { it.name to it.targets.single().id },
        )
        assertEquals("ttcp_other", tree.single { it.name == "Other" }.children.single().targets.single().id)
    }

    @Test
    fun missingScopeNamesUseIds() {
        val organization = buildTargetTree(listOf(target(scopeName = null)), mapOf("p_demo" to "")).single()

        assertEquals("o_example", organization.name)
        assertEquals("p_demo", organization.children.single().name)
    }

    @Test
    fun onlyTcpTargetsOffered() {
        assertTrue(buildTargetTree(listOf(target(type = "ssh")), emptyMap()).isEmpty())
    }

    @Test
    fun targetsWithoutAuthorizeSessionNotOffered() {
        assertTrue(buildTargetTree(listOf(target(canAuthorize = false)), emptyMap()).isEmpty())
    }

    @Test
    fun targetsWithoutActionsOffered() {
        val organization = buildTargetTree(listOf(target(canAuthorize = null)), emptyMap()).single()

        assertEquals("ttcp_demo", organization.children.single().targets.single().id)
    }
}

internal fun target(
    id: String = "ttcp_demo",
    name: String? = "orders_demo_ro",
    type: String = "tcp",
    scopeId: String = "p_demo",
    scopeName: String? = null,
    parent: String? = "o_example",
    defaultPort: Int? = 1433,
    canAuthorize: Boolean? = true,
) = Target(id, name, "Synthetic database", type, null, scopeId, scopeName, parent, defaultPort, null, null, canAuthorize)
