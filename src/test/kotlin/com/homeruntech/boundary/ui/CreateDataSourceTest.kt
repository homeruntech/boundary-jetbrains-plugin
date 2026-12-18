package com.homeruntech.boundary.ui

import com.homeruntech.boundary.client.BoundaryFailure
import com.homeruntech.boundary.client.LaunchSpec
import com.homeruntech.boundary.client.ProcessLauncher
import com.homeruntech.boundary.client.SystemProcessLauncher
import com.homeruntech.boundary.client.Target
import com.homeruntech.boundary.driver.DriverProfile
import com.homeruntech.boundary.driver.DriverProfiles
import com.homeruntech.boundary.driver.SqlServerProfile
import com.homeruntech.boundary.fake.FakeBoundaryScript
import com.homeruntech.boundary.fake.FakeResponse
import com.homeruntech.boundary.ide.BoundaryAuthProvider
import com.homeruntech.boundary.ide.BoundaryClients
import com.homeruntech.boundary.ide.BoundaryIntrospection
import com.homeruntech.boundary.ide.BoundarySettings
import com.homeruntech.boundary.ide.EnvironmentGuard
import com.homeruntech.boundary.ide.FakeDatabaseTest
import com.homeruntech.boundary.ide.RecordingLauncher
import com.homeruntech.boundary.ide.SystemLocatorEnvironment
import com.homeruntech.boundary.ide.TARGET
import com.homeruntech.boundary.ide.testLocatorEnvironment
import com.homeruntech.boundary.testing.RecordingDriver
import com.intellij.codeInsight.completion.CodeCompletionHandlerBase
import com.intellij.codeInsight.completion.CompletionType
import com.intellij.codeInsight.lookup.LookupElementPresentation
import com.intellij.codeInsight.lookup.LookupManager
import com.intellij.credentialStore.OneTimeString
import com.intellij.database.Dbms
import com.intellij.database.access.DatabaseCredentials
import com.intellij.database.console.JdbcConsole
import com.intellij.database.dataSource.DataSourceStorage
import com.intellij.database.dataSource.DataSourceStorageScope
import com.intellij.database.dataSource.DatabaseConnectionConfig
import com.intellij.database.dataSource.DatabaseAuthProviderParam
import com.intellij.database.dataSource.DatabaseConnectionManager
import com.intellij.database.dataSource.DatabaseDriverImpl
import com.intellij.database.dataSource.DatabaseDriverManager
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.database.dataSource.LocalDataSourceManager
import com.intellij.database.dataSource.LocalDataSourceSerialization
import com.intellij.database.dataSource.SyncQueue
import com.intellij.database.model.ObjectKind
import com.intellij.database.model.ObjectName
import com.intellij.database.util.Casing
import com.intellij.database.util.DbImplUtilCore
import com.intellij.database.util.TreePatternNode
import com.intellij.database.util.TreePatternUtils
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.editor.actionSystem.EditorActionManager
import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.replaceService
import com.intellij.ui.HyperlinkLabel
import com.intellij.ui.TextFieldWithAutoCompletion
import com.intellij.util.ui.classpath.SimpleClasspathElementFactory
import kotlinx.coroutines.CancellationException
import java.awt.Component
import java.awt.Container
import java.io.StringReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.AbstractButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JTextField
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.event.PopupMenuEvent
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

class CreateDataSourceTest : FakeDatabaseTest() {
    private val profile = SqlServerProfile()
    private val credentials get() = DatabaseCredentials.getInstance()
    private val manager get() = LocalDataSourceManager.getInstance(project)
    private val added = mutableListOf<LocalDataSource>()
    private val syncRequests = CopyOnWriteArrayList<String>()

    override fun setUp() {
        super.setUp()
        SyncQueue.withSyncProcessorInterceptor(testRootDisposable) { processor ->
            val source = processor.myTask.getKey() as? LocalDataSource
            if (source?.authProviderId == "boundary") {
                syncRequests += source.uniqueId
                throw CancellationException("No real database in the data source creation test")
            }
        }
    }

    fun testCreationScopesAllSchemasToTheNamedOrDefaultDatabase() = onEdt {
        for ((database, expected) in listOf("synthetic;db" to "synthetic;db", null to "@")) {
            val source = create(database = database)
            assertFalse(source.introspectionScope.isEmpty)
            val catalog = checkNotNull(source.introspectionScope.root.getGroup(ObjectKind.DATABASE)?.children?.single())
            assertTrue(catalog.naming.matches(ObjectName.quoted(expected), Casing.EXACT))
            assertFalse(catalog.naming.matches(ObjectName.quoted("other"), Casing.EXACT))
            val schema = checkNotNull(catalog.getGroup(ObjectKind.SCHEMA)?.children?.single())
            assertTrue(schema.naming is TreePatternNode.NegativeNaming)
            assertTrue(schema.naming.matches(ObjectName.plain("dbo"), Casing.EXACT))
            assertTrue(schema.naming.matches(ObjectName.plain("synthetic_schema"), Casing.EXACT))
        }
    }

