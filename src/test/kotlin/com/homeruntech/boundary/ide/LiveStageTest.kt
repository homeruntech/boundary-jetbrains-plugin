package com.homeruntech.boundary.ide

class LiveStageTest : DriverTest() {
    fun testSelectOne() {
        val target = System.getProperty("boundary.live.target")?.takeIf(String::isNotBlank) ?: return
        configure(MICROSOFT, System.getProperty("boundary.live.jar"), target)
        connect().use { ref ->
            val statement = ref.get().remoteConnection.createStatement()
            try {
                val result = statement.executeQuery("select 1")
                try {
                    assertTrue(result.next() && result.getInt(1) == 1)
                } finally {
                    result.close()
                }
            } finally {
                statement.close()
            }
        }
    }
}
