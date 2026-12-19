package org.ed22.kiosk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Remote setBrightness / setVolume / openUrl parsing, decide() rules, and status fields. */
class RemoteControlTest {
    private val now = 1_793_000_000_000L
    private val none: (String) -> Boolean = { false }

    private fun cmd(type: String, id: Any = now.toString()) = JSONObject().put("id", id).put("type", type)

    @Test
    fun brightnessClampsSafely() {
        assertEquals(0.05, RemoteControl.brightnessLevel(cmd("setBrightness").put("level", 0.0))!!, 1e-9)
        assertEquals(0.05, RemoteControl.brightnessLevel(cmd("setBrightness").put("level", 0.01))!!, 1e-9)
        assertEquals(0.55, RemoteControl.brightnessLevel(cmd("setBrightness").put("level", 0.53))!!, 1e-9)
        assertEquals(1.0, RemoteControl.brightnessLevel(cmd("setBrightness").put("level", 3.0))!!, 1e-9)
        assertEquals(0.4, RemoteControl.brightnessLevel(cmd("setBrightness").put("level", 0.4))!!, 1e-9)
        assertNull(RemoteControl.brightnessLevel(cmd("setBrightness")))
        assertNull(RemoteControl.brightnessLevel(cmd("setBrightness").put("level", "bright")))
    }

    @Test
    fun volumeAcceptsLevelMutedOrBoth() {
        val levelOnly = RemoteControl.volumeChange(cmd("setVolume").put("level", 0.4))!!
        assertEquals(0.4, levelOnly.level!!, 1e-9)
        assertNull(levelOnly.muted)

        val mutedOnly = RemoteControl.volumeChange(cmd("setVolume").put("muted", true))!!
        assertNull(mutedOnly.level)
        assertEquals(true, mutedOnly.muted)

        val both = RemoteControl.volumeChange(cmd("setVolume").put("level", 1.5).put("muted", false))!!
        assertEquals(1.0, both.level!!, 1e-9)
        assertEquals(false, both.muted)

        val low = RemoteControl.volumeChange(cmd("setVolume").put("level", -2))!!
        assertEquals(0.0, low.level!!, 1e-9)

        assertNull(RemoteControl.volumeChange(cmd("setVolume")))
        assertNull(RemoteControl.volumeChange(cmd("setVolume").put("level", "loud")))
        assertNull(RemoteControl.volumeChange(cmd("setVolume").put("muted", "yes")))
    }

    @Test
    fun openUrlRequiresHttpOrHttps() {
        assertEquals("https://us.ed22.org/study", RemoteControl.httpUrl("https://us.ed22.org/study"))
        assertEquals("http://us.ed22.org/mobile", RemoteControl.httpUrl(" http://us.ed22.org/mobile "))
        assertNull(RemoteControl.httpUrl("javascript:alert(1)"))
        assertNull(RemoteControl.httpUrl("file:///android_asset/offline.html"))
        assertNull(RemoteControl.httpUrl("ftp://us.ed22.org/x"))
        assertNull(RemoteControl.httpUrl("https://"))
        assertNull(RemoteControl.httpUrl(""))
        assertNull(RemoteControl.openUrl(cmd("openUrl")))
        assertEquals("https://us.ed22.org/tools", RemoteControl.openUrl(cmd("openUrl").put("url", "https://us.ed22.org/tools")))
    }

    @Test
    fun openUrlDecideValidInvalidStaleAndLocked() {
        val ok = cmd("openUrl").put("url", "https://us.ed22.org/study")
        val d = RemoteCommands.decide(ok, null, now + 1_000, false, none)
        assertTrue(d.run); assertTrue(d.handled)

        val bad = RemoteCommands.decide(cmd("openUrl").put("url", "javascript:alert(1)"), null, now, false, none)
        assertFalse(bad.run); assertTrue(bad.handled)
        assertEquals(RemoteControl.WHY_URL, bad.reason)

        val stale = RemoteCommands.decide(
            cmd("openUrl", (now - 121_000).toString()).put("url", "https://us.ed22.org/study"),
            null, now, false, none,
        )
        assertFalse(stale.run); assertTrue(stale.handled)

        val locked = RemoteCommands.decide(ok, null, now, true, none)
        assertFalse(locked.run); assertTrue(locked.handled)
        assertEquals("device is locked", locked.reason)
    }

    @Test
    fun brightnessAndVolumeRunOnceEvenWhenLocked() {
        val bright = cmd("setBrightness").put("level", 0.3)
        assertTrue(RemoteCommands.decide(bright, null, now, true, none).run)
        assertFalse(RemoteCommands.decide(bright, now.toString(), now, false, none).run)

        val vol = cmd("setVolume", "v1").put("muted", true)
        assertTrue(RemoteCommands.decide(vol, null, now, true, none).run)
    }

    @Test
    fun featuresAndStatusFields() {
        assertTrue("brightness" in RemoteCommands.FEATURES)
        assertTrue("volume" in RemoteCommands.FEATURES)
        assertTrue("openUrl" in RemoteCommands.FEATURES)
        val s = RemoteControl.statusFields(0.55, 0.4, true)
        assertEquals(0.55, s["brightness"] as Double, 1e-9)
        assertEquals(0.4, s["volume"] as Double, 1e-9)
        assertEquals(true, s["muted"])
        val clamped = RemoteControl.statusFields(1.4, -0.2, false)
        assertEquals(1.0, clamped["brightness"] as Double, 1e-9)
        assertEquals(0.0, clamped["volume"] as Double, 1e-9)
        assertEquals(false, clamped["muted"])
    }
}