    fun testCreationRequestsInitialSynchronization() {
        val source = onEdt { create(database = "synthetic") }
        await(5) { source.uniqueId in syncRequests }
    }

    fun testDatabaseChoicesLoadLazilyWithTheSelectedDriver() = withRecordingDialog { dialog, recording ->
        val combo = onEdt {
            dialog.component<JComboBox<*>>("Database name").also {
                assertTrue(it.isEditable)
                it.editor.item = "typed_database"
            }
        }
        assertTrue("Opening the dialog must not authorize a session", script.invocations().isEmpty())
        onEdt {
            combo.openDropdown()
            assertTrue(dialog.hasStatus("Loading databases…"))
        }
        await { onEdt { combo.itemCount == 2 } }
        onEdt {
            assertEquals(listOf("synthetic_alpha", "synthetic_beta"), (0 until combo.itemCount).map(combo::getItemAt))
            assertEquals("typed_database", combo.editor.item)
            assertFalse(dialog.hasStatus("Loading databases…"))
        }
        awaitStopped()
        val (port, user, password) = Files.readAllLines(recording).single().split(' ')
        assertEquals(script.recordedPort().toString(), port)
        assertEquals("true", user)
        assertEquals("true", password)
    }

    fun testDatabasePickerFailureShowsSafeMessageAndStillAcceptsInput() = withRecordingDialog(failQuery = true) { dialog, _ ->
        val combo = onEdt {
            dialog.component<JComboBox<*>>("Database name").also { it.openDropdown() }
        }
        val message = BoundaryFailure.ConnectionFailed("42000").message()
        await { onEdt { dialog.hasStatus(message) } }
        onEdt {
            assertFalse(dialog.hasStatus("Loading databases…"))
            assertEquals(0, combo.itemCount)
            assertTrue(combo.isEditable)
            combo.editor.item = "manual_database"
            assertNull(dialog.doValidate())
        }
        awaitStopped()
    }

    fun testClosingTheDialogWhileListingDatabasesEndsItsSession() = withRecordingDialog(holdQuery = true) { dialog, recording ->
        onEdt { dialog.component<JComboBox<*>>("Database name").openDropdown() }
        await { "query" in Files.readAllLines(recording) }
        onEdt { dialog.disposeIfNeeded() }
        awaitStopped(seconds = 15)
        await(10) {
            DatabaseConnectionManager.getInstance().activeConnections.none {
                it.connectionPoint.dataSource.driverClass == RecordingDriver::class.java.name
            }
        }
    }

    fun testBoundaryTargetActionIsRegisteredInDatabaseMenus() {
        val actions = ActionManager.getInstance()
        val action = actions.getAction("Boundary.CreateFromTarget")
        assertNotNull("Boundary Target action is missing", action)
        for (id in listOf(
            "DatabaseView.AddDataSourceGroup",
            "DatabaseView.AddDataSourceFromCloud",
            "DatabaseView.EmptyState.CreateDataSource",
            "WelcomeScreen.QuickStart",
        )) {
            val group = actions.getAction(id) as DefaultActionGroup
            assertTrue("Boundary Target action is not registered in $id", action in group.getChildren(actions))
        }
    }

