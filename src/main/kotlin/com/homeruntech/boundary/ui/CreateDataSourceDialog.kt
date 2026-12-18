package com.homeruntech.boundary.ui

import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.Target
import com.homeruntech.boundary.driver.DriverProfile
import com.homeruntech.boundary.driver.DriverProfiles
import com.homeruntech.boundary.driver.placeholderHost
import com.homeruntech.boundary.ide.BoundaryIntrospection
import com.homeruntech.boundary.ide.BoundarySqlException
import com.homeruntech.boundary.ide.loadBoundaryDatabases
import com.homeruntech.boundary.ide.setDefaultBoundaryScope
import com.intellij.database.Dbms
import com.intellij.database.dataSource.DataSourceStorage
import com.intellij.database.dataSource.DataSourceStorageScope
import com.intellij.database.dataSource.DatabaseConnectionConfig
import com.intellij.database.dataSource.DatabaseDriverManager
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.database.dataSource.LocalDataSourceManager
import com.intellij.database.util.DbImplUtilCore
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.sql.SQLException
import javax.swing.DefaultComboBoxModel
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JTextField
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener

internal class CreateDataSourceDialog(
    private val project: Project?,
    private val target: Target,
    private val controller: String,
    profiles: DriverProfiles,
) : DialogWrapper(project) {
    private var profile: DriverProfile? = profiles.forDefaultPort(target.defaultPort).let { candidates ->
        val preferred = DbImplUtilCore.guessDatabaseDriver(Dbms.MSSQL)?.id
        candidates.firstOrNull { it.id == preferred } ?: candidates.firstOrNull { it.id == "sqlserver.ms" }
    }
    private lateinit var driverField: JComponent
    private lateinit var nameField: JTextField
    private lateinit var databaseField: JComboBox<String>
    private val databaseStatus = JBLabel(" ").setAllowAutoWrapping(true).apply {
        putClientProperty("html.disable", true)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private var databaseLoad: Job? = null
    private var databasesLoaded = false
    private lateinit var readOnlyField: JCheckBox
    private lateinit var globalField: JCheckBox
    private val projectStorageAvailable = project != null && !project.isDefault
    private val driverChoices = profiles.all.map(::DriverChoice)
    val form by lazy { buildForm() }

    init {
        title = "Create Boundary Data Source"
        setOKButtonText("Create")
        Disposer.register(disposable) { scope.cancel() }
        init()
    }

    override fun createCenterPanel() = form

    private fun buildForm() = panel {
        row("Driver:") {
            driverField = comboBox(driverChoices).applyToComponent {
                selectedItem = driverChoices.firstOrNull { it.profile == profile }
                addActionListener { selectProfile((selectedItem as? DriverChoice)?.profile) }
            }.align(AlignX.FILL).component
        }
        row("Name:") {
            val scope = target.scopeName?.takeIf(String::isNotBlank) ?: target.scopeId
            nameField = textField().applyToComponent { text = "$scope / ${target.displayName()}" }
                .align(AlignX.FILL).component
        }
        row("Database name:") {
            databaseField = comboBox(emptyList<String>()).applyToComponent {
                isEditable = true
                addPopupMenuListener(object : PopupMenuListener {
                    override fun popupMenuWillBecomeVisible(event: PopupMenuEvent) = loadDatabases()
                    override fun popupMenuWillBecomeInvisible(event: PopupMenuEvent) = Unit
                    override fun popupMenuCanceled(event: PopupMenuEvent) = Unit
                })
            }.align(AlignX.FILL).component
        }
        row { cell(databaseStatus).align(AlignX.FILL) }
        row { readOnlyField = checkBox("Read-only").component }
        row {
            globalField = checkBox("Make global (available in all projects)").applyToComponent {
                isSelected = !projectStorageAvailable
                isEnabled = projectStorageAvailable
            }.component
        }
    }

    private fun selectProfile(selected: DriverProfile?) {
        if (selected == profile) return
        profile = selected
        databaseLoad?.cancel()
        databaseLoad = null
        databasesLoaded = false
        databaseStatus.text = " "
        replaceDatabaseChoices(emptyList())
    }

    private fun loadDatabases() {
        val selected = profile ?: return
        if (databasesLoaded || databaseLoad?.isActive == true) return
        val databaseProject = project?.takeIf { it.isOpen }
        if (databaseProject == null) {
            databaseStatus.text = "Open a project to load databases, or enter a database name."
            return
        }
        databaseStatus.text = "Loading databases…"
        databaseLoad = scope.launch(ModalityState.current().asContextElement()) {
            try {
                val source = boundaryDataSource(target, controller, selected, null, temporary = true)
                val names = loadBoundaryDatabases(databaseProject, source)
                databasesLoaded = true
                databaseStatus.text = if (names.isEmpty()) "No accessible databases." else " "
                val reopen = databaseField.isPopupVisible && names.isNotEmpty()
                if (reopen) databaseField.hidePopup()
                replaceDatabaseChoices(names)
                if (reopen) databaseField.showPopup()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (cancelled: ProcessCanceledException) {
                throw cancelled
            } catch (failure: BoundarySqlException) {
                databaseStatus.text = failure.message.orEmpty()
            } catch (failure: SQLException) {
                // JDBC messages (including causes) can contain the brokered credentials.
                databaseStatus.text = BoundaryFailure.ConnectionFailed(failure.sqlState).message()
            } catch (failure: Exception) {
                // Log only the type: messages and causes can carry the brokered credentials.
                logger<CreateDataSourceDialog>().warn("Boundary database list failed: ${failure.javaClass.name}")
                databaseStatus.text = "Could not load databases. Download any missing driver files in " +
                    "Data Sources and Drivers > Drivers, or enter a database name."
            }
        }
    }

    private fun replaceDatabaseChoices(names: List<String>) {
        val typed = databaseField.editor.item
        databaseField.model = DefaultComboBoxModel(names.toTypedArray()).apply { selectedItem = null }
        databaseField.editor.item = typed
    }

    private val databaseName get() = databaseField.editor.item?.toString()

    public override fun doValidate(): ValidationInfo? {
        val selected = profile ?: return ValidationInfo("Choose a supported driver.", driverField)
        return when {
            nameField.text.isBlank() -> ValidationInfo("Enter a data source name.", nameField)
            selected.initialUrl(selected.defaultPort, databaseName) == null ->
                ValidationInfo("Enter a database name that ${selected.displayName} can represent.", databaseField)
            else -> null
        }
    }

    public override fun doOKAction() {
        if (doValidate() != null) return
        createBoundaryDataSource(
            project, target, controller, checkNotNull(profile), nameField.text.trim(), databaseName,
            readOnlyField.isSelected, globalField.isSelected,
        )
        super.doOKAction()
    }

    private class DriverChoice(val profile: DriverProfile) {
        override fun toString() = profile.displayName
    }
}

fun createBoundaryDataSource(
    project: Project?,
    target: Target,
    controller: String,
    profile: DriverProfile,
    name: String,
    database: String?,
    readOnly: Boolean,
    global: Boolean,
): LocalDataSource {
    val openProject = project?.takeUnless { it.isDefault }
    return boundaryDataSource(target, controller, profile, database, temporary = false).also {
        it.name = name
        it.isReadOnly = readOnly
        it.storageScope = if (global || openProject == null) {
            DataSourceStorageScope.DSSS_APPLICATION
        } else {
            DataSourceStorageScope.DSSS_PROJECT
        }
        it.setDefaultBoundaryScope(database)
        if (openProject == null) DataSourceStorage.getStorage().addDataSource(it)
        else {
            LocalDataSourceManager.getInstance(openProject).addDataSource(it)
            openProject.service<BoundaryIntrospection>().request(it)
        }
    }
}

private fun boundaryDataSource(
    target: Target,
    controller: String,
    profile: DriverProfile,
    database: String?,
    temporary: Boolean,
): LocalDataSource {
    val port = target.defaultPort?.takeIf { it in 1..65535 } ?: profile.defaultPort
    val url = requireNotNull(profile.initialUrl(port, database, placeholderHost(target.name))) { "Invalid database name for the selected driver." }
    val driver = checkNotNull(DatabaseDriverManager.getInstance().getDriver(profile.id))
    return LocalDataSource.fromDriver(driver, url, temporary).also {
        it.passwordStorage = LocalDataSource.Storage.NO
        it.setBoundaryTarget(target, controller)
    }
}

internal const val BOUNDARY_AUTH = "boundary"
internal const val CONTROLLER_KEY = "boundary.controller"
internal const val TARGET_KEY = "boundary.targetId"
private const val SCOPE_ID_KEY = "boundary.scopeId"
private const val SCOPE_NAME_KEY = "boundary.scopeName"
private const val TARGET_NAME_KEY = "boundary.targetName"

internal fun LocalDataSource.setBoundaryTarget(target: Target, controller: String) {
    storeBoundaryTarget(target, controller)
    authProviderId = BOUNDARY_AUTH
}

internal fun DatabaseConnectionConfig.storeBoundaryTarget(target: Target, controller: String) {
    setAdditionalProperty(CONTROLLER_KEY, controller.trimEnd('/'))
    setAdditionalProperty(TARGET_KEY, target.id)
    setAdditionalProperty(SCOPE_ID_KEY, target.scopeId)
    setAdditionalProperty(SCOPE_NAME_KEY, target.scopeName?.takeIf(String::isNotBlank))
    setAdditionalProperty(TARGET_NAME_KEY, target.name?.takeIf(String::isNotBlank))
}

internal fun DatabaseConnectionConfig.clearBoundaryTargetDescription() {
    setAdditionalProperty(SCOPE_ID_KEY, null)
    setAdditionalProperty(SCOPE_NAME_KEY, null)
    setAdditionalProperty(TARGET_NAME_KEY, null)
}
