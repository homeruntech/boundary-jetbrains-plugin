package com.homeruntech.boundary.ui

import com.homeruntech.boundary.client.Target
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.JBUI
import javax.swing.SwingUtilities

internal class TargetPicker(project: Project?, title: String, chooseLabel: String) : DialogWrapper(project) {
    var selection: Pair<Target, String>? = null
        private set
    private val browser = TargetBrowserPanel(
        project,
        chooseLabel = chooseLabel,
        chooseTarget = { target, controller ->
            selection = target to controller
            close(OK_EXIT_CODE)
        },
    )

    init {
        this.title = title
        Disposer.register(disposable, browser)
        browser.preferredSize = JBUI.size(640, 380)
        init()
    }

    override fun createActions() = arrayOf(cancelAction)
    public override fun createCenterPanel() = browser

    override fun beforeShowCallback() {
        // Start inside the dialog's event loop so the result can render while the dialog is modal.
        SwingUtilities.invokeLater { if (!isDisposed) browser.refresh() }
    }
}
