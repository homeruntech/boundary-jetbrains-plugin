package com.homeruntech.boundary.ui

import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.database.access.DatabaseCredentials
import com.intellij.database.dataSource.DatabaseAuthProvider
import com.intellij.database.dataSource.DatabaseAuthProviderParam.TextParam
import com.intellij.database.dataSource.DatabaseConnectionConfig
import com.intellij.database.dataSource.DatabaseConnectionPoint
import com.intellij.database.dataSource.url.template.MutableParametersHolder
import com.intellij.database.dataSource.url.template.ParametersHolder
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.project.Project
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.TextFieldWithAutoCompletion
import com.intellij.ui.TextFieldWithAutoCompletionListProvider
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import javax.swing.JComponent
import javax.swing.JTextField

internal class BoundaryAuthWidget(
    project: Project,
    private val credentials: DatabaseCredentials,
    private val target: TextParam,
    private val host: TextParam,
    private val port: TextParam,
    private val choices: () -> Map<String, BoundaryTargetCompletion.Choice>,
) : DatabaseAuthProvider.AuthWidget {
    @Volatile
    private var point: DatabaseConnectionPoint? = null
    private var selected: BoundaryTargetCompletion.Choice? = null
    private var changed = Runnable {}
    private var resetting = false
    private val targetField = TextFieldWithAutoCompletion(project, TargetLookup(), true, null).apply {
        toolTipText = "Target is required."
        addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) = notifyChanged()
        })
    }
    private val hostField = JTextField()
    private val portField = JTextField()
    private val form = panel {
        row("${target.name}:") { cell(targetField).align(AlignX.FILL) }
        row("${host.name}:") { cell(hostField).align(AlignX.FILL) }
        row("${port.name}:") { cell(portField).align(AlignX.FILL) }
        row { comment("Host, port and URL are replaced by a local Boundary proxy at every connection.") }
    }

    init {
        for (field in listOf(hostField, portField)) {
            field.document.addDocumentListener(object : DocumentAdapter() {
                override fun textChanged(e: javax.swing.event.DocumentEvent) = notifyChanged()
            })
        }
    }

    override fun reset(point: DatabaseConnectionPoint, resetCredentials: Boolean) {
        this.point = point
        selected = null
        resetting = true
        try {
            targetField.text = target.load(point, credentials).orEmpty()
            hostField.text = host.load(point, credentials).orEmpty()
            portField.text = port.load(point, credentials).orEmpty()
        } finally {
            resetting = false
        }
        target.completion?.getItems(point) {}
    }

    override fun save(config: DatabaseConnectionConfig, copyCredentials: Boolean) {
        val id = targetField.text.trim()
        val previousId = config.getAdditionalProperty(target.id)
        val choice = selected?.takeIf { it.target.id == id }
        target.save(id, config, credentials)
        host.save(hostField.text.trim(), config, credentials)
        port.save(portField.text.trim(), config, credentials)
        when {
            choice != null -> config.storeBoundaryTarget(choice.target, choice.controller)
            previousId != id.ifEmpty { null } -> config.clearBoundaryTargetDescription()
        }
    }

    override fun onChanged(r: Runnable) { changed = r }
    override fun getComponent(): JComponent = form
    override fun getPreferredFocusedComponent(): JComponent = targetField
    override fun isPasswordChanged() = false
    override fun hidePassword() = Unit
    override fun reloadCredentials() = Unit
    override fun forceSave() = Unit
    override fun updateFromUrl(holder: ParametersHolder) = Unit
    override fun updateUrl(model: MutableParametersHolder) = Unit

    private fun notifyChanged() {
        if (!resetting) changed.run()
    }

    private inner class TargetLookup : TextFieldWithAutoCompletionListProvider<BoundaryTargetCompletion.Choice>(emptyList()) {
        override fun getItems(
            prefix: String?,
            cached: Boolean,
            parameters: CompletionParameters,
        ): Collection<BoundaryTargetCompletion.Choice> {
            val current = point ?: return emptyList()
            val items = target.completion?.getItems(current) {} ?: return emptyList()
            if (items.isEmpty()) return emptyList()
            val available = choices()
            return items.mapNotNull(available::get)
        }

        override fun getLookupString(item: BoundaryTargetCompletion.Choice) = item.target.id

        override fun createLookupBuilder(item: BoundaryTargetCompletion.Choice): LookupElementBuilder =
            super.createLookupBuilder(item)
                .withPresentableText(item.label)
                .withLookupString(item.label)
                .withLookupString(item.target.displayName())
                .withInsertHandler { _, _ ->
                    selected = item
                    notifyChanged()
                }
    }
}
