package com.homeruntech.boundary.ide

import com.homeruntech.boundary.client.BoundaryCli
import com.homeruntech.boundary.client.BoundaryException
import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.ClientSource
import com.homeruntech.boundary.client.ControllerSource
import com.homeruntech.boundary.client.LocateResult
import com.homeruntech.boundary.client.MINIMUM_CLIENT_VERSION
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.net.URI
import java.net.URISyntaxException
import javax.swing.DefaultComboBoxModel

class BoundarySettingsConfigurable : BoundConfigurable("Boundary"), SearchableConfigurable {
    override fun getId(): String = "com.homeruntech.boundary.settings"

    override fun createPanel(): DialogPanel {
        val settings = BoundarySettings.getInstance()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        Disposer.register(checkNotNull(disposable)) { scope.cancel() }
        val clientStatus = JBLabel()
        val controllerStatus = JBLabel()
        val signInStatus = JBLabel()
        lateinit var installLinks: Row
        lateinit var clientPath: TextFieldWithBrowseButton
        lateinit var controllerAddress: JBTextField
        lateinit var authMethod: ComboBox<String>
        var authMethodChoices = emptyMap<String, String>()
        var probe: Job? = null
        var signingIn: Job? = null

        fun selectedAuthMethodId(): String? {
            val text = authMethod.editor.item?.toString().orEmpty()
            return authMethodChoices[text] ?: text.trim().takeUnless { it.isEmpty() || it == AUTOMATIC }
        }

        fun selectAuthMethod(id: String?) {
            val label = authMethodChoices.entries.firstOrNull { it.value == id }?.key ?: id ?: AUTOMATIC
            authMethod.selectedItem = label
            authMethod.editor.item = label
        }

        fun updateAuthMethodChoices(choices: Map<String, String>) {
            val id = selectedAuthMethodId()
            authMethodChoices = choices
            authMethod.model = DefaultComboBoxModel((listOf(AUTOMATIC) + choices.keys).toTypedArray())
            selectAuthMethod(id)
        }

        fun refreshStatus() {
            probe?.cancel()
            updateAuthMethodChoices(emptyMap())
            clientStatus.text = "Looking for the Boundary client…"
            controllerStatus.text = "Resolving the controller…"
            installLinks.visible(false)
            probe = scope.launch(ModalityState.current().asContextElement()) {
                val clients = BoundaryClients.getInstance()
                val controller = runInterruptible(Dispatchers.IO) { clients.defaultController() }
                controllerStatus.text = controller?.let { "${it.address} (${it.source.displayName()})" }
                    ?: BoundaryFailure.NoController.message()

                val located = try {
                    runInterruptible(Dispatchers.IO) { clients.locate() }
                } catch (failure: BoundaryException) {
                    clientStatus.text = failure.failure.message()
                    installLinks.visible(true)
                    return@launch
                }
                clientStatus.text = when (located) {
                    is LocateResult.Found -> located.client.let { "${it.path} — ${it.version} (${it.source.displayName()})" }
                    is LocateResult.TooOld -> BoundaryFailure.ClientTooOld(located.version, MINIMUM_CLIENT_VERSION).message()
                    LocateResult.Missing -> BoundaryFailure.ClientMissing.message()
                }
                installLinks.visible(located !is LocateResult.Found)
                if (located is LocateResult.Found && controller != null) {
                    val cli = clients.cliAt(located.client.path, controller.address)
                    updateAuthMethodChoices(listAuthMethodChoices(cli))
                }
            }
        }

        fun formState() = BoundarySettings.State(
            clientPath.text.trim().ifEmpty { null },
            controllerAddress.text.trim().ifEmpty { null },
            selectedAuthMethodId(),
        )

        fun resetFields() {
            val saved = settings.getState()
            clientPath.text = saved.clientPath.orEmpty()
            controllerAddress.text = saved.controllerAddress.orEmpty()
            selectAuthMethod(saved.authMethodId)
            signInStatus.text = ""
            refreshStatus()
        }

        return panel {
            row("Boundary executable:") {
                val descriptor = FileChooserDescriptorFactory.singleFile().withTitle("Choose the boundary executable…")
                clientPath = textFieldWithBrowseButton(descriptor).align(AlignX.FILL).component
            }
            row("Controller address:") {
                controllerAddress = textField().align(AlignX.FILL).component
            }
            row("Auth method:") {
                authMethod = comboBox<String>(listOf(AUTOMATIC), textListCellRenderer("") { it })
                    .align(AlignX.FILL).component.apply { isEditable = true }
                rowComment("Automatic prefers an organization’s primary OIDC method. You can also enter an OIDC method ID.")
            }
            row("Located client:") { cell(clientStatus) }
            installLinks = row {
                browserLink("Install Boundary CLI", "https://developer.hashicorp.com/boundary/install")
                browserLink(
                    "Install Boundary Desktop",
                    "https://developer.hashicorp.com/boundary/tutorials/oss-getting-started/oss-getting-started-desktop-app",
                )
            }
            row("Resolved controller:") { cell(controllerStatus) }
            row {
                button("Sign in") {
                    if (signingIn?.isActive == true) return@button
                    if (isModified) {
                        signInStatus.text = "Apply your changes before signing in."
                        return@button
                    }
                    signInStatus.text = ""
                    signingIn = scope.launch(ModalityState.current().asContextElement()) {
                        val failure = SignIn.run(null)
                        if (failure == null) {
                            signInStatus.text = "Signed in to Boundary."
                        } else {
                            val message = failure.message()
                            signInStatus.text = message
                            NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
                                .createNotification(message, NotificationType.ERROR)
                                .notify(null)
                        }
                    }
                }
                cell(signInStatus)
            }
            onIsModified { formState() != settings.getState() }
            onReset(::resetFields)
            onApply {
                val state = formState()
                if (state.controllerAddress?.let(::isPlainControllerAddress) == false) {
                    throw ConfigurationException("Enter an HTTP or HTTPS controller address without credentials, a query, or a fragment.")
                }
                settings.update(state)
                signInStatus.text = ""
                refreshStatus()
            }
        }.also { resetFields() }
    }

