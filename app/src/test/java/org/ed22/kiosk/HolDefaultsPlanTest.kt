package org.ed22.kiosk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** House persistent brightness / volume defaults: parse, ignore mute, command override. */
class HolDefaultsPlanTest {
    private val now = 1_793_000_000_000L

    @Test
    fun absentOrBadValuesLeaveLevelsUnset() {
        val empty = HolDefaultsPlan.parse(null)
        assertNull(empty.brightness); assertNull(empty.volume); assertFalse(empty.any)
        assertEquals(empty, HolDefaultsPlan.parse(JSONObject()))
        assertEquals(empty, HolDefaultsPlan.parse(JSONObject().put("brightness", "bright").put("volume", "loud")))
        assertEquals(empty, HolDefaultsPlan.parse(JSONObject().put("brightness", JSONObject.NULL).put("volume", JSONObject.NULL)))
        assertEquals(empty, HolDefaultsPlan.load(null))
        assertEquals(empty, HolDefaultsPlan.load("not json"))
    }

    @Test
    fun clampsLikeMeAndIgnoresMuted() {
        val d = HolDefaultsPlan.parse(
            JSONObject().put("brightness", 0.01).put("volume", 1.4).put("muted", true),
        )
        assertEquals(0.05, d.brightness!!, 1e-9)
        assertEquals(1.0, d.volume!!, 1e-9)
        assertTrue(d.any)
        assertFalse(d.toJson().has("muted"))
        val mid = HolDefaultsPlan.parse(JSONObject().put("brightness", 0.53).put("volume", -0.2))
        assertEquals(0.55, mid.brightness!!, 1e-9)
        assertEquals(0.0, mid.volume!!, 1e-9)
        assertEquals(d, HolDefaultsPlan.load(d.toJson().toString()))
    }

    @Test
    fun sameSnapshotBrightnessOrVolumeCommandWins() {
        val bright = JSONObject().put("id", now.toString()).put("type", "setBrightness")
            .put("level", 0.4).put("at", now).put("by", "mgr")
        assertTrue(HolDefaultsPlan.commandOverrides(bright, null, now + 1_000, locked = true))
        assertFalse(HolDefaultsPlan.commandOverrides(bright, now.toString(), now + 2_000, locked = false))
        val vol = JSONObject().put("id", now.toString()).put("type", "setVolume")
            .put("level", 0.5).put("muted", false).put("at", now).put("by", "mgr")
        assertTrue(HolDefaultsPlan.commandOverrides(vol, null, now, locked = false))
        val play = JSONObject().put("id", now.toString()).put("type", "playWindow").put("minutes", 15)
        assertFalse(HolDefaultsPlan.commandOverrides(play, null, now, locked = false))
        assertFalse(HolDefaultsPlan.commandOverrides(null, null, now, locked = false))
    }
}
