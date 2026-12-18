package com.homeruntech.boundary.ui

import com.homeruntech.boundary.client.Target

data class ScopeNode(
    val id: String,
    val name: String,
    val children: List<ScopeNode>,
    val targets: List<Target>,
)

fun buildTargetTree(targets: List<Target>, scopes: Map<String, String>): List<ScopeNode> {
    val byScope = targets.filter { it.type == "tcp" && it.canAuthorizeSession != false }.groupBy(Target::scopeId)
    val names = byScope.mapValues { (_, targets) ->
        targets.firstNotNullOfOrNull { it.scopeName?.takeIf(String::isNotBlank) }
    }
    fun nameOf(id: String) = scopes[id]?.takeIf(String::isNotBlank) ?: names[id]

    val parents = byScope.mapValues { (id, targets) ->
        targets.firstNotNullOfOrNull { it.parentScopeId?.takeIf { parent ->
            parent.isNotBlank() && parent != "global" && parent != id
        } }
    }
    val children = parents.filterValues { it != null }.keys.groupBy { parents.getValue(it) }
    fun scopeNode(id: String, childNodes: List<ScopeNode>): ScopeNode {
        val name = nameOf(id)
        val scopeTargets = byScope[id].orEmpty().map { it.copy(scopeName = name) }
            .sortedBy { it.displayName() }
        return ScopeNode(id, name ?: id, childNodes.sortedBy(ScopeNode::name), scopeTargets)
    }

    val organizations = parents.values.filterNotNull().toSet() + parents.filterValues { it == null }.keys
    return organizations.map { id -> scopeNode(id, children[id].orEmpty().map { scopeNode(it, emptyList()) }) }
        .sortedBy(ScopeNode::name)
}

internal fun Target.displayName() = name?.takeIf(String::isNotBlank) ?: id
