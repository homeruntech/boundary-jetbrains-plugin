package com.homeruntech.boundary.ui

import com.homeruntech.boundary.driver.DriverProfiles
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction

class CreateFromBoundaryTargetAction : DumbAwareAction() {
    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project
        val picker = TargetPicker(project, "Boundary Target", "Use selected target")
        if (!picker.showAndGet()) return
        val (target, controller) = checkNotNull(picker.selection)
        CreateDataSourceDialog(project, target, controller, service<DriverProfiles>()).showAndGet()
    }
}
