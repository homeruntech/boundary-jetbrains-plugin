package com.homeruntech.boundary.ui

import com.homeruntech.boundary.client.Target
import com.homeruntech.boundary.ide.BoundaryClients
import com.homeruntech.boundary.ide.BoundarySettings
import com.intellij.openapi.components.Service
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@Service(Service.Level.APP)
internal class BoundaryTargetCompletion(private val scope: CoroutineScope) {
    private var entry: Entry? = null

    @Synchronized
    fun choices(): Map<String, Choice> {
        val clients = BoundaryClients.getInstance()
        val settings = BoundarySettings.getInstance().getState()
        val current = entry
        if (current != null && current.clients === clients && current.settings == settings) {
            val result = current.result ?: return emptyMap()
            if (!result.expires.hasPassedNow()) return result.choices
        }

        val loading = Entry(clients, settings)
        entry = loading
        scope.launch(Dispatchers.Default) {
            val result = try {
                val catalog = clients.listTargetCatalog()
                val choices = buildTargetTree(catalog.targets, catalog.scopes).asSequence()
                    .flatMap { sequenceOf(it) + it.children.asSequence() }
                    .flatMap { it.targets.asSequence() }
                    .associate { it.id to Choice(it, catalog.controller) }
                Result(choices, TimeSource.Monotonic.markNow() + 20.seconds)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Completion is optional: missing CLI, sign-out and listing failures all yield no items.
                Result(emptyMap(), TimeSource.Monotonic.markNow() + 3.seconds)
            }
            synchronized(this@BoundaryTargetCompletion) {
                if (entry === loading) loading.result = result
            }
        }
        return emptyMap()
    }

    internal data class Choice(val target: Target, val controller: String) {
        val label: String get() = "${target.scopeName ?: target.scopeId} / ${target.displayName()}"
    }

    private class Entry(val clients: BoundaryClients, val settings: BoundarySettings.State) {
        var result: Result? = null
    }

    private data class Result(val choices: Map<String, Choice>, val expires: TimeMark)
}
