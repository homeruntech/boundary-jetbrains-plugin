package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.BoundaryException
import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.boundaryId
import com.homeruntech.boundary.driver.DriverProfile
import com.homeruntech.boundary.driver.DriverProfiles
import com.homeruntech.boundary.driver.Routing
import com.homeruntech.boundary.driver.SqlServerJtdsProfile
import com.homeruntech.boundary.session.Lease
import com.homeruntech.boundary.session.SessionRequest
import com.homeruntech.boundary.ui.BoundaryAuthWidget
import com.homeruntech.boundary.ui.BoundaryTargetCompletion
import com.intellij.database.access.DatabaseCredentials
import com.intellij.database.dataSource.DatabaseAuthParameterBuilderHelper
import com.intellij.database.dataSource.DatabaseAuthParameterBuilderHelper.CompletionProvider
import com.intellij.database.dataSource.DatabaseAuthProvider
import com.intellij.database.dataSource.DatabaseAuthProvider.ApplicabilityLevel
import com.intellij.database.dataSource.DatabaseAuthProviderParam
import com.intellij.database.dataSource.DatabaseConnectionConfig
import com.intellij.database.dataSource.DatabaseConnectionCore
import com.intellij.database.dataSource.DatabaseConnectionInterceptor.ProtoConnection
import com.intellij.database.dataSource.DatabaseConnectionPoint
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.database.dataSource.LocalDataSourceManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.sql.SQLException
import java.util.function.Consumer

class BoundaryAuthProvider : DatabaseAuthProvider {
    private val log = Logger.getInstance(BoundaryAuthProvider::class.java)
    private val connections get() = service<BoundaryConnections>()
    private val profiles get() = service<DriverProfiles>()

    override fun getId() = "boundary"
    override fun getDisplayName() = "Boundary"

    override fun getApplicability(point: DatabaseConnectionPoint, level: ApplicabilityLevel): ApplicabilityLevel.Result {
        val applicable = point.authProviderId == getId() || profiles.supports(point.driverClass)
        return if (applicable) ApplicabilityLevel.Result.APPLICABLE else ApplicabilityLevel.Result.NOT_APPLICABLE
    }

    override fun getAuthParams(config: DatabaseConnectionConfig) = DatabaseAuthProviderParam.buildParams {
        textParam(
            TARGET,
            "Target",
            completion = object : CompletionProvider {
                override fun getItems(point: DatabaseConnectionPoint, error: Consumer<String>): List<String> =
                    targetChoices().keys.toList()
            },
            serializer = DatabaseAuthParameterBuilderHelper.additionalPropertySerializer(TARGET),
        )
        textParam(HOST, "Host ID", serializer = DatabaseAuthParameterBuilderHelper.additionalPropertySerializer(HOST))
        textParam(PORT, "Local port", serializer = DatabaseAuthParameterBuilderHelper.additionalPropertySerializer(PORT))
    }

    // The replacement parameter API does not support lookup display text, insertion handlers, or help rows.
    @Suppress("OVERRIDE_DEPRECATION")
    override fun createWidget(
        project: Project?,
        credentials: DatabaseCredentials,
        config: DatabaseConnectionConfig,
    ): DatabaseAuthProvider.AuthWidget {
        val (target, host, port) = getAuthParams(config).filterIsInstance<DatabaseAuthProviderParam.TextParam>()
        val editorProject = project ?: ProjectManager.getInstance().defaultProject
        return BoundaryAuthWidget(editorProject, credentials, target, host, port, ::targetChoices).apply {
            reset(config, true)
        }
    }

    private fun targetChoices() = service<BoundaryTargetCompletion>().choices()

