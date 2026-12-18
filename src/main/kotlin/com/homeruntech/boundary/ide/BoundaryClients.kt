package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.BoundaryCli
import com.homeruntech.boundary.client.BoundaryClientLocator
import com.homeruntech.boundary.client.BoundaryException
import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.CommandEnvironment
import com.homeruntech.boundary.client.Controller
import com.homeruntech.boundary.client.ControllerAddressResolver
import com.homeruntech.boundary.client.ControllerSource
import com.homeruntech.boundary.client.LocateResult
import com.homeruntech.boundary.client.LocatorEnvironment
import com.homeruntech.boundary.client.MINIMUM_CLIENT_VERSION
import com.homeruntech.boundary.client.ProcessLauncher
import com.homeruntech.boundary.client.SystemProcessLauncher
import com.homeruntech.boundary.client.Target
import com.intellij.openapi.components.service
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

class BoundaryClients internal constructor(
    private val settings: () -> BoundarySettings.State,
    private val guard: EnvironmentGuard,
    launcher: ProcessLauncher,
    inherited: Map<String, String>,
    locatorEnvironment: (ProcessLauncher) -> LocatorEnvironment,
    readFile: (Path) -> String?,
) {
    constructor() : this(
        { BoundarySettings.getInstance().getState() },
        IdeEnvironmentGuard(),
        SystemProcessLauncher(),
        System.getenv(),
        ::SystemLocatorEnvironment,
        Files::readString,
    )

    private val guardedLauncher = GuardedProcessLauncher(guard, launcher)
    private val environment = locatorEnvironment(guardedLauncher)
    private val locator = BoundaryClientLocator(environment)
    private val controllers = ControllerAddressResolver(environment, readFile)
    private val commandEnvironment = CommandEnvironment(inherited)

    fun locate(): LocateResult {
        // Report the environment restriction even if there is no executable to probe.
        guard.check()?.let { throw BoundaryException(it) }
        val path = try {
            settings().clientPath?.takeIf { it.isNotBlank() }?.let(Path::of)
        } catch (_: InvalidPathException) {
            null
        }
        return locator.locate(path)
    }

    fun defaultController(): Controller? = controllers.resolve(null, settings().controllerAddress)

    fun controllerFor(dataSourceValue: String?): Controller {
        val default = defaultController() ?: throw BoundaryException(BoundaryFailure.NoController)
        if (dataSourceValue == null) return default

        if (dataSourceValue.trimEnd('/') != default.address) {
            throw BoundaryException(BoundaryFailure.ControllerMismatch)
        }
        return default.copy(source = ControllerSource.DATA_SOURCE)
    }

    fun resolveClient(): Path = when (val result = locate()) {
        is LocateResult.Found -> result.client.path
        is LocateResult.TooOld -> throw BoundaryException(BoundaryFailure.ClientTooOld(result.version, MINIMUM_CLIENT_VERSION))
        LocateResult.Missing -> throw BoundaryException(BoundaryFailure.ClientMissing)
    }

    fun cliAt(client: Path, controller: String): BoundaryCli =
        BoundaryCli(listOf(client.toString()), controller, guardedLauncher, commandEnvironment)

    internal suspend fun listTargetCatalog(): TargetCatalog = withContext(Dispatchers.IO) {
        val client = runInterruptible { resolveClient() }
        val address = defaultController()?.address ?: throw BoundaryException(BoundaryFailure.NoController)
        val cli = cliAt(client, address)
        val targets = cli.listTargets()
        if (!targets.signedIn) throw BoundaryException(BoundaryFailure.SignedOut)
        val scopes = cli.listScopes()
        if (!scopes.signedIn) throw BoundaryException(BoundaryFailure.SignedOut)
        TargetCatalog(address, targets.value, scopes.value)
    }

    companion object {
        fun getInstance(): BoundaryClients = service()
    }
}

internal data class TargetCatalog(val controller: String, val targets: List<Target>, val scopes: Map<String, String>)