    @Suppress("DEPRECATION") // Exercise the widget hook called by Database Tools.
    fun testTargetCompletionListsAuthorizedTargetsWithoutBlockingEdt() {
        val (clients, fake) = fakeClients(COMPLETION_TARGETS)
        ApplicationManager.getApplication().replaceService(BoundaryClients::class.java, clients, testRootDisposable)
        val config: DatabaseConnectionConfig = LocalDataSource()
        val provider = BoundaryAuthProvider()
        val param = provider.getAuthParams(config)
            .single { it.id == "boundary.targetId" } as DatabaseAuthProviderParam.TextParam
        val completion = checkNotNull(param.completion) { "Target completion is missing" }
        val expected = listOf("ttcp_other", "ttcp_demo")

        await { onEdt { completion.getItems(config) { fail(it) } == expected } }
        assertEquals(expected, onEdt { completion.getItems(config) { fail(it) } })
        assertEquals(1, fake.invocations().count { it.arguments.first() == "targets" })

        onEdt {
            val widget = provider.createWidget(project, credentials, config)
            val field = widget.getPreferredFocusedComponent() as TextFieldWithAutoCompletion<*>
            field.setDisposedWith(testRootDisposable)
            field.text = "Demo"
            val editor = checkNotNull(field.getEditor(true))
            editor.caretModel.moveToOffset(field.text.length)

            CodeCompletionHandlerBase(CompletionType.BASIC).invokeCompletion(project, editor)

            val lookup = checkNotNull(LookupManager.getActiveLookup(editor))
            val labels = lookup.items.associateBy { item ->
                LookupElementPresentation().also(item::renderElement).itemText
            }
            assertEquals(setOf("Demo / mssql_other", "Demo / orders_demo_ro"), labels.keys)
            lookup.setCurrentItem(labels.getValue("Demo / orders_demo_ro"))
            EditorActionManager.getInstance().getActionHandler(IdeActions.ACTION_CHOOSE_LOOKUP_ITEM)
                .execute(editor, editor.caretModel.currentCaret, DataContext.EMPTY_CONTEXT)
            assertEquals("ttcp_demo", field.text)

            widget.save(config, true)
            assertEquals("ttcp_demo", config.getAdditionalProperty("boundary.targetId"))
            assertEquals("orders_demo_ro", config.getAdditionalProperty("boundary.targetName"))
            assertEquals("p_demo", config.getAdditionalProperty("boundary.scopeId"))
            assertEquals("Demo", config.getAdditionalProperty("boundary.scopeName"))
            assertEquals(CONTROLLER, config.getAdditionalProperty("boundary.controller"))
        }
    }

    fun testSelectingTargetWithoutOpenProjectCreatesGlobalDataSource() {
        val (clients, _) = fakeClients(TARGETS)
        ApplicationManager.getApplication().replaceService(BoundaryClients::class.java, clients, testRootDisposable)
        val picker = onEdt {
            TargetPicker(null, "Boundary Target", "Use selected target").also { it.beforeShowCallback() }
        }

        try {
            val browser = onEdt { picker.createCenterPanel() }
            await { onEdt { browser.targetLabels().size == 2 } }
            onEdt {
                val tree = browser.descendants().filterIsInstance<JTree>().single()
                val root = tree.model.root as DefaultMutableTreeNode
                val leaf = root.depthFirstEnumeration().toList().filterIsInstance<DefaultMutableTreeNode>()
                    .single { it.toString().contains("orders_demo_ro") }
                assertEquals("Example", leaf.parent.parent.toString())
                assertEquals("Demo", leaf.parent.toString())
                tree.selectionPath = TreePath(leaf.path)
                browser.buttons("Use selected target").single().doClick()

                val (target, controller) = checkNotNull(picker.selection)
                val dialog = CreateDataSourceDialog(null, target, controller, DriverProfiles.PRODUCTION)
                try {
                    val global = dialog.form.descendants().filterIsInstance<JCheckBox>()
                        .single { it.text.startsWith("Make global") }
                    assertTrue(global.isSelected)
                    assertFalse(global.isEnabled)
                    assertEquals("Demo / orders_demo_ro", dialog.component<JTextField>("Name").text)
                    val database = dialog.component<JComboBox<*>>("Database name")
                    database.openDropdown()
                    assertTrue(dialog.hasStatus("Open a project to load databases, or enter a database name."))
                    assertTrue(database.isEditable)
                    dialog.doOKAction()

                    val stored = DataSourceStorage.getStorage().ownDataSources
                        .single { it.name == "Demo / orders_demo_ro" }.also(added::add)
                    assertEquals(DataSourceStorageScope.DSSS_APPLICATION, stored.storageScope)
                    assertEquals("boundary", stored.authProviderId)
                    assertEquals("ttcp_demo", stored.getAdditionalProperty("boundary.targetId"))
                    assertEquals("o_example", target.parentScopeId)
                    assertEquals("Demo", stored.getAdditionalProperty("boundary.scopeName"))
                    assertEquals(CONTROLLER, stored.getAdditionalProperty("boundary.controller"))
                    assertFalse(stored.introspectionScope.isEmpty)
                } finally {
                    dialog.disposeIfNeeded()
                }
            }
        } finally {
            onEdt { picker.disposeIfNeeded() }
        }
    }

    fun testNameIsScopeThenTarget() = onEdt {
        withDialog(target(scopeName = "Demo")) { dialog ->
            assertEquals("Demo / orders_demo_ro", dialog.component<JTextField>("Name").text)
        }
        withDialog(target(name = "", scopeName = null)) { dialog ->
            assertEquals("p_demo / ttcp_demo", dialog.component<JTextField>("Name").text)
        }
    }

