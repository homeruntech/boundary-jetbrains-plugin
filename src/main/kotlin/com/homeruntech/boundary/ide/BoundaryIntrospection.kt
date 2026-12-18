package com.homeruntech.boundary.ide

import com.intellij.database.dataSource.DataSourceSchemaMapping
import com.intellij.database.dataSource.LocalDataSource
import com.intellij.database.dataSource.LocalDataSourceManager
import com.intellij.database.model.ObjectKind
import com.intellij.database.model.ObjectName
import com.intellij.database.util.LoaderContext
import com.intellij.database.util.TreePattern
import com.intellij.database.util.TreePatternUtils
import com.intellij.database.util.performAutoIntrospection
import com.intellij.database.util.performManualIntrospection
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal fun LocalDataSource.setDefaultBoundaryScope(database: String? = null): Boolean {
    if (!introspectionScope.isEmpty) return false
    val catalog = database?.takeUnless(String::isBlank)?.let(ObjectName::quoted)
        ?: DataSourceSchemaMapping.CURRENT_NAMESPACE_NAME
    val schemas = TreePatternUtils.create(null as ObjectName?, ObjectKind.SCHEMA)
    introspectionScope = TreePattern(TreePatternUtils.create(catalog, ObjectKind.DATABASE, schemas))
    return true
}

@Service(Service.Level.PROJECT)
internal class BoundaryIntrospection(private val project: Project, private val scope: CoroutineScope) {
    fun saveConvertedSource(source: LocalDataSource) {
        val manager = LocalDataSourceManager.getInstance(project)
        if (!manager.containsDataSource(source)) return
        val scopeAdded = source.setDefaultBoundaryScope()
        manager.saveDataSource(source)
        if (scopeAdded) request(source)
    }

    fun initializeAfterConnection(source: LocalDataSource, authId: String) {
        if (!source.introspectionScope.isEmpty) return
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || source.authProviderId != authId) return@invokeLater
            val manager = LocalDataSourceManager.getInstance(project)
            // Recheck on the EDT, where the user may already have selected a scope.
            if (manager.containsDataSource(source) && source.setDefaultBoundaryScope()) {
                manager.saveDataSource(source)
                request(source)
            }
        }
    }

    fun request(source: LocalDataSource) {
        scope.launch(Dispatchers.Default) {
            val context = LoaderContext.selectGeneralTask(project, source)
            if (source.isAutoSynchronize) performAutoIntrospection(context, false)
            else performManualIntrospection(context)
        }
    }
}
