package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.BoundaryException
import com.homeruntech.boundary.client.LaunchSpec
import com.homeruntech.boundary.client.ProcessLauncher

class GuardedProcessLauncher(
    guard: EnvironmentGuard,
    private val delegate: ProcessLauncher,
) : ProcessLauncher {
    // Apply the same decision to every launch. Once authorization has passed,
    // cleanup must not call the guard again during application disposal.
    private val refusal by lazy { guard.check() }

    override fun start(spec: LaunchSpec): Process {
        refusal?.let { throw BoundaryException(it) }
        return delegate.start(spec)
    }
}
