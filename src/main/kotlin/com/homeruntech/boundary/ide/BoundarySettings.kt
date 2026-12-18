package com.homeruntech.boundary.ide

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service

@State(name = "BoundarySettings", storages = [Storage("boundary.xml", roamingType = RoamingType.DISABLED)])
class BoundarySettings : PersistentStateComponent<BoundarySettings.State> {
    data class State(
        var clientPath: String? = null,
        var controllerAddress: String? = null,
        var authMethodId: String? = null,
    )

    @Volatile
    private var current = State()

    override fun getState(): State = current.copy()

    override fun loadState(state: State) {
        current = state.copy()
    }

    fun update(state: State) = loadState(state)

    companion object {
        fun getInstance(): BoundarySettings = service()
    }
}
