package org.ed22.kiosk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** CA-12 follow-up (Ryan t513u): a tool flagged leTrack:false is not timed by the tablet's own screen time. */
class ToolTrackTest {
    private val az = ZoneId.of("America/Phoenix")
    private val nowZ = ZonedDateTime.of(2026, 12, 4, 15, 0, 0, 0, az)
    private val now = nowZ.toInstant().toEpochMilli()
    private val pkg = "org.ed22.tvremote"

    /** limit 35 min a day; 30 min came from the TV (appTools compiles other slots into `elsewhere`); the tablet's own timer says 10. */
    private fun state(untracked: Boolean): Rules.State {
        val entry = JSONObject("""{"package":"$pkg","rules":[{"minutesPerDay":35}],"elsewhere":{"k1":{"date":"2026-12-04","minutes":30}}}""")
        val tablet = Rules.Used { _, _, _, _ -> 10.0 }
        val store = ToolTrack.with(null, "k1", pkg, tracked = !untracked)
        val used = ToolTrack.wrap(tablet) { p, sid -> ToolTrack.untracked(store, sid, p) }
        return Rules.state(entry, now, az, "k1", used)
    }

    @Test fun limitWithTabletAndTv() {
        val flagged = state(untracked = true)                // flag set: only the TV's 30 count -> allowed, 5 left
        assertTrue(flagged.allowed); assertEquals(5.0, flagged.left, 0.001)
        val plain = state(untracked = false)                 // flag unset: 10 + 30 > 35 -> nothing left, not allowed
        assertFalse(plain.allowed); assertEquals("rules", plain.why)
    }

    @Test fun flagIsPerChildAndPackage() {
        val store = ToolTrack.with(null, "k1", pkg, tracked = false)
        assertTrue(ToolTrack.untracked(store, "k1", pkg))
        assertFalse(ToolTrack.untracked(store, "k2", pkg))                 // another child
        assertFalse(ToolTrack.untracked(store, "k1", "com.other.app"))     // another app
        assertFalse(ToolTrack.untracked(store, null, pkg))                 // parent mode
        assertFalse(ToolTrack.untracked(null, "k1", pkg)); assertFalse(ToolTrack.untracked("{bad", "k1", pkg))
        assertFalse(ToolTrack.untracked(ToolTrack.with(store, "k1", pkg, tracked = true), "k1", pkg))   // flipped back
        assertEquals("{}", ToolTrack.without(store, "k1", listOf(pkg)))
        val used = ToolTrack.wrap(Rules.Used { _, _, _, _ -> 7.0 }) { p, _ -> p == pkg }
        assertEquals(0.0, used.minutes(pkg, "k1", 0, 1), 0.0); assertEquals(7.0, used.minutes("x.y", "k1", 0, 1), 0.0)   // only the flagged app
    }

    @Test fun docFlag() {
        assertTrue(ToolTrack.tracked(null)); assertTrue(ToolTrack.tracked(emptyMap<String, Any>()))
        assertTrue(ToolTrack.tracked(mapOf("leTrack" to true))); assertTrue(ToolTrack.tracked(mapOf("leTrack" to "false")))   // only boolean false
        assertFalse(ToolTrack.tracked(mapOf("leTrack" to false)))
        assertFalse(BridgeRequest.tracked(JSONObject().put("leTrack", false))); assertTrue(BridgeRequest.tracked(JSONObject())); assertTrue(BridgeRequest.tracked(null))
    }

    @Test fun bridgeUsedAndFlagRequest() {
        val tv = "kiosk_p1_dev1"
        val tool = JSONObject().put("tv", JSONObject().put("targets", JSONObject().put(tv, JSONObject())))
            .put("usage", JSONObject().put("2026-12-04", JSONObject().put(tv, JSONObject().put("seconds", 1800))))
        assertEquals(2_400_000L, BridgeRequest.usedTodayMs(tool, "k1", emptyMap(), now, az, tabletMs = 600_000))        // tracked: tablet 10 + TV 30
        assertEquals(1_800_000L, BridgeRequest.usedTodayMs(JSONObject(tool.toString()).put("leTrack", false), "k1", emptyMap(), now, az, tabletMs = 600_000))
        assertEquals(600_000L, BridgeRequest.usedTodayMs(JSONObject(), "k1", emptyMap(), now, az, tabletMs = 600_000))  // no TVs: the tablet only
        val ok = BridgeRequest.flagReq(JSONObject().put("name", "leTrack").put("value", false), pkg, "k1")
        assertEquals(BridgeRequest.FlagReq("app:$pkg", "k1", "leTrack", false), ok)
        assertEquals(ok, BridgeRequest.flagReq(JSONObject().put("name", "leTrack").put("value", false).put("tool", "app:$pkg").put("studentId", "k1"), pkg, "k1"))
        fun code(p: JSONObject, cur: String? = "k1") = try { BridgeRequest.flagReq(p, pkg, cur); "" } catch (f: BridgeRequest.Fail) { f.code }
        fun req(vararg kv: Pair<String, Any>) = JSONObject().also { o -> kv.forEach { o.put(it.first, it.second) } }
        assertEquals(BridgeRequest.E_NOT_ALLOWED, code(req("name" to "leTrack", "value" to false, "tool" to "app:org.ed22.text22")))   // not its own
        assertEquals(BridgeRequest.E_NOT_ALLOWED, code(req("name" to "leTrack", "value" to false, "studentId" to "k2")))                // not the current child
        assertEquals(BridgeRequest.E_NO_CHILD, code(req("name" to "leTrack", "value" to false), cur = ""))
        assertEquals(BridgeRequest.E_INVALID, code(req("name" to "tv", "value" to false)))                  // reserved
        assertEquals(BridgeRequest.E_INVALID, code(req("name" to "usage", "value" to true)))
        assertEquals(BridgeRequest.E_INVALID, code(req("name" to "a.b", "value" to true)))
        assertEquals(BridgeRequest.E_INVALID, code(req("name" to "leTrack", "value" to "false")))           // boolean only
        assertTrue(BridgeRequest.TYPES.contains(BridgeRequest.SET_TOOL_FLAG))
    }
}
