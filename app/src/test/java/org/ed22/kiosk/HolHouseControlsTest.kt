package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** House tablet controls: hol3 command shapes, policy.tools, local policy strip. */
class HolHouseControlsTest {
    private val now = 1_793_000_000_000L
    private fun holCmd(type: String, extra: JSONObject.() -> Unit = {}) = JSONObject()
        .put("id", now.toString()).put("type", type).put("at", now).put("by", "mgr").apply(extra)

    @Test
    fun hol3PlayWindowAndCloseRunOnExplorerCommandShape() {
        val open = holCmd("playWindow") { put("minutes", 15) }
        val d = RemoteCommands.decide(open, null, now + 1_000, locked = false) { false }
        assertTrue(d.run); assertTrue(d.handled)
        val close = RemoteCommands.decide(holCmd("playWindowClose"), null, now + 1_000, false) { false }
        assertTrue(close.run); assertTrue(close.handled)
        assertTrue(RemoteCommands.decide(open, null, now, locked = true) { false }.let { !it.run && it.handled })
    }

    @Test
    fun hol3SetBrightnessAndSetVolumeRunEvenWhenLocked() {
        val bright = holCmd("setBrightness") { put("level", 0.7) }
        assertEquals(0.7, RemoteControl.brightnessLevel(bright)!!, 1e-9)
        assertTrue(RemoteCommands.decide(bright, null, now, locked = true) { false }.run)
        val vol = holCmd("setVolume") { put("level", 0.5); put("muted", false) }
        val change = RemoteControl.volumeChange(vol)!!
        assertEquals(0.5, change.level!!, 1e-9)
        assertEquals(false, change.muted)
        assertTrue(RemoteCommands.decide(vol, null, now, locked = true) { false }.run)
        val muteOnly = holCmd("setVolume") { put("muted", true) }
        assertTrue(RemoteControl.volumeChange(muteOnly)!!.muted!!)
        assertTrue(RemoteCommands.decide(muteOnly, null, now, locked = true) { false }.run)
    }

    @Test
    fun nonEmptyHouseToolsSurviveAVisitLocalPolicy() {
        val house = JSONObject().put("rev", 300).put("tools", JSONArray().put("hol").put("piano"))
            .put("locked", false).put("hol", JSONObject().put("on", true))
        val family = JSONObject().put("rev", 50).put("tools", JSONArray().put("family-tool"))
            .put("allowedApps", JSONArray())
        val (p, src) = Rules.pickPolicy(house, family, visit = true)
        assertEquals("local", src)
        assertEquals(listOf("hol", "piano"), (0 until p.getJSONArray("tools").length()).map { p.getJSONArray("tools").getString(it) })
        // Empty house tools = no limit; the family list is left alone.
        val open = JSONObject(house.toString()).put("tools", JSONArray())
        val (p2, _) = Rules.pickPolicy(open, family, visit = true)
        assertEquals("family-tool", p2.getJSONArray("tools").getString(0))
        // Family tablets (no visit) keep the previous rev rule and do not copy house tools.
        val (p3, src3) = Rules.pickPolicy(house, family, visit = false)
        assertEquals("doc", src3)
        assertEquals("hol", p3.getJSONArray("tools").getString(0))
    }

    @Test
    fun houseLocalPolicyDropsToolsFamilyKeepsThem() {
        val pushed = JSONObject().put("rev", 1).put("tools", JSONArray().put("piano"))
            .put("locked", true).put("command", JSONObject()).put("hol", JSONObject()).put("dns", JSONObject())
        val house = HolDevicePlan.localPolicy(pushed, holOn = true)
        assertFalse(house.has("tools")); assertFalse(house.has("locked")); assertFalse(house.has("dns"))
        val family = HolDevicePlan.localPolicy(pushed, holOn = false)
        assertEquals("piano", family.getJSONArray("tools").getString(0))
        assertFalse(family.has("locked"))
    }
}
