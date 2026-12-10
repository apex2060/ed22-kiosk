package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** The shared screen-time record (SharedTimePlan, same shape as 22 Web Windows sharedtime.js) and the window-correct tool answer. */
class SharedTimeTest {
    private val az = ZoneId.of("America/Phoenix")
    private fun at(h: Int, m: Int = 0, s: Int = 0, d: Int = 9) = ZonedDateTime.of(2026, 12, d, h, m, s, 0, az).toInstant().toEpochMilli()
    private fun minutes(from: Int, n: Int, sec: Long = 60) = JSONObject().apply { for (i in 0 until n) put(SharedTimePlan.slotKey(from + i), sec) }
    private fun docs(devices: JSONObject) = JSONObject().put("2026-12-09", devices)
    private val web = SharedTimePlan.toolKey("org.ed22.web22")

    @Test fun keys() {
        assertEquals("t0930", SharedTimePlan.slotKey(570))
        assertEquals("org~ed22~web22", web)
        assertEquals("students/s1/team/portfolio/screenTime/2026-12-09", SharedTimePlan.path("s1", "2026-12-09"))
        assertEquals(at(9, 30), SharedTimePlan.slotStart(java.time.LocalDate.of(2026, 12, 9), "t0930", az))
    }

    @Test fun spansSplitAtMinutesAndMidnight() {
        val out = HashMap<String, MutableMap<String, Long>>()
        SharedTimePlan.addSpan(out, at(9, 30, 30), at(9, 32, 15), az)
        assertEquals(mapOf("t0930" to 30L, "t0931" to 60L, "t0932" to 15L), SharedTimePlan.seconds(out["2026-12-09"]!!))
        val night = HashMap<String, MutableMap<String, Long>>()
        SharedTimePlan.addSpan(night, at(23, 59), at(0, 1, d = 10), az)
        assertEquals(mapOf("t2359" to 60L), SharedTimePlan.seconds(night["2026-12-09"]!!))
        assertEquals(mapOf("t0000" to 60L), SharedTimePlan.seconds(night["2026-12-10"]!!))
    }

    @Test fun onlyChangedMinutesAreWritten() {
        val now = mapOf("all" to mapOf("t0930" to 60L, "t0931" to 20L))
        assertEquals(now, SharedTimePlan.changed(now, null))
        assertTrue(SharedTimePlan.changed(now, JSONObject().put("all", JSONObject().put("t0930", 60).put("t0931", 20))).isEmpty())
        assertEquals(mapOf("all" to mapOf("t0931" to 45L)),
            SharedTimePlan.changed(mapOf("all" to mapOf("t0930" to 60L, "t0931" to 45L)), JSONObject().put("all", JSONObject().put("t0930", 60).put("t0931", 20))))
    }

    @Test fun othersSkipThisDeviceAndCountTheWindow() {
        val d = docs(JSONObject()
            .put("me", JSONObject().put("use", JSONObject().put("all", minutes(600, 30))))
            .put("win-1", JSONObject().put("use", JSONObject().put("all", minutes(540, 20)).put(web, minutes(900, 10))))
            .put("le-2", JSONObject().put("use", JSONObject().put("all", minutes(610, 5, 30)))))
        assertEquals(22.5, SharedTimePlan.others(d, "me", "all", at(0), at(23), az), 1e-9)
        assertEquals(5.0, SharedTimePlan.others(d, "me", web, at(15, 5), at(16), az), 1e-9)
        assertEquals(0.0, SharedTimePlan.others(d, "me", web, at(8), at(12), az), 1e-9)
        assertEquals(0.0, SharedTimePlan.others(null, "me", "all", 0, Long.MAX_VALUE, az), 1e-9)
    }

    @Test fun ledgerKeepsMinuteSlotsForTwoDays() {
        val l = ScreenTimeLedger()
        l.tick(at(9, 30), az, "k1")
        l.tick(at(9, 31, 30), az, "k1")
        val s = l.slots().getJSONObject("2026-12-09").getJSONObject("k1")
        assertEquals(60.0, s.getDouble("t0930"), 1e-6); assertEquals(30.0, s.getDouble("t0931"), 1e-6)
        l.tick(at(10, d = 11), az, null)
        assertFalse(l.slots().has("2026-12-09"))
        assertEquals(90L, l.statusMap()["2026-12-09"]!!["k1"]) // the day totals are kept as before
    }

    private fun rules(vararg r: JSONObject) = JSONObject().put("package", "org.ed22.web22").put("rules", JSONArray(r.toList()))

    @Test fun ruleWindowsCountTheirOwnMinutes() {
        // 8-12 for 60 min and 3-5 PM for 30 min; 50 min were used this morning, 10 since 3 PM
        val r = rules(JSONObject().put("start", "08:00").put("end", "12:00").put("minutesPerDay", 60), JSONObject().put("start", "15:00").put("end", "17:00").put("minutesPerDay", 30))
        val now = at(16)
        val used = Rules.Used { _, _, from, to -> (if (from <= at(10)) 50.0 else 0.0) + (if (to > at(15)) 10.0 else 0.0) }
        val a = BridgeRequest.access(r, "org.ed22.web22", "k1", 60 * 60_000L, now, az, used)
        assertTrue(a.getBoolean("allowed")); assertEquals(20 * 60_000L, a.getLong("leftMs"))
        assertFalse(BridgeRequest.access(r, "org.ed22.web22", "k1", 60 * 60_000L, now, az).getBoolean("allowed")) // the old day total
    }

    @Test fun noFalseTimeUpAtMidnightOrBetweenBackToBackRules() {
        val none = Rules.Used { _, _, _, _ -> 0.0 }
        // any time, no limit: open past midnight -> no countdown at all
        val any = BridgeRequest.access(rules(JSONObject()), "org.ed22.web22", "k1", 0, at(23, 50), az, none)
        assertTrue(any.getBoolean("allowed")); assertTrue(any.isNull("leftMs"))
        // 1-3 PM then 3-5 PM: the countdown doesn't stop at 3
        val two = rules(JSONObject().put("start", "13:00").put("end", "15:00"), JSONObject().put("start", "15:00").put("end", "17:00"))
        assertTrue(BridgeRequest.access(two, "org.ed22.web22", "k1", 0, at(14, 50), az, none).isNull("leftMs"))
        // a window followed by nothing still stops at its end
        val one = BridgeRequest.access(rules(JSONObject().put("start", "13:00").put("end", "15:00")), "org.ed22.web22", "k1", 0, at(14, 50), az, none)
        assertEquals(10 * 60_000L, one.getLong("leftMs"))
    }
}
