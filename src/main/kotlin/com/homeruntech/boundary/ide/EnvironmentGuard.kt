package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.BoundaryFailure
import com.intellij.platform.ide.productMode.IdeProductMode

fun interface EnvironmentGuard {
    fun check(): BoundaryFailure?
}

class IdeEnvironmentGuard internal constructor(
    private val isRemoteHost: () -> Boolean,
    private val isThinClient: () -> Boolean,
) : EnvironmentGuard {
    constructor() : this({ IdeProductMode.isBackend }, { IdeProductMode.isFrontend })

    private val refusal by lazy {
        if (isRemoteHost() || isThinClient()) BoundaryFailure.UnsupportedEnvironment else null
    }

    override fun check(): BoundaryFailure? = refusal
}
