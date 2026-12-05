package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.ZoneId

/** CA-12 (Ryan t507u / t508u): the bridge's request v1. */
class BridgeRequestTest {
    private val az = ZoneId.of("America/Phoenix")
    private val now = java.time.ZonedDateTime.of(2026, 12, 4, 15, 0, 0, 0, az).toInstant().toEpochMilli()   // Fri 3:00 PM
    private val tv = "kiosk_p1_dev1"
    private val ed22 = "731057fb90a1b68fd1a59e3ad2851d59d1c8bf8802602d40370ccca43ea34737"

    private fun code(block: () -> Unit): String = try { block(); fail("no Fail"); "" } catch (f: BridgeRequest.Fail) { f.code }

    @Test fun signatureOnly() {
        assertTrue(AppBridgePlan.methodAllowed(BridgeRequest.M_REQUEST, null, trusted = true))
        assertFalse(AppBridgePlan.methodAllowed(BridgeRequest.M_REQUEST, null, trusted = false))
        val certs = mapOf("org.ed22.tvremote" to setOf(ed22.uppercase()), "com.other" to setOf("ab"))
        assertEquals("org.ed22.tvremote", BridgeRequest.callerPackage(listOf("com.other", "org.ed22.tvremote"), { certs[it].orEmpty() }))
        assertNull(BridgeRequest.callerPackage(listOf("com.other"), { certs[it].orEmpty() }))
    }

    @Test fun parse() {
        val r = BridgeRequest.parse(1, "getToolInstance", """{"tool":"app:org.ed22.tvremote"}""", "r1")
        assertEquals("getToolInstance", r.type); assertEquals("app:org.ed22.tvremote", r.params.getString("tool")); assertEquals("r1", r.rid)
        assertEquals(0, BridgeRequest.parse(2, "getCurrentChild", null, null).params.length())     // a newer caller: LE answers v1
        assertEquals(BridgeRequest.E_UNKNOWN_TYPE, code { BridgeRequest.parse(1, "deleteEverything", null, null) })
        assertEquals(BridgeRequest.E_INVALID, code { BridgeRequest.parse(1, "", null, null) })
        assertEquals(BridgeRequest.E_INVALID, code { BridgeRequest.parse(0, "getCurrentChild", null, null) })
        assertEquals(BridgeRequest.E_INVALID, code { BridgeRequest.parse(1, "getCurrentChild", "[1]", null) })
        assertEquals(BridgeRequest.E_INVALID, code { BridgeRequest.parse(1, "getCurrentChild", "{\"a\":\"" + "x".repeat(70_000) + "\"}", null) })
        val ok = BridgeRequest.ok(JSONObject().put("a", 1), "r"); assertEquals(true, ok["ok"]); assertEquals("""{"a":1}""", ok["result"]); assertEquals(1, ok["v"])
        val big = BridgeRequest.ok(JSONObject().put("a", "x".repeat(70_000)), "r"); assertEquals(false, big["ok"]); assertEquals(BridgeRequest.E_ERROR, big["error"])
        val f = BridgeRequest.fail(BridgeRequest.Fail(BridgeRequest.E_NO_CHILD, "no child"), null); assertEquals("no_child", f["error"]); assertEquals("{}", f["result"])
    }

    @Test fun params() {
        assertEquals("app:org.ed22.tvremote", BridgeRequest.toolId(JSONObject(), "org.ed22.tvremote"))
        assertEquals("app:org.ed22.text22", BridgeRequest.toolId(JSONObject().put("tool", "app:org.ed22.text22"), "org.ed22.tvremote"))   // full grant: any tool
        assertEquals(BridgeRequest.E_INVALID, code { BridgeRequest.toolId(JSONObject().put("tool", "../x"), "a.b") })
        assertEquals("k1", BridgeRequest.studentId(JSONObject(), "k1"))
        assertEquals("k2", BridgeRequest.studentId(JSONObject().put("studentId", "k2"), "k1"))
        assertEquals(BridgeRequest.E_NO_CHILD, code { BridgeRequest.studentId(JSONObject(), "") })
        assertEquals(BridgeRequest.E_INVALID, code { BridgeRequest.studentId(JSONObject().put("studentId", "a/b"), "k1") })
        assertEquals("share/library/myItems/$tv", BridgeRequest.target(JSONObject().put("target", "share/library/myItems/$tv")))
        assertEquals(BridgeRequest.E_INVALID, code { BridgeRequest.target(JSONObject().put("target", "students/k1")) })
        assertTrue(BridgeRequest.viaShare("share/library/myItems/$tv")); assertFalse(BridgeRequest.viaShare("share/library/myItems/explorerDevice1"))
        assertEquals("org~ed22~tvremote", BridgeRequest.accessKey("app:org.ed22.tvremote"))
        assertEquals("students/k1/team/portfolio/tools/app:org.ed22.tvremote", BridgeRequest.toolPath("k1", "app:org.ed22.tvremote"))
    }

