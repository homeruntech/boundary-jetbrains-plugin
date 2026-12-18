package com.homeruntech.boundary.ide

import com.homeruntech.boundary.fake.ExitedProcess
import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.replaceService
import java.awt.Component
import java.awt.Container
import java.nio.file.Path
import javax.swing.JComboBox
import javax.swing.JTextField
import javax.swing.SwingUtilities

class BoundarySettingsConfigurableTest : DatabaseTest() {
    fun testAuthMethodChoicesAndManualIdSaveThroughSettings() {
        val app = ApplicationManager.getApplication()
        val client = Path.of("test tools", "boundary").toAbsolutePath()
        val settings = BoundarySettings().apply {
            update(BoundarySettings.State(client.toString(), "https://controller.example.test"))
        }
        val launcher = RecordingLauncher { command ->
            check(!SwingUtilities.isEventDispatchThread())
            when (command.drop(1).first()) {
                "version" -> ExitedProcess("Version Number: 0.21.3\n")
                "auth-methods" -> ExitedProcess("""{"items":[
                    {"id":"amoidc_TESTGLOB01","type":"oidc","scope_id":"global","name":"Example SSO"},
                    {"id":"amoidc_TESTORG001","type":"oidc","scope_id":"o_TESTORG001","name":"Example SSO"},
                    {"id":"ampw_TESTORG001","type":"password","scope_id":"o_TESTORG001","name":"Password"}
                ]}""")
                "scopes" -> ExitedProcess("""{"items":[{"id":"o_TESTORG001","name":"Test organization"}]}""")
                else -> error("Unexpected process launch")
            }
        }
        val clients = BoundaryClients(
            settings::getState,
            EnvironmentGuard { null },
            launcher,
            emptyMap(),
            { testLocatorEnvironment(SystemLocatorEnvironment(it), setOf(client)) },
            { null },
        )
        app.replaceService(BoundarySettings::class.java, settings, testRootDisposable)
        app.replaceService(BoundaryClients::class.java, clients, testRootDisposable)

        val configurable = BoundarySettingsConfigurable()
        try {
            val combo = onEdt { configurable.createComponent().descendants().filterIsInstance<JComboBox<*>>().single() }
            await { onEdt { combo.itemCount > 1 } }
            onEdt {
                assertEquals(
                    listOf("Automatic", "Example SSO — global (amoidc_TESTGLOB01)", "Example SSO — Test organization (amoidc_TESTORG001)"),
                    (0 until combo.itemCount).map { combo.getItemAt(it).toString() },
                )
                assertFalse(configurable.isModified)

                combo.selectedIndex = 2
                configurable.apply()
                assertEquals("amoidc_TESTORG001", settings.getState().authMethodId)

                (combo.editor.editorComponent as JTextField).text = "amoidc_TESTMANUAL"
                assertTrue(configurable.isModified)
                configurable.apply()
                assertEquals("amoidc_TESTMANUAL", settings.getState().authMethodId)

                combo.selectedIndex = 0
                configurable.apply()
                assertNull(settings.getState().authMethodId)
            }
        } finally {
            onEdt(configurable::disposeUIResources)
        }
    }

    private fun Container.descendants(): Sequence<Component> = components.asSequence().flatMap {
        sequenceOf(it) + if (it is Container) it.descendants() else emptySequence()
    }

    private fun <T> onEdt(action: () -> T): T {
        var result: Result<T>? = null
        ApplicationManager.getApplication().invokeAndWait { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }
}
