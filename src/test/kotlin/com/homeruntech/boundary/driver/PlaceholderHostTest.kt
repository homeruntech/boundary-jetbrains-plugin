package com.homeruntech.boundary.driver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaceholderHostTest {
    @Test
    fun targetNameBecomesAReadableLabel() {
        assertEquals("orders-demo-ro.boundary.invalid", placeholderHost("orders_demo_ro"))
        assertEquals("orders-db-eu.boundary.invalid", placeholderHost("Orders DB (EU)"))
        assertEquals("a-b.boundary.invalid", placeholderHost("--a__b--"))
    }

    @Test
    fun nothingUsableFallsBackToThePlainPlaceholder() {
        assertEquals(PLACEHOLDER_HOST, placeholderHost(null))
        assertEquals(PLACEHOLDER_HOST, placeholderHost(""))
        assertEquals(PLACEHOLDER_HOST, placeholderHost("ğüşıöç"))
    }

    @Test
    fun labelIsAValidDnsLabelThatNeverResolves() {
        val host = placeholderHost("x".repeat(70) + "_tail")
        val label = host.removeSuffix(".$PLACEHOLDER_HOST")
        assertTrue(label.length <= 63)
        assertTrue(label.matches(Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?")))
        assertTrue(host.endsWith(".invalid"))
    }

    @Test
    fun everyProfileUsesTheGivenHostAndDefaultsToThePlaceholder() {
        for (profile in DriverProfiles.PRODUCTION.all) {
            assertTrue(profile.id, profile.initialUrl(1433, null, "orders.boundary.invalid")!!.contains("orders.boundary.invalid"))
            assertTrue(profile.id, profile.initialUrl(1433, null)!!.contains(PLACEHOLDER_HOST))
        }
    }
}