    private fun tool(slotSec: Long? = null) = JSONObject().put("tv", JSONObject().put("targets", JSONObject().put(tv, JSONObject().put("path", "share/library/myItems/$tv"))))
        .put("usage", JSONObject().put("2026-12-04", JSONObject().put("tablet1", JSONObject().put("seconds", 3000)).apply { if (slotSec != null) put(tv, JSONObject().put("seconds", slotSec)) })
            .put("2026-12-03", JSONObject().put(tv, JSONObject().put("seconds", 9999))))

    @Test fun usedToday() {
        assertEquals(0L, BridgeRequest.usedTodayMs(tool(), "k1", emptyMap(), now, az))                              // tablet time doesn't count (Q3)
        assertEquals(600_000L, BridgeRequest.usedTodayMs(tool(600), "k1", emptyMap(), now, az))
        val st = JSONObject().put("childUsage", JSONObject().put("k1", JSONObject().put("date", "2026-12-04").put("seconds", 900)))
        assertEquals(900_000L, BridgeRequest.usedTodayMs(tool(600), "k1", mapOf(tv to st), now, az))                // the larger of slot / TV doc
        assertEquals(600_000L, BridgeRequest.usedTodayMs(tool(600), "k2", mapOf(tv to st), now, az))
        val old = JSONObject().put("childUsage", JSONObject().put("k1", JSONObject().put("date", "2026-12-03").put("seconds", 900)))
        assertEquals(0L, BridgeRequest.usedTodayMs(tool(), "k1", mapOf(tv to old), now, az))
        val running = JSONObject().put("childSession", JSONObject().put("active", true).put("studentId", "k1").put("startedAt", now - 120_000).put("until", now + 60_000))
        assertEquals(120_000L, BridgeRequest.usedTodayMs(tool(), "k1", mapOf(tv to running), now, az))
        assertEquals(0L, BridgeRequest.usedTodayMs(JSONObject(), "k1", emptyMap(), now, az))
    }

    private fun rules(vararg r: JSONObject) = JSONObject().put("package", "org.ed22.tvremote").put("rules", JSONArray(r.toList()))

    @Test fun access() {
        val none = BridgeRequest.access(null, "org.ed22.tvremote", "k1", 0, now, az)
        assertTrue(none.getBoolean("allowed")); assertTrue(none.isNull("leftMs"))                                  // no rules: no limit (Q1)
        val hour = BridgeRequest.access(rules(JSONObject().put("minutesPerDay", 60)), "org.ed22.tvremote", "k1", 15 * 60_000L, now, az)
        assertTrue(hour.getBoolean("allowed")); assertEquals(45 * 60_000L, hour.getLong("leftMs")); assertEquals(60.0, hour.getDouble("minutesPerDay"), 0.0)
        val used = BridgeRequest.access(rules(JSONObject().put("minutesPerDay", 60)), "org.ed22.tvremote", "k1", 60 * 60_000L, now, az)
        assertFalse(used.getBoolean("allowed")); assertEquals(0L, used.getLong("leftMs"))
        val window = BridgeRequest.access(rules(JSONObject().put("start", "14:00").put("end", "15:20")), "org.ed22.tvremote", "k1", 0, now, az)
        assertTrue(window.getBoolean("allowed")); assertEquals(20 * 60_000L, window.getLong("leftMs"))            // the window ends at 3:20
        val closed = BridgeRequest.access(rules(JSONObject().put("start", "16:00").put("end", "18:00")), "org.ed22.tvremote", "k1", 0, now, az)
        assertFalse(closed.getBoolean("allowed"))
        val off = BridgeRequest.access(JSONObject().put("off", true), "org.ed22.tvremote", "k1", 0, now, az)
        assertFalse(off.getBoolean("allowed")); assertEquals("off", off.getString("why"))
    }