    override suspend fun interceptConnection(proto: ProtoConnection, silent: Boolean): Boolean = withAttempt(proto) {
        val point = proto.connectionPoint
        if (point.dataSource.sshConfiguration?.isEnabled == true) refuse(BoundaryFailure.SshTunnelEnabled)
        val profile = profile(proto)
        // LogInterceptor configures the process once, before RemoteDriver is created. Its flag
        // survives reuse even if the data source's logging option has since been cleared.
        if (profile is SqlServerJtdsProfile) {
            val logging = point.value("JdbcLog.Enabled") == "true" ||
                withContext(Dispatchers.IO) { proto.driver?.shouldInitLogConnectionProperties() } != false
            if (logging) refuse(BoundaryFailure.JtdsLoggingUnsafe)
        }
        val target = point.value(TARGET) ?: refuse(BoundaryFailure.MissingTarget)
        val host = point.value(HOST)
        // Local ID validation also maps to TargetNotFound; only a controller response permits discovery.
        if (!boundaryId.matches(target) || (host != null && !boundaryId.matches(host))) {
            refuse(BoundaryFailure.TargetNotFound)
        }
        val port = point.value(PORT)?.let {
            it.toIntOrNull()?.takeIf { n -> n in 1..65535 } ?: refuse(BoundaryFailure.UnsupportedSqlServerSetting("port"))
        }
        val clients = BoundaryClients.getInstance()
        val storedController = point.value(CONTROLLER)
        val (controller, client) = withContext(Dispatchers.IO) {
            clients.controllerFor(storedController).address to clients.resolveClient()
        }
        val request = SessionRequest(point.dataSource.uniqueId, controller, client, target, host, port)
        val owner = connections
        val lease = try {
            owner.registry.lease(request, proto)
        } catch (e: BoundaryException) {
            if (e.failure != BoundaryFailure.TargetNotFound) throw e
            val replacement = resolveTarget(request, point)
            owner.registry.lease(request.copy(targetId = replacement), proto).also {
                saveReplacement(proto.project, point.dataSource, target, replacement)
            }
        }
        route(proto, profile, lease)
        // Only catches cancellation during interception. The registry bounds the later JDBC wait.
        val pending = WeakReference(proto)
        currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) pending.get()?.let(owner::abandon)
        }
    }

    private fun saveReplacement(project: Project, source: LocalDataSource, old: String, replacement: String) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || project.isDefault || source.authProviderId != getId()) return@invokeLater
            val manager = LocalDataSourceManager.getInstance(project)
            if (manager.dataSources.none { it === source } || source.value(TARGET) != old) return@invokeLater
            source.setAdditionalProperty(TARGET, replacement)
            manager.saveDataSource(source)
        }
    }

    private suspend fun resolveTarget(request: SessionRequest, point: DatabaseConnectionPoint): String {
        val name = point.value(NAME) ?: refuse(BoundaryFailure.TargetNotFound)
        val cli = BoundaryClients.getInstance().cliAt(request.client, request.controller)
        val scope = point.value(SCOPE) ?: run {
            val scopeName = point.value(SCOPE_NAME) ?: refuse(BoundaryFailure.TargetNotFound)
            cli.listScopes().value.entries.singleOrNull { it.value == scopeName }?.key
                ?: refuse(BoundaryFailure.TargetNotFound)
        }
        return cli.listTargets().value.singleOrNull {
            it.scopeId == scope && it.name == name && it.canAuthorizeSession == true
        }?.id ?: refuse(BoundaryFailure.TargetNotFound)
    }

    private fun profile(proto: ProtoConnection): DriverProfile {
        val driver = proto.connectionPoint.driverClass
        return profiles.forConnection(driver, proto.url) ?: refuse(BoundaryFailure.UnsupportedDriver("selected"))
    }

    private fun route(proto: ProtoConnection, profile: DriverProfile, lease: Lease) {
        val properties = proto.connectionProperties
        val inputs = properties.mapValues { it.value.orEmpty() }
        when (val route = profile.route(proto.url, inputs, lease.port, lease.username, lease.password)) {
            is Routing.Refused -> refuse(route.failure)
            is Routing.Routed -> {
                proto.url = route.url
                route.remove.forEach(properties::remove)
                properties.putAll(route.set)
            }
        }
    }

    override suspend fun handleConnectionFailure(proto: ProtoConnection, e: Throwable, silent: Boolean, attempt: Int) =
        withAttempt(proto) {
            val errors = generateSequence(e) { it.cause }.take(16).filterIsInstance<SQLException>().toList()
            val login = errors.any { it.sqlState == "28000" || it.errorCode == 18456 }
            val registry = connections.registry
            val lease = registry.pendingFor(proto)
            if (attempt == 0 && lease != null && (login || !lease.isProxyAlive())) {
                val category = if (login) "login" else "proxy-ended"
                log.info("Boundary retry category=$category session=${lease.sessionId}")
                proto.connectionProperties.remove("password")
                route(proto, profile(proto), registry.replace(lease))
            } else if (login && attempt > 0) {
                refuse(BoundaryFailure.RetryExhausted)
            } else {
                refuse(BoundaryFailure.ConnectionFailed(errors.firstNotNullOfOrNull { it.sqlState }))
            }
        }

    override suspend fun handleNullConnection(proto: ProtoConnection, silent: Boolean, attempt: Int, project: Project) =
        withAttempt(proto) { refuse(BoundaryFailure.ConnectionFailed(null)) }

    override suspend fun handleConnected(connection: DatabaseConnectionCore, proto: ProtoConnection) {
        proto.connectionProperties.remove("password")
        if (!connections.connected(proto, connection)) return
        val project = proto.project
        val source = proto.connectionPoint.dataSource
        if (!project.isDefault && !project.isDisposed && !source.isTemporary && source.introspectionScope.isEmpty) {
            project.service<BoundaryIntrospection>().initializeAfterConnection(source, getId())
        }
    }

    private suspend fun withAttempt(proto: ProtoConnection, action: suspend () -> Unit): Boolean {
        try {
            action()
            currentCoroutineContext().ensureActive()
            return true
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e
            proto.connectionProperties.remove("password")
            val registry = connections.registry
            registry.pendingFor(proto)?.let { withContext(NonCancellable) { registry.release(it) } }
            if (e is CancellationException || e is ProcessCanceledException) throw e
            if (e is BoundaryException) {
                if (e.failure == BoundaryFailure.SignedOut) service<SignInPrompt>().offer(proto.project)
                throw BoundarySqlException(e.failure)
            }
            // Driver messages, nested causes and suppressed exceptions can all carry credentials.
            log.warn("Unexpected Boundary connection failure: ${e.javaClass.name}\n${e.stackTrace.joinToString("\n") { "\tat $it" }}")
            throw BoundarySqlException(BoundaryFailure.ConnectionFailed(null))
        }
    }
}

private fun refuse(failure: BoundaryFailure): Nothing = throw BoundaryException(failure)
private fun DatabaseConnectionPoint.value(key: String) = getAdditionalProperty(key)?.takeIf(String::isNotBlank)

private const val CONTROLLER = "boundary.controller"
private const val TARGET = "boundary.targetId"
private const val SCOPE = "boundary.scopeId"
private const val SCOPE_NAME = "boundary.scopeName"
private const val NAME = "boundary.targetName"
private const val HOST = "boundary.hostId"
private const val PORT = "boundary.localPort"
