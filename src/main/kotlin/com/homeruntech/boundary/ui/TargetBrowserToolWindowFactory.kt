package com.homeruntech.boundary.ui

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory

class TargetBrowserToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val browser = TargetBrowserPanel(project)
        val content = ContentFactory.getInstance().createContent(browser, "", false)
        content.setDisposer(browser)
        toolWindow.contentManager.addContent(content)
        browser.refresh()
    }
}