    fun testDriverFromDefaultPort() = onEdt {
        withDialog(target()) { dialog ->
            val drivers = dialog.component<JComboBox<*>>("Driver")
            val choices = mapOf(
                "sqlserver.ms" to "SQL Server (Microsoft JDBC)",
                "sqlserver.jb" to "SQL Server (JetBrains .NET)",
                "sqlserver.jtds" to "SQL Server (jTDS)",
            )
            assertEquals(choices.values.toSet(), (0 until drivers.itemCount).map { drivers.getItemAt(it).toString() }.toSet())
            val preferred = DbImplUtilCore.guessDatabaseDriver(Dbms.MSSQL)?.id
            assertEquals(choices[preferred] ?: choices.getValue("sqlserver.ms"), drivers.selectedItem.toString())
        }
        withDialog(target(defaultPort = 1444)) { dialog ->
            val drivers = dialog.component<JComboBox<*>>("Driver")
            assertEquals(-1, drivers.selectedIndex)
            assertEquals("SQL Server (Microsoft JDBC)", drivers.getItemAt(0).toString())
        }
    }

    fun testInitialUrl() = onEdt {
        assertEquals("jdbc:sqlserver://orders-demo-ro.boundary.invalid:1444;databaseName=synthetic", create(target(defaultPort = 1444), "synthetic").url)
        assertEquals("jdbc:sqlserver://orders-demo-ro.boundary.invalid:1433;databaseName={synthetic;mode=test}", create(target(defaultPort = null), "synthetic;mode=test").url)
        assertEquals("jdbc:sqlserver://orders-demo-ro.boundary.invalid:1433;databaseName={synthetic=test}", create(database = "synthetic=test").url)
        assertEquals("jdbc:sqlserver://orders-demo-ro.boundary.invalid:1433", create().url)
        withDialog(target()) { dialog ->
            dialog.component<JComboBox<*>>("Driver").selectedIndex = 0
            val database = dialog.component<JComboBox<*>>("Database name")
            database.editor.item = "synthetic}"
            assertSame(database, dialog.doValidate()?.component)
        }
    }

