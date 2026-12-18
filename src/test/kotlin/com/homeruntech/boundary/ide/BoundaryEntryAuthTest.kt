package com.homeruntech.boundary.ide

import com.intellij.database.dataSource.LocalDataSource

class BoundaryEntryAuthTest : DatabaseTest() {
    fun testAuthEditorOffersOnlyTargetHostAndLocalPort() {
        val config = LocalDataSource()
        val params = BoundaryAuthProvider().getAuthParams(config)

        assertEquals(listOf("boundary.targetId", "boundary.hostId", "boundary.localPort"), params.map { it.id })
    }
}
