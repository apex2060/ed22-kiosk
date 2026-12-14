package org.ed22.kiosk

import org.json.JSONArray
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MidiPlanTest {
    private fun frames(vararg chunks: IntArray): List<List<Int>> {
        val out = mutableListOf<List<Int>>()
        val f = MidiFramer { out += it.map { b -> b.toInt() and 0xFF } }
        chunks.forEach { c -> f.feed(ByteArray(c.size) { c[it].toByte() }) }
        return out
    }

    @Test fun matchIsCaseInsensitiveRegexAndBlankMatchesAll() {
        assertTrue(MidiPlan.matches("The ONE Smart Piano", "one|piano"))
        assertTrue(MidiPlan.matches("anything", ""))
        assertTrue(MidiPlan.matches(null, null))
        assertFalse(MidiPlan.matches(null, "piano"))
        assertFalse(MidiPlan.matches("Launchkey", "piano"))
        assertTrue(MidiPlan.matches("My [Keys", "[keys")) // invalid regex falls back to plain text
    }

    @Test fun nameIsFirstNonBlank() {
        assertEquals("Prod", MidiPlan.name(null, " ", "Prod", "Maker"))
        assertEquals(null, MidiPlan.name(null, ""))
    }

    @Test fun transportFilter() {
        assertTrue(MidiPlan.allows("any", "usb"))
        assertTrue(MidiPlan.allows("", "bluetooth"))
        assertTrue(MidiPlan.allows(null, "usb"))
        assertTrue(MidiPlan.allows("usb", "usb"))
        assertFalse(MidiPlan.allows("usb", "bluetooth"))
        assertFalse(MidiPlan.allows("bluetooth", "usb"))
        try { MidiPlan.allows("wifi", "usb"); throw AssertionError() } catch (e: IllegalArgumentException) {}
    }

    @Test fun bluetoothPermissionsBySdk() {
        assertArrayEquals(arrayOf("android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT"), MidiPlan.bluetoothPermissions(31))
        assertArrayEquals(arrayOf("android.permission.ACCESS_FINE_LOCATION"), MidiPlan.bluetoothPermissions(30))
    }

    @Test fun bytesValidates() {
        assertArrayEquals(byteArrayOf(0x90.toByte(), 60, 0x7F), MidiPlan.bytes(JSONArray("[144, 60, 127]")))
        listOf("[]", "[256]", "[-1]", "[1.5]", "[\"a\"]").forEach { bad ->
            try { MidiPlan.bytes(JSONArray(bad)); throw AssertionError(bad) } catch (e: IllegalArgumentException) {}
        }
        try { MidiPlan.bytes(null); throw AssertionError() } catch (e: IllegalArgumentException) {}
        try { MidiPlan.bytes(JSONArray(List(4097) { 0 })); throw AssertionError() } catch (e: IllegalArgumentException) {}
    }

    @Test fun framerSplitsChunksAndRunningStatus() {
        assertEquals(
            listOf(listOf(0x90, 60, 100), listOf(0x90, 62, 90), listOf(0x90, 60, 0), listOf(0xC0, 5), listOf(0xA2, 39, 1)),
            frames(intArrayOf(0x90, 60), intArrayOf(100, 62, 90, 60), intArrayOf(0, 0xC0, 5, 0xA2, 39, 1)),
        )
    }

    @Test fun framerJoinsSysexWithRealtimeInside() {
        assertEquals(
            listOf(listOf(0xF8), listOf(0xF0, 0, 0x20, 0x2B, 0x69, 0x40, 0, 0x61, 0x33, 0xF7), listOf(0xB0, 64, 127)),
            frames(intArrayOf(0xF0, 0, 0x20), intArrayOf(0x2B, 0xF8, 0x69, 0x40), intArrayOf(0, 0x61, 0x33, 0xF7, 0xB0, 64, 127)),
        )
    }

    @Test fun framerSystemCommonCancelsRunningStatusAndIgnoresStrays() {
        assertEquals(
            listOf(listOf(0xF6), listOf(0xF1, 3), listOf(0x80, 60, 0)),
            frames(intArrayOf(5, 6, 0xF6, 7, 0xF1, 3, 9, 0x80, 60, 0)),
        )
    }

    @Test fun framerDropsUnfinishedSysexOnNewStatus() {
        assertEquals(listOf(listOf(0x90, 1, 2)), frames(intArrayOf(0xF0, 1, 2, 0x90, 1, 2, 0xF7)))
    }

    @Test fun midiIsAFeature() {
        assertTrue("midi" in RemoteCommands.FEATURES)
    }
}
