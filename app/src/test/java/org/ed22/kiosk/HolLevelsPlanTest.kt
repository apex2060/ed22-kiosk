package org.ed22.kiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Remembered house brightness / volume: empty cache, clamp, merge one field at a time. */
class HolLevelsPlanTest {
    @Test
    fun nothingSavedLeavesLevelsUnset() {
        val empty = HolLevelsPlan.load(null)
        assertNull(empty.brightness); assertNull(empty.volume); assertFalse(empty.any)
        assertEquals(empty, HolLevelsPlan.load("not json"))
        assertEquals(empty, HolLevelsPlan.load("{}"))
    }

    @Test
    fun remembersEachHouseCommandWithoutTouchingTheOther() {
        val bright = HolLevelsPlan.Levels().withBrightness(0.01)
        assertEquals(0.05, bright.brightness!!, 1e-9)
        assertNull(bright.volume)
        val both = bright.withVolume(1.4)
        assertEquals(0.05, both.brightness!!, 1e-9)
        assertEquals(1.0, both.volume!!, 1e-9)
        assertTrue(both.any)
        assertEquals(both, HolLevelsPlan.load(both.toJson().toString()))
        val mid = HolLevelsPlan.Levels().withBrightness(0.53).withVolume(-0.2)
        assertEquals(0.55, mid.brightness!!, 1e-9)
        assertEquals(0.0, mid.volume!!, 1e-9)
    }
}
