package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.AuthMethod
import com.homeruntech.boundary.client.BoundaryException
import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.SignInMarker
import com.homeruntech.boundary.client.isOidcAuthMethodId
import com.intellij.openapi.project.Project
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.TaskCancellation
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.ide.progress.withModalProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

object SignIn {
    suspend fun run(project: Project?): BoundaryFailure? {
        val title = "Signing in to Boundary"
        val authenticate: suspend () -> BoundaryFailure? = {
            run(BoundaryClients.getInstance(), BoundarySettings.getInstance().getState().authMethodId)
        }
        return if (project == null) {
            // The Settings dialog needs progress and a Cancel button even without a project window.
            withModalProgress(ModalTaskOwner.guess(), title, TaskCancellation.cancellable()) { authenticate() }
        } else {
            withBackgroundProgress(project, title) { authenticate() }
        }
    }

    internal suspend fun run(clients: BoundaryClients, authMethodId: String?): BoundaryFailure? = withContext(Dispatchers.IO) {
        val method = authMethodId?.takeUnless(String::isBlank)
        if (method != null && !isOidcAuthMethodId(method)) {
            return@withContext BoundaryFailure.UnsupportedAuthMethod
        }

        try {
            val controller = clients.defaultController() ?: return@withContext BoundaryFailure.NoController
            val client = runInterruptible { clients.resolveClient() }
            ensureActive()
            val cli = clients.cliAt(client, controller.address)
            val selectedId = method ?: automaticMethod(cli.listAuthMethods())
            ensureActive()
            val process = cli.startSignIn(selectedId)
            val end = try {
                process.await()
            } catch (cancelled: CancellationException) {
                process.cancel()
                throw cancelled
            }
            when {
                SignInMarker.NO_CREDENTIAL_STORE in end.markers -> BoundaryFailure.NoCredentialStore
                SignInMarker.NOT_OIDC in end.markers -> BoundaryFailure.UnsupportedAuthMethod
                // The listing can still succeed with a previous sign-in if authentication failed.
                end.exitCode == 0 && cli.listScopes().signedIn -> null
                else -> BoundaryFailure.SignInFailed
            }
        } catch (failure: BoundaryException) {
            if (failure.failure == BoundaryFailure.SignedOut) BoundaryFailure.SignInFailed else failure.failure
        }
    }

    private fun automaticMethod(methods: List<AuthMethod>): String {
        val oidcMethods = methods.filter { it.type == "oidc" }
        if (oidcMethods.isEmpty()) throw BoundaryException(BoundaryFailure.UnsupportedAuthMethod)

        val primaries = oidcMethods.filter(AuthMethod::isPrimary)
        val organizations = primaries.filter { it.scopeId.startsWith("o_") }
        val candidates = organizations.ifEmpty { primaries.filter { it.scopeId == "global" } }
        return candidates.singleOrNull()?.id ?: throw BoundaryException(BoundaryFailure.AuthMethodAmbiguous)
    }
}
