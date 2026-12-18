package com.homeruntech.boundary.ui

import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.Target
import com.homeruntech.boundary.driver.DriverProfiles
import com.homeruntech.boundary.driver.isCredentialKey
import com.homeruntech.boundary.ide.BoundaryIntrospection
import com.intellij.database.access.DatabaseCredentials
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.database.psi.DbDataSource
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages

class UseBoundaryForDataSourceAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabledAndVisible = event.project != null && event.sqlServerDataSource() != null
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val dataSource = event.sqlServerDataSource() ?: return
        dataSource.conversionFailure()?.let {
            showFailure(project, it)
            return
        }
        val picker = TargetPicker(project, "Use Boundary for Data Source", "Use selected target")
        if (!picker.showAndGet()) return
        val (target, controller) = checkNotNull(picker.selection)
        object : Task.Backgroundable(project, "Switching data source to Boundary", false) {
            private var failure: BoundaryFailure? = null

            override fun run(indicator: ProgressIndicator) {
                failure = useBoundaryFor(dataSource, target, controller)
            }

            override fun onSuccess() {
                val refusal = failure
                if (refusal == null) {
                    project.service<BoundaryIntrospection>().saveConvertedSource(dataSource)
                } else {
                    showFailure(project, refusal)
                }
            }

            override fun onThrowable(error: Throwable) {
                Messages.showErrorDialog(
                    project,
                    "The data source could not be switched. Check that the IDE password store is available and try again.",
                    "Use Boundary for Data Source",
                )
            }
        }.queue()
    }

    private fun AnActionEvent.sqlServerDataSource(): LocalDataSource? {
        val selected = getData(PlatformCoreDataKeys.PSI_ELEMENT_ARRAY)?.singleOrNull() as? DbDataSource ?: return null
        val source = selected.delegateDataSource as? LocalDataSource ?: return null
        val profiles = service<DriverProfiles>()
        return source.takeIf { profiles.forConnection(it.driverClass, it.url.orEmpty()) != null }
    }
}

fun useBoundaryFor(dataSource: LocalDataSource, target: Target, controller: String): BoundaryFailure? {
    dataSource.conversionFailure()?.let { return it }
    // The old password storage mode selects the credential entry to delete.
    DatabaseCredentials.getInstance().storePassword(dataSource, null)
    dataSource.passwordStorage = LocalDataSource.Storage.NO
    dataSource.username = ""
    dataSource.driverProperties.keys.removeIf(::isCredentialKey)
    if (dataSource.getAdditionalProperty(TARGET_KEY) != target.id ||
        dataSource.getAdditionalProperty(CONTROLLER_KEY)?.trimEnd('/') != controller.trimEnd('/')
    ) {
        dataSource.setAdditionalProperty("boundary.hostId", null)
    }
    dataSource.setBoundaryTarget(target, controller)
    return null
}

private fun LocalDataSource.conversionFailure(): BoundaryFailure? {
    val value = url.orEmpty()
    val profile = service<DriverProfiles>().forConnection(driverClass, value)
        ?: return BoundaryFailure.UnsupportedDriver("selected")
    return when (profile.hasUrlCredentials(value)) {
        true -> BoundaryFailure.CredentialsInUrl
        false -> null
        null -> BoundaryFailure.UnsupportedSqlServerSetting("URL")
    }
}

private fun showFailure(project: Project, failure: BoundaryFailure) {
    Messages.showErrorDialog(project, failure.message(), "Use Boundary for Data Source")
}