    fun testCreationUsesTheSelectedDriverAndEscapesDatabaseNamesAsOneValue() = onEdt {
        val examples = listOf(
            Triple("sqlserver.jb", null, "Server=orders-demo-ro.boundary.invalid,1433"),
            Triple("sqlserver.jb", "test", "Server=orders-demo-ro.boundary.invalid,1433;Database=test"),
            Triple("sqlserver.jb", "a\"b;Encrypt=False", """Server=orders-demo-ro.boundary.invalid,1433;Database="a""b;Encrypt=False""""),
            Triple("sqlserver.jtds", null, "jdbc:jtds:sqlserver://orders-demo-ro.boundary.invalid:1433"),
            Triple("sqlserver.jtds", "test", "jdbc:jtds:sqlserver://orders-demo-ro.boundary.invalid:1433/test"),
            Triple("sqlserver.jtds", "a/b;ssl=off", "jdbc:jtds:sqlserver://orders-demo-ro.boundary.invalid:1433/[a/b;ssl=off]"),
        )
        for ((id, database, expected) in examples) {
            val selected = DriverProfiles.PRODUCTION.all.single { it.id == id }
            val source = createBoundaryDataSource(project, target(), CONTROLLER, selected, "Synthetic", database, false, false)
            added += source
            assertEquals(id, source.databaseDriver?.id)
            assertEquals(expected, source.url)
            assertEquals("boundary", source.authProviderId)
            assertEquals(LocalDataSource.Storage.NO, source.passwordStorage)
            assertSame(selected, DriverProfiles.PRODUCTION.forConnection(source.driverClass, source.url.orEmpty()))
        }
        withDialog(target()) { dialog ->
            val drivers = dialog.component<JComboBox<*>>("Driver")
            drivers.selectedIndex = (0 until drivers.itemCount).single { drivers.getItemAt(it).toString().contains("jTDS") }
            val name = dialog.component<JComboBox<*>>("Database name")
            name.editor.item = "test];ssl=off"
            assertSame(name, dialog.doValidate()?.component)
        }
    }

    fun testReadOnlyDefaultsOff() = onEdt {
        withDialog(target()) { dialog ->
            assertFalse(dialog.form.descendants().filterIsInstance<JCheckBox>().single { it.text == "Read-only" }.isSelected)
        }
        assertFalse(create().isReadOnly)
        assertTrue(create(readOnly = true).isReadOnly)
    }

    fun testCreatedDataSourceHasBoundaryAuthAndNoPassword() = onEdt {
        for (global in listOf(false, true)) {
            val created = create(global = global)
            val storage = if (global) DataSourceStorage.getStorage() else DataSourceStorage.getProjectStorage(project)
            val stored = storage.ownDataSources.single { it.uniqueId == created.uniqueId }

            assertEquals(
                if (global) DataSourceStorageScope.DSSS_APPLICATION else DataSourceStorageScope.DSSS_PROJECT,
                stored.storageScope,
            )
            assertEquals("sqlserver.ms", stored.databaseDriver?.id)
            assertEquals("boundary", stored.authProviderId)
            assertEquals(CONTROLLER, stored.getAdditionalProperty("boundary.controller"))
            assertEquals("ttcp_demo", stored.getAdditionalProperty("boundary.targetId"))
            assertEquals("p_demo", stored.getAdditionalProperty("boundary.scopeId"))
            assertEquals("Demo", stored.getAdditionalProperty("boundary.scopeName"))
            assertEquals("orders_demo_ro", stored.getAdditionalProperty("boundary.targetName"))
            assertEquals("", stored.username)
            assertEquals(LocalDataSource.Storage.NO, stored.passwordStorage)
            assertNull(credentials.loadPassword(stored))
        }
    }

    fun testUseBoundaryRefusesCredentialsInUrl() = onEdt {
        for (url in listOf("$EXISTING_URL; USERname =SYNTHETIC_USER", "$EXISTING_URL;Password={SYNTHETIC;VALUE}",
            "$EXISTING_URL;UID=SYNTHETIC_USER", "$EXISTING_URL;accessToken=SYNTHETIC_TOKEN",
            "jdbc:sqlserver://SYNTHETIC_USER:SYNTHETIC_PASSWORD@original.example.test")) {
            val original = existing(url)
            val originalAuth = original.authProviderId
            try {
                assertEquals(BoundaryFailure.CredentialsInUrl, useBoundaryFor(original, target(), CONTROLLER))
                assertEquals(url, original.url)
                assertEquals(originalAuth, original.authProviderId)
                assertEquals("SYNTHETIC_USER", original.username)
                assertEquals(LocalDataSource.Storage.MEMORY, original.passwordStorage)
                assertEquals("SYNTHETIC_OLD_PASSWORD", credentials.loadPassword(original)?.toString())
                assertNull(original.getAdditionalProperty("boundary.targetId"))
            } finally {
                credentials.storePassword(original, null)
            }
        }
    }

    fun testConversionRecognizesCredentialsOnlyAtPropertyBoundariesForEachDriver() = onEdt {
        for ((id, url, keys) in listOf(
            Triple("sqlserver.jb", """Server=host;Database="a""b;password=literal"""", listOf("User Id", "UID", "User", "Password", "pWd")),
            Triple("sqlserver.jtds", "jdbc:jtds:sqlserver://host/[db;password=literal]", listOf("user", "Password")),
        )) {
            val driver = checkNotNull(DatabaseDriverManager.getInstance().getDriver(id))
            for (key in keys) {
                val withCredential = if (id == "sqlserver.jb") {
                    "$key='SYNTHETIC;VALUE';Server=host"
                } else "jdbc:jtds:sqlserver://host/test;$key=SYNTHETIC"
                val source = LocalDataSource.fromDriver(driver, withCredential, false)
                val oldAuth = source.authProviderId
                assertEquals(key, BoundaryFailure.CredentialsInUrl, useBoundaryFor(source, target(), CONTROLLER))
                assertEquals(oldAuth, source.authProviderId)
                assertEquals(withCredential, source.url)
            }
            val source = LocalDataSource.fromDriver(driver, url, false)
            source.driverProperties.putAll(mapOf("uSeR iD" to "SYNTHETIC_USER", "PWD" to "SYNTHETIC_PASSWORD", "UID" to "SYNTHETIC"))
            assertNull(useBoundaryFor(source, target(), CONTROLLER))
            assertEquals("boundary", source.authProviderId)
            assertEquals(url, source.url)
            assertTrue(source.driverProperties.values.none { it?.startsWith("SYNTHETIC") == true })
        }
    }

    fun testUseBoundaryKeepsUrlAndIdentity() = onEdt {
        // The credential-like string is part of the database name, not a URL property.
        val url = "$EXISTING_URL;databaseName={synthetic;password=literal}"
        val original = existing(url, LocalDataSource.Storage.PERSIST)
        manager.addDataSource(original)
        added += original
        val id = original.uniqueId
        val originalEntry = original.copy(true)
        val file = myFixture.addFileToProject("existing.sql", "select 1").virtualFile
        val console = JdbcConsole.newConsole(project).fromDataSource(original).forFile(file).build()
        try {
            assertEquals(id, originalEntry.uniqueId)
            assertEquals("SYNTHETIC_OLD_PASSWORD", credentials.loadPassword(originalEntry)?.toString())

            assertNull(useBoundaryFor(original, target(scopeName = "Demo"), CONTROLLER))
            project.service<BoundaryIntrospection>().saveConvertedSource(original)

            val stored = manager.dataSources.single { it.uniqueId == id }
            assertSame(original, stored)
            assertSame(original, console.dataSource)
            assertEquals(url, stored.url)
            assertFalse(stored.introspectionScope.isEmpty)
            assertEquals("", stored.username)
            assertEquals(LocalDataSource.Storage.NO, stored.passwordStorage)
            assertNull(credentials.loadPassword(originalEntry))

            val settings = LocalDataSourceSerialization.serializedSettings(project, stored).toString()
            val reloaded = LocalDataSource()
            LocalDataSourceSerialization.deserialize(project, reloaded, StringReader(settings))
            assertEquals(id, reloaded.uniqueId)
            assertEquals(url, reloaded.url)
            assertEquals(stored.introspectionScope, reloaded.introspectionScope)
            assertEquals("boundary", reloaded.authProviderId)
            assertEquals("ttcp_demo", reloaded.getAdditionalProperty("boundary.targetId"))
            assertEquals("", reloaded.username)
            assertNull(credentials.loadPassword(reloaded))
            assertNull(credentials.loadPassword(originalEntry))
        } finally {
            console.cleanup()
            credentials.storePassword(originalEntry, null)
        }
    }

    fun testUseBoundaryRemovesDriverCredentialsBeforeSaving() = onEdt {
        val original = existing(EXISTING_URL)
        val originalEntry = original.copy(true)
        val settingsToKeep = mapOf("encrypt" to "true")
        original.driverProperties.putAll(settingsToKeep + mapOf(
            "UsEr" to "SYNTHETIC_DRIVER_USER",
            "userName" to "SYNTHETIC_DRIVER_USERNAME",
            "PASSWORD" to "SYNTHETIC_DRIVER_PASSWORD",
            "AccessTOKEN" to "SYNTHETIC_DRIVER_TOKEN",
        ))
        manager.addDataSource(original)
        added += original
        try {
            assertNull(useBoundaryFor(original, target(), CONTROLLER))
            assertEquals(settingsToKeep, original.driverProperties)

            manager.saveDataSource(original)
            val settings = LocalDataSourceSerialization.serializedSettings(project, original).toString()
            val reloaded = LocalDataSource()
            LocalDataSourceSerialization.deserialize(project, reloaded, StringReader(settings))
            assertEquals(settingsToKeep, reloaded.driverProperties)
        } finally {
            credentials.storePassword(originalEntry, null)
        }
    }

    fun testConversionKeepsTheExistingScope() = onEdt {
        val source = existing(EXISTING_URL)
        val selected = TreePatternUtils.parse(Dbms.MSSQL, "synthetic_catalog:synthetic_schema")
        assertFalse(selected.isEmpty)
        source.introspectionScope = selected
        manager.addDataSource(source)
        added += source
        assertNull(useBoundaryFor(source, target(), CONTROLLER))
        project.service<BoundaryIntrospection>().saveConvertedSource(source)
        assertEquals(selected, source.introspectionScope)
    }

    fun testTargetsWithDataSourceAreMarked() {
        onEdt {
            create(target(), global = true)
            create(target(id = "ttcp_other"), controller = "https://other.example.test")
        }
        val (clients, fake) = fakeClients(TARGETS)
        val browser = openBrowser(clients)

        await { onEdt { browser.targetLabels().size == 2 } }
        val labels = onEdt { browser.targetLabels() }
        assertTrue(labels.single { it.contains("orders_demo_ro") }.contains("Data source exists"))
        assertFalse(labels.single { it.contains("mssql_other") }.contains("Data source exists"))
        assertEquals(listOf("version", "targets", "scopes"), fake.invocations().map { it.arguments.first() })
    }

    fun testNoProfileMeansCreateIsNotOffered() {
        val (clients, _) = fakeClients(TARGETS)
        val browser = openBrowser(clients, DriverProfiles(emptyList()))

        await { onEdt { browser.targetLabels().size == 2 } }
        onEdt {
            val tree = browser.descendants().filterIsInstance<JTree>().single()
            val root = tree.model.root as DefaultMutableTreeNode
            val targetNode = root.depthFirstEnumeration().toList().filterIsInstance<DefaultMutableTreeNode>()
                .single { it.toString().contains("orders_demo_ro") }
            tree.selectionPath = TreePath(targetNode.path)
            assertSame(targetNode, tree.lastSelectedPathComponent)
            assertTrue(browser.buttons("Create data source").none { it.isEnabled })
        }
    }

    fun testSignedOutShowsSignIn() {
        val (clients, fake) = fakeClients(TARGETS, "No saved credential found, continuing without")
        val browser = openBrowser(clients)

        await { onEdt { browser.buttons("Sign in").count { it.isEnabled } == 2 } }
        assertTrue(onEdt { browser.targetLabels().isEmpty() })
        assertEquals(listOf("version", "targets"), fake.invocations().map { it.arguments.first() })
    }

    fun testMissingClientShowsChooserAndLinks() {
        val launcher = RecordingLauncher()
        val browser = openBrowser(clients(launcher, executable = false))

        await { onEdt { browser.buttons("Choose the boundary executable…").isNotEmpty() } }
        assertTrue(onEdt {
            val links = browser.descendants().filterIsInstance<HyperlinkLabel>().map { it.text }.toSet()
            links.containsAll(listOf("Install Boundary CLI", "Install Boundary Desktop"))
        })
        assertTrue(launcher.calls.isEmpty())
    }

    fun testRemoteShowsRefusalWithoutLaunch() {
        val launcher = RecordingLauncher()
        val browser = openBrowser(clients(launcher, refusal = BoundaryFailure.UnsupportedEnvironment))

        await { onEdt { browser.descendants().filterIsInstance<JLabel>().any { it.text == BoundaryFailure.UnsupportedEnvironment.message() } } }
        assertTrue(launcher.calls.isEmpty())
        assertFalse(onEdt { browser.buttons("Sign in").any { it.isEnabled } })
    }

    override fun tearDown() {
        try {
            onEdt { added.forEach(manager::removeDataSource) }
        } finally {
            super.tearDown()
        }
    }

    private fun create(
        target: Target = target(scopeName = "Demo"),
        database: String? = null,
        readOnly: Boolean = false,
        global: Boolean = false,
        controller: String = CONTROLLER,
    ) = createBoundaryDataSource(project, target, controller, profile, "Synthetic", database, readOnly, global)
        .also(added::add)

    private fun existing(url: String, storage: LocalDataSource.Storage = LocalDataSource.Storage.MEMORY): LocalDataSource =
        LocalDataSource.create("Original", "com.microsoft.sqlserver.jdbc.SQLServerDriver", url, "SYNTHETIC_USER").also {
            it.databaseDriver = DatabaseDriverManager.getInstance().getDriver("sqlserver.ms")
            it.passwordStorage = storage
            credentials.storePassword(it, OneTimeString("SYNTHETIC_OLD_PASSWORD"))
        }

    private fun withDialog(target: Target, test: (CreateDataSourceDialog) -> Unit) {
        val dialog = CreateDataSourceDialog(project, target, CONTROLLER, DriverProfiles.PRODUCTION)
        try {
            test(dialog)
        } finally {
            dialog.disposeIfNeeded()
        }
    }

    private fun withRecordingDialog(
        failQuery: Boolean = false,
        holdQuery: Boolean = false,
        test: (CreateDataSourceDialog, Path) -> Unit,
    ) {
        // Database Tools starts its driver in the project directory, which a reused light fixture
        // may have removed when the previous test closed.
        Files.createDirectories(Path.of(checkNotNull(project.basePath)))
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { peer ->
            installFake(peer.localPort)
            val recording = Files.createTempFile("boundary-database-picker", ".txt")
            Disposer.register(testRootDisposable) { Files.deleteIfExists(recording) }
            val driverManager = DatabaseDriverManager.getInstance()
            val driverClass = RecordingDriver::class.java.name
            val driver = onEdt {
                (driverManager.getDriver("sqlserver.ms") as DatabaseDriverImpl).copy("Boundary test database picker", false).apply {
                    setArtifacts(emptyList())
                    setDriverClass(driverClass)
                    setAdditionalClasspathElements(SimpleClasspathElementFactory.createElements(System.getProperty("boundary.recording.jar")))
                    driverProperties["recordingFile"] = recording.toString()
                    driverProperties["loginFailures"] = "0"
                    driverProperties["failDatabaseList"] = failQuery.toString()
                    driverProperties["holdDatabaseList"] = holdQuery.toString()
                    driverManager.updateDriver(this)
                }
            }
            try {
                val testProfile = object : DriverProfile by SqlServerProfile(setOf(driverClass)) {
                    override val id = driver.id
                }
                val profiles = DriverProfiles(listOf(testProfile))
                ApplicationManager.getApplication().replaceService(DriverProfiles::class.java, profiles, testRootDisposable)
                val dialog = onEdt {
                    CreateDataSourceDialog(project, target(id = TARGET), "https://test.example.invalid", profiles).also {
                        it.component<JComboBox<*>>("Driver").selectedIndex = 0
                    }
                }
                try {
                    test(dialog, recording)
                } finally {
                    onEdt { dialog.disposeIfNeeded() }
                }
            } finally {
                onEdt { driverManager.removeDriver(driver) }
            }
        }
    }

    private fun JComboBox<*>.openDropdown() {
        // Headless platform tests exercise the same event as clicking the dropdown arrow.
        val event = PopupMenuEvent(this)
        popupMenuListeners.forEach { it.popupMenuWillBecomeVisible(event) }
    }

    private fun CreateDataSourceDialog.hasStatus(message: String) =
        form.descendants().filterIsInstance<JLabel>().any { it.isVisible && it.text == message }

    private inline fun <reified T : Component> CreateDataSourceDialog.component(label: String): T {
        val field = form.descendants().filterIsInstance<JLabel>().single { it.text == "$label:" }.labelFor
        return field as T
    }

    private fun openBrowser(clients: BoundaryClients, profiles: DriverProfiles = DriverProfiles.PRODUCTION) = onEdt {
        TargetBrowserPanel(project, clients, profiles).also {
            Disposer.register(testRootDisposable, it)
            it.refresh()
        }
    }

    private fun TargetBrowserPanel.targetLabels(): List<String> =
        ((descendants().filterIsInstance<JTree>().singleOrNull()?.model?.root as? DefaultMutableTreeNode)
            ?.depthFirstEnumeration()?.toList() ?: emptyList()).map { it.toString() }.filter { it.contains("mssql_") || it.contains("orders_") }

    private fun Container.buttons(text: String) = descendants().filterIsInstance<AbstractButton>()
        .filter { it.text == text && it.isVisible }.toList()

    private fun Container.descendants(): Sequence<Component> = components.asSequence().flatMap {
        sequenceOf(it) + if (it is Container) it.descendants() else emptySequence()
    }

    private fun <T> onEdt(action: () -> T): T {
        var result: Result<T>? = null
        ApplicationManager.getApplication().invokeAndWait { result = runCatching(action) }
        return checkNotNull(result).getOrThrow()
    }

    private fun fakeClients(targets: String, stderr: String = ""): Pair<BoundaryClients, FakeBoundaryScript.Run> {
        val directory = Files.createTempDirectory("boundary-browser-test")
        Disposer.register(testRootDisposable) { directory.toFile().deleteRecursively() }
        val fake = FakeBoundaryScript(CONTROLLER, "SYNTHETIC_UNUSED_TOKEN")
            .respond("version", FakeResponse(stdout = "Version Number: 0.21.3\n"))
            .respond("targets list", FakeResponse(stdout = targets, stderr = stderr))
            .respond("scopes list", FakeResponse(stdout = """{"items":[{"id":"o_example","name":"Example"}]}"""))
            .writeTo(directory)
        val fakeEnvironment = fake.environment()
        val launcher = object : ProcessLauncher {
            override fun start(spec: LaunchSpec): Process {
                assertFalse("CLI launch on EDT", SwingUtilities.isEventDispatchThread())
                return SystemProcessLauncher().start(LaunchSpec(fake.executable() + spec.command.drop(1), spec.environment + fakeEnvironment))
            }
        }
        return clients(launcher, inherited = fakeEnvironment) to fake
    }

    private fun clients(
        launcher: ProcessLauncher,
        executable: Boolean = true,
        refusal: BoundaryFailure? = null,
        inherited: Map<String, String> = emptyMap(),
    ): BoundaryClients {
        val path = Path.of("test tools", "boundary").toAbsolutePath()
        return BoundaryClients(
            settings = { BoundarySettings.State(path.toString(), CONTROLLER) },
            guard = EnvironmentGuard { refusal },
            launcher = launcher,
            inherited = inherited,
            locatorEnvironment = { testLocatorEnvironment(SystemLocatorEnvironment(it), if (executable) setOf(path) else emptySet()) },
            readFile = { null },
        )
    }

    private companion object {
        const val CONTROLLER = "https://controller.example.test"
        const val EXISTING_URL = "jdbc:sqlserver://original.example.test:1433"
        const val TARGETS = """{"items":[
            {"id":"ttcp_demo","type":"tcp","name":"orders_demo_ro","scope_id":"p_demo",
             "scope":{"name":"Demo","parent_scope_id":"o_example"},"attributes":{"default_port":1433}},
            {"id":"ttcp_other","type":"tcp","name":"mssql_other","scope_id":"p_demo",
             "scope":{"name":"Demo","parent_scope_id":"o_example"},"attributes":{"default_port":1433}}
        ]}"""
        const val COMPLETION_TARGETS = """{"items":[
            {"id":"ttcp_demo","type":"tcp","name":"orders_demo_ro","scope_id":"p_demo",
             "scope":{"name":"Demo","parent_scope_id":"o_example"},"authorized_actions":["authorize-session"]},
            {"id":"ttcp_other","type":"tcp","name":"mssql_other","scope_id":"p_demo",
             "scope":{"name":"Demo","parent_scope_id":"o_example"}},
            {"id":"ttcp_denied","type":"tcp","name":"mssql_denied","scope_id":"p_demo","authorized_actions":["read"]},
            {"id":"tssh_other","type":"ssh","name":"synthetic_ssh","scope_id":"p_demo","authorized_actions":["authorize-session"]}
        ]}"""
    }
}