    @Test fun stamp() {
        val p = JSONObject().put("command", JSONObject().put("type", "open").put("package", "com.google.android.youtube.tv").put("limitMs", 999_999_999).put("checkedBy", "tvShare").put("id", "1"))
        val leftMs = JSONObject().put("allowed", true).put("leftMs", 45 * 60_000L)
        val c = BridgeRequest.stamp(p, "org.ed22.tvremote", now, "k1" to "Ana", leftMs)
        assertEquals(now.toString(), c.getString("id")); assertEquals(now, c.getLong("at")); assertEquals("app:org.ed22.tvremote", c.getString("by"))
        assertEquals(45 * 60_000L, c.getLong("limitMs")); assertEquals("k1", c.getString("studentId")); assertEquals("Ana", c.getString("studentName"))
        assertFalse(c.has("checkedBy"))                                                                               // only tvShare stamps that
        val unlimited = BridgeRequest.stamp(p, "org.ed22.tvremote", now, "k1" to "Ana", JSONObject().put("allowed", true).put("leftMs", JSONObject.NULL))
        assertTrue(unlimited.has("limitMs") && unlimited.isNull("limitMs"))
        assertEquals(BridgeRequest.E_LIMIT, code { BridgeRequest.stamp(p, "a.b", now, "k1" to "Ana", JSONObject().put("allowed", false)) })
        val plain = BridgeRequest.stamp(JSONObject().put("command", JSONObject().put("type", "home").put("studentId", "x")), "a.b", now, null, null)
        assertFalse(plain.has("studentId")); assertFalse(plain.has("limitMs")); assertEquals("home", plain.getString("type"))
        assertEquals(BridgeRequest.E_INVALID, code { BridgeRequest.stamp(JSONObject(), "a.b", now, null, null) })
        assertEquals(BridgeRequest.E_INVALID, code { BridgeRequest.stamp(JSONObject().put("command", JSONObject().put("type", "")), "a.b", now, null, null) })
        val body = BridgeRequest.shareBody("share/library/myItems/$tv", c, "jwt")
        assertEquals("tv.write", body.getString("action")); assertEquals("jwt", body.getString("jwt"))
        assertEquals(setOf("id", "type", "package", "limitMs", "studentId", "studentName"), body.getJSONObject("patch").getJSONObject("command").keySet())
    }

    @Test fun resultAndData() {
        val st = JSONObject().put("remote", JSONObject().put("id", "123").put("ok", false).put("why", "TV is in use by Ben")).put("childSession", JSONObject().put("active", true))
        assertEquals("failed", BridgeRequest.commandResult(st, "123").getString("state")); assertEquals("TV is in use by Ben", BridgeRequest.commandResult(st, "123").getString("why"))
        assertEquals("waiting", BridgeRequest.commandResult(st, "124").getString("state"))
        assertEquals("waiting", BridgeRequest.commandResult(null, "1").getString("state"))
        st.getJSONObject("remote").put("ok", true); assertEquals("ok", BridgeRequest.commandResult(st, "123").getString("state"))
        val d = BridgeRequest.toolData(tool(600), now, az)
        assertFalse(d.has("usage")); assertEquals(600, d.getJSONObject("usageToday").getJSONObject(tv).getInt("seconds")); assertTrue(d.has("tv"))
        val j = BridgeRequest.toJson(mapOf("a" to listOf(1, "x", null), "t" to java.util.Date(5))) { if (it is java.util.Date) it.time else it.toString() } as JSONObject
        assertEquals(5L, j.getLong("t")); assertEquals(3, j.getJSONArray("a").length()); assertTrue(j.getJSONArray("a").isNull(2)); assertEquals("x", j.getJSONArray("a").getString(1))
    }

    // ---- AE-21 (Ryan t824u): the remote's keys through the TV doc, and its status ----

    @Test fun remoteCommandsAreStampedAndPlain() {
        for (type in listOf("key", "volume", "media", "home")) {
            val c = BridgeRequest.stamp(JSONObject().put("target", "x").put("studentId", "k1").put("command", JSONObject().put("type", type).put("keys", JSONArray(listOf("DPAD_UP")))), "org.ed22.tvremote", now, null, null)
            assertEquals(type, c.getString("type")); assertEquals(now.toString(), c.getString("id")); assertFalse(c.has("studentId")); assertFalse(c.has("limitMs"))
        }
        val c = BridgeRequest.stamp(JSONObject().put("command", JSONObject().put("type", "key").put("keys", JSONArray(listOf("BACK")))), "org.ed22.tvremote", now, null, null)
        assertEquals("""["BACK"]""", c.getJSONArray("keys").toString())
    }

