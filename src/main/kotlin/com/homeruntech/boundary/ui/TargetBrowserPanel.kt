package com.homeruntech.boundary.ui

import com.homeruntech.boundary.client.BoundaryException
import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.Target
import com.homeruntech.boundary.driver.DriverProfiles
import com.homeruntech.boundary.ide.BoundaryClients
import com.homeruntech.boundary.ide.BoundarySettings
import com.homeruntech.boundary.ide.SignIn
import com.intellij.database.dataSource.DataSourceStorage
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.ui.HyperlinkLabel
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath
import javax.swing.tree.DefaultTreeCellRenderer
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreeSelectionModel

internal class TargetBrowserPanel(
    private val project: Project?,
    private val clients: BoundaryClients = BoundaryClients.getInstance(),
    private val profiles: DriverProfiles = service(),
    private val chooseTarget: ((Target, String) -> Unit)? = null,
    chooseLabel: String = if (chooseTarget == null) "Create data source" else "Use selected target",
) : JPanel(BorderLayout()), Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val tree = Tree(DefaultTreeModel(DefaultMutableTreeNode()))
    private val scrollPane = JBScrollPane(tree)
    private val status = JBLabel().setAllowAutoWrapping(true)
    private val statusActions = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val refreshButton = JButton("Refresh").apply { addActionListener { refresh() } }
    private val signInButton = JButton("Sign in").apply { addActionListener { signIn() } }
    private val selectButton = JButton(chooseLabel)
    private var listing: Job? = null
    private var signingIn: Job? = null
    private var controller: String? = null
    private var configuredTargets = emptySet<String>()

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        tree.cellRenderer = DefaultTreeCellRenderer().apply { putClientProperty("html.disable", true) }
        tree.addTreeSelectionListener { updateSelection() }
        selectButton.addActionListener {
            val target = selectedTarget() ?: return@addActionListener
            val address = controller ?: return@addActionListener
            if (chooseTarget != null) {
                chooseTarget.invoke(target, address)
            } else {
                CreateDataSourceDialog(project, target, address, profiles).showAndGet()
            }
        }
        add(JPanel(FlowLayout(FlowLayout.LEADING)).apply {
            add(refreshButton)
            add(signInButton)
            add(selectButton)
        }, BorderLayout.NORTH)
        add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            status.alignmentX = LEFT_ALIGNMENT
            statusActions.alignmentX = LEFT_ALIGNMENT
            add(status)
            add(statusActions)
            add(scrollPane)
        }, BorderLayout.CENTER)

        val bus = project?.takeUnless { it.isDefault }?.messageBus ?: ApplicationManager.getApplication().messageBus
        bus.connect(this).subscribe(DataSourceStorage.TOPIC, object : DataSourceStorage.Listener {
            override fun dataSourceAdded(dataSource: LocalDataSource) = updateMarksLater()
            override fun dataSourceRemoved(dataSource: LocalDataSource) = updateMarksLater()
            override fun dataSourceChanged(dataSource: LocalDataSource?, structChanged: Boolean) = updateMarksLater()
        })
        showStatus("Loading Boundary targets…")
        signInButton.isEnabled = false
    }

    fun refresh(modality: ModalityState = ModalityState.current()) {
        listing?.cancel()
        showStatus("Loading Boundary targets…")
        signInButton.isEnabled = false
        listing = scope.launch(modality.asContextElement()) {
            try {
                val catalog = clients.listTargetCatalog()
                val targets = withContext(Dispatchers.Default) { buildTargetTree(catalog.targets, catalog.scopes) }
                showTargets(catalog.controller, targets)
                signInButton.isEnabled = true
            } catch (failure: BoundaryException) {
                showFailure(failure.failure)
            }
        }
    }

    private fun signIn() {
        if (signingIn?.isActive == true) return
        val modality = ModalityState.current()
        listing?.cancel()
        refreshButton.isEnabled = false
        signInButton.isEnabled = false
        showStatus("Signing in to Boundary…")
        signingIn = scope.launch(modality.asContextElement()) {
            try {
                val failure = SignIn.run(if (chooseTarget == null) project else null)
                if (failure == null) refresh(modality) else showFailure(failure, canSignIn = true)
            } catch (cancelled: CancellationException) {
                if (scope.isActive) refresh(modality)
                throw cancelled
            } finally {
                refreshButton.isEnabled = true
            }
        }
    }

    private fun showFailure(failure: BoundaryFailure, canSignIn: Boolean = false) {
        showStatus(failure.message())
        signInButton.isEnabled = canSignIn || failure == BoundaryFailure.SignedOut
        when (failure) {
            BoundaryFailure.SignedOut -> statusActions.add(JButton("Sign in").apply { addActionListener { signIn() } })
            BoundaryFailure.ClientMissing, is BoundaryFailure.ClientTooOld -> {
                signInButton.isEnabled = false
                statusActions.add(JButton("Choose the boundary executable…").apply {
                    addActionListener { chooseExecutable() }
                })
                statusActions.add(installLink("Install Boundary CLI", "https://developer.hashicorp.com/boundary/install"))
                statusActions.add(installLink(
                    "Install Boundary Desktop",
                    "https://developer.hashicorp.com/boundary/tutorials/oss-getting-started/oss-getting-started-desktop-app",
                ))
            }
            BoundaryFailure.UnsupportedEnvironment -> signInButton.isEnabled = false
            else -> Unit
        }
        statusActions.isVisible = statusActions.componentCount > 0
        revalidate()
        repaint()
    }

    private fun chooseExecutable() {
        val descriptor = FileChooserDescriptorFactory.singleFile().withTitle("Choose the boundary executable.")
        FileChooser.chooseFile(descriptor, project, this, null) { file ->
            val settings = BoundarySettings.getInstance()
            settings.update(settings.getState().copy(clientPath = file.path))
            refresh()
        }
    }

    private fun showStatus(text: String) {
        controller = null
        tree.model = DefaultTreeModel(DefaultMutableTreeNode())
        scrollPane.isVisible = false
        status.text = text
        status.isVisible = true
        statusActions.removeAll()
        statusActions.isVisible = false
        updateSelection()
        revalidate()
        repaint()
    }

    private fun showTargets(address: String, targets: List<ScopeNode>) {
        controller = address
        updateMarks()
        val root = DefaultMutableTreeNode()
        targets.map(::toTreeNode).forEach(root::add)
        tree.model = DefaultTreeModel(root)
        for (index in 0 until root.childCount) {
            val organization = root.getChildAt(index) as DefaultMutableTreeNode
            tree.expandPath(TreePath(organization.path))
        }
        scrollPane.isVisible = targets.isNotEmpty()
        status.isVisible = targets.isEmpty()
        if (targets.isEmpty()) status.text = "No Boundary targets available for data sources."
        updateSelection()
        revalidate()
        repaint()
    }

    private fun toTreeNode(node: ScopeNode): DefaultMutableTreeNode = DefaultMutableTreeNode(node.name).apply {
        node.children.map(::toTreeNode).forEach(::add)
        node.targets.forEach { add(DefaultMutableTreeNode(TargetRow(it), false)) }
    }

    private fun selectedTarget(): Target? =
        ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? TargetRow)?.target

    private fun updateSelection() {
        selectButton.isEnabled = controller != null && selectedTarget() != null &&
            (chooseTarget != null || profiles.all.isNotEmpty())
    }

    private fun updateMarksLater() {
        scope.launch { updateMarks() }
    }

    private fun updateMarks() {
        val address = controller ?: return
        configuredTargets = DataSourceStorage.getStorage(project?.takeUnless { it.isDefault }).dataSources.asSequence()
            .filter { it.authProviderId == BOUNDARY_AUTH && it.getAdditionalProperty(CONTROLLER_KEY)?.trimEnd('/') == address }
            .mapNotNull { it.getAdditionalProperty(TARGET_KEY) }
            .toSet()
        tree.repaint()
    }

    override fun dispose() {
        scope.cancel()
    }

    private inner class TargetRow(val target: Target) {
        override fun toString() = buildString {
            append(target.displayName()).append(" — ").append(target.type)
            target.defaultPort?.let { append(" :").append(it) }
            target.description?.takeIf(String::isNotBlank)?.let { append(" — ").append(it) }
            if (target.id in configuredTargets) append(" — Data source exists")
        }
    }
}

private fun installLink(text: String, url: String) = HyperlinkLabel(text).apply { setHyperlinkTarget(url) }
