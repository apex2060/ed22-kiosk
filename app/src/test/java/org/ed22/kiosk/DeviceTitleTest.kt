package org.ed22.kiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceTitleTest {
    @Test fun cleanTrimsAndCapsAtEighty() {
        assertEquals("Ethan's Phone", DeviceTitlePlan.clean("  Ethan's Phone  "))
        val ninety = "a".repeat(90)
        assertEquals("a".repeat(80), DeviceTitlePlan.clean(ninety))
        assertEquals(80, DeviceTitlePlan.clean(ninety).length)
        assertEquals("", DeviceTitlePlan.clean(""))
        assertEquals("", DeviceTitlePlan.clean("   "))
        assertEquals("", DeviceTitlePlan.clean(null))
        assertEquals("", DeviceTitlePlan.clean(42))
        assertEquals("", DeviceTitlePlan.clean(mapOf("title" to "nope")))
        // Already at the cap is kept; leading space is trimmed before the cut.
        assertEquals("b".repeat(80), DeviceTitlePlan.clean("  " + "b".repeat(80)))
        assertEquals("Kitchen tablet", DeviceTitlePlan.clean("Kitchen tablet"))
    }

    @Test fun cacheFollowsTheSnapshotAndClearsOnSignOutOrDocChange() {
        val cache = DeviceTitlePlan.Cache()
        assertEquals("", cache.deviceTitle())

        assertEquals("Ethan's Phone", cache.applySnapshot("  Ethan's Phone  "))
        assertEquals("Ethan's Phone", cache.deviceTitle())

        assertEquals("Kitchen tablet", cache.applySnapshot("Kitchen tablet"))
        assertEquals("Kitchen tablet", cache.deviceTitle())

        // A later blank / missing title hides the line.
        cache.applySnapshot("   ")
        assertEquals("", cache.deviceTitle())
        cache.applySnapshot("Back")
        cache.applySnapshot(null)
        assertEquals("", cache.deviceTitle())

        cache.applySnapshot("Ethan's Phone")
        assertEquals("", cache.clear()) // signOut
        assertEquals("", cache.deviceTitle())

        cache.applySnapshot("Ethan's Phone")
        cache.clear() // KEY_DOC change
        assertEquals("", cache.deviceTitle())
    }

    @Test fun getAuthOmitsABlankOrSignedOutTitle() {
        assertEquals("Kitchen tablet", DeviceTitlePlan.forAuth(true, "Kitchen tablet"))
        assertEquals(null, DeviceTitlePlan.forAuth(true, ""))
        assertEquals(null, DeviceTitlePlan.forAuth(true, "   "))
        assertEquals(null, DeviceTitlePlan.forAuth(false, "Kitchen tablet"))
    }

    @Test fun coverPutsANonEmptyTitleAboveTheClockAndHidesABlankOne() {
        assertEquals(22f, DeviceTitlePlan.TEXT_SP)
        assertEquals(12, DeviceTitlePlan.CLOCK_TOP_DP)
        assertEquals(64f, LockScreen.CLOCK_TEXT_SP)
        assertEquals("This device is locked", LockScreen.LOCKED_MESSAGE)

        val shown = DeviceTitlePlan.columnOrder("Ethan's Phone")
        assertEquals("name", shown.first())
        assertEquals(listOf("name", "clock", "date", "battery", "wifi", "message", "sub"), shown)
        assertTrue(DeviceTitlePlan.nameVisible("Ethan's Phone"))

        val hidden = DeviceTitlePlan.columnOrder("")
        assertEquals("clock", hidden.first())
        assertEquals(listOf("clock", "date", "battery", "wifi", "message", "sub"), hidden)
        assertFalse(DeviceTitlePlan.nameVisible(""))
        assertFalse(DeviceTitlePlan.nameVisible(DeviceTitlePlan.clean("   ")))

        val cache = DeviceTitlePlan.Cache()
        cache.applySnapshot("Ethan's Phone")
        assertEquals("name", DeviceTitlePlan.columnOrder(cache.deviceTitle()).first())
        cache.applySnapshot("Kitchen tablet")
        assertEquals("Kitchen tablet", cache.deviceTitle())
        assertEquals("name", DeviceTitlePlan.columnOrder(cache.deviceTitle()).first())
        cache.applySnapshot("")
        assertEquals("clock", DeviceTitlePlan.columnOrder(cache.deviceTitle()).first())
    }
}