    @Test fun shareBodyKeepsOnlyWhatTvShareAccepts() {
        fun fields(cmd: JSONObject) = BridgeRequest.shareBody("share/library/myItems/$tv", cmd, "jwt").getJSONObject("patch").getJSONObject("command").keySet()
        val stamp = { o: JSONObject -> o.put("id", now.toString()).put("at", now).put("by", "app:org.ed22.tvremote").put("checkedBy", "x") }
        assertEquals(setOf("id", "type", "keys"), fields(stamp(JSONObject().put("type", "key").put("keys", JSONArray(listOf("DPAD_UP"))))))
        assertEquals(setOf("id", "type", "delta"), fields(stamp(JSONObject().put("type", "volume").put("delta", -1))))
        assertEquals(setOf("id", "type", "mute"), fields(stamp(JSONObject().put("type", "volume").put("mute", true))))
        assertEquals(setOf("id", "type", "level"), fields(stamp(JSONObject().put("type", "volume").put("level", 30))))
        assertEquals(setOf("id", "type", "action"), fields(stamp(JSONObject().put("type", "media").put("action", "toggle"))))
        assertEquals(setOf("id", "type", "text"), fields(stamp(JSONObject().put("type", "text").put("text", "hi"))))
        assertEquals(setOf("id", "type", "on"), fields(stamp(JSONObject().put("type", "screen").put("on", true))))
        assertEquals(setOf("id", "type"), fields(stamp(JSONObject().put("type", "home"))))
        assertEquals(setOf("id", "type"), fields(stamp(JSONObject().put("type", "reboot").put("keys", "x"))))        // unknown to tvShare: nothing extra rides along
        assertEquals(setOf("id", "type", "package", "limitMs", "studentId", "studentName"),
            fields(stamp(JSONObject().put("type", "open").put("package", "a.b").put("limitMs", 5).put("studentId", "k1").put("studentName", "Ana"))))
    }

    @Test fun tvStatusIsAFixedSubset() {
        val status = JSONObject("""{"lastSeen":1796436000000,"volume":40,"volumeFixed":false,"muted":true,"screenOn":true,"appVersion":"0.3.20",
            "window":{"open":true,"until":1796439600000,"apps":["com.google.android.youtube.tv"]},"keyService":{"paired":true,"via":"adb","error":null},
            "nowPlaying":{"state":"playing","title":"Song","artist":"A"},"childSession":{"active":true,"studentId":"k1"},
            "remote":{"id":123,"ok":false,"why":"keys only work while a window is open","at":5},
            "installedApps":[{"package":"x"}],"log":[{"why":"secret"}],"model":"BRAVIA","deviceOwner":true}""")
        val o = BridgeRequest.tvStatus(status, false)
        assertEquals(setOf("stale", "hasStatus", "lastSeen", "volume", "volumeFixed", "muted", "screenOn", "appVersion", "window", "keyService", "nowPlaying", "childSession", "remote"), o.keySet())
        assertEquals(true, o.getJSONObject("window").getBoolean("open")); assertFalse(o.getJSONObject("window").has("apps"))
        assertEquals(setOf("paired"), o.getJSONObject("keyService").keySet()); assertEquals(setOf("state", "title"), o.getJSONObject("nowPlaying").keySet())
        assertEquals("123", o.getJSONObject("remote").getString("id")); assertEquals("keys only work while a window is open", o.getJSONObject("remote").getString("why"))
        assertTrue(o.getBoolean("muted")); assertEquals(40, o.getInt("volume"))
        val none = BridgeRequest.tvStatus(null, true)
        assertEquals(setOf("stale", "hasStatus"), none.keySet()); assertFalse(none.getBoolean("hasStatus")); assertTrue(none.getBoolean("stale"))
        assertTrue(BridgeRequest.parse(1, "getTvStatus", """{"target":"x"}""", null).type == BridgeRequest.GET_TV_STATUS)
        val open = BridgeRequest.tvStatus(JSONObject("""{"window":{"open":false,"until":null}}"""), false)
        assertTrue(open.getJSONObject("window").isNull("until"))
    }
}