    private suspend fun listAuthMethodChoices(cli: BoundaryCli): Map<String, String> {
        val methods = try {
            cli.listAuthMethods().filter { it.type == "oidc" }
        } catch (_: BoundaryException) {
            return emptyMap()
        }
        if (methods.isEmpty()) return emptyMap()

        val scopeNames = try {
            cli.listScopes().value
        } catch (_: BoundaryException) {
            emptyMap()
        }
        return methods.associate { method ->
            val name = method.name?.takeIf(String::isNotBlank) ?: "OIDC"
            val scope = scopeNames[method.scopeId]?.takeIf(String::isNotBlank) ?: method.scopeId
            "$name — $scope (${method.id})" to method.id
        }
    }

    private fun isPlainControllerAddress(address: String): Boolean = try {
        val uri = URI(address)
        (uri.scheme == "https" || uri.scheme == "http") &&
            uri.host != null && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null
    } catch (_: URISyntaxException) {
        false
    }

    private fun ClientSource.displayName(): String = when (this) {
        ClientSource.SETTINGS -> "Settings"
        ClientSource.PATH -> "PATH"
        ClientSource.KNOWN_LOCATION -> "Known installation location"
        ClientSource.DESKTOP -> "Boundary Desktop"
    }

    private fun ControllerSource.displayName(): String = when (this) {
        ControllerSource.DATA_SOURCE -> "Data source"
        ControllerSource.SETTINGS -> "Settings"
        ControllerSource.ENVIRONMENT -> "BOUNDARY_ADDR"
        ControllerSource.DESKTOP -> "Boundary Desktop"
    }

    private companion object {
        const val AUTOMATIC = "Automatic"
        const val NOTIFICATION_GROUP = "Boundary"
    }
}
