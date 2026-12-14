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
import java.time.ZonedDateTime

/** "Must finish first" on the tablet: same cases as `kioskState` in Little Explorer's must-finish-first.test.js (SPEC.md §4). */
class RequiresPlanTest {
    private val az = ZoneId.of("America/Phoenix")
    private val now = ZonedDateTime.of(2026, 11, 21, 15, 0, 0, 0, az).toInstant().toEpochMilli() // Saturday
    private val sid = "stu_test_rachel"
    private val day = "2026-11-21"
    private val bed = "plan:planBed01"
    private val math = "tool:workbook:math4"
    private val unused = Rules.Used { _, _, _, _ -> 0.0 }

    private fun rule(vararg req: String) = JSONObject().put("days", JSONArray(listOf(0, 6))).put("minutesPerDay", 60)
        .apply { if (req.isNotEmpty()) put("requires", JSONArray(req.toList())) }
    private fun entry(vararg rules: JSONObject) = JSONObject().put("package", "com.test.ytkids").put("rules", JSONArray(rules.toList()))
    private fun need(vararg unmet: String, sid: String = this.sid, date: String = day) = RequiresPlan.Need(sid, date, unmet.toSet())
    private fun st(e: JSONObject, n: RequiresPlan.Need?, who: String? = sid, used: Rules.Used = unused, strict: Boolean = false, at: Long = now) =
        RequiresPlan.state(e, n, at, az, who, used, strict)

    @Test fun gatedRuleBlocksWithWhyRequires() {
        val s = st(entry(rule(bed, math)), need(bed, math))
        assertFalse(s.allowed); assertEquals("requires", s.why)
        assertEquals("requires", st(entry(rule(bed, math)), need(bed)).why) // one unmet key is enough
    }

    @Test fun metIsAllowedByItsOwnRule() {
        val s = st(entry(rule(bed, math)), need())
        assertTrue(s.allowed); assertEquals("rule", s.why); assertEquals(60.0, s.left, 0.0)
    }

    @Test fun unmetKeyOfAnotherRuleDoesNotGate() = assertTrue(st(entry(rule(bed)), need("plan:other")).allowed)

    @Test fun otherRulesStillAllow() {
        // the gated rule is skipped, the ungated one (a different window) still allows
        val e = entry(rule(bed), JSONObject().put("minutesPerDay", 10))
        val s = st(e, need(bed))
        assertTrue(s.allowed); assertEquals(10.0, s.left, 0.0)
    }

    @Test fun gatedRuleWouldAllowButRestDoNot() {
        val weekday = JSONObject().put("days", JSONArray(listOf(1))).put("minutesPerDay", 10) // not Saturday
        assertEquals("requires", st(entry(rule(bed), weekday), need(bed)).why)
        // the rest did not allow anyway (nothing would): plain rules, not requires
        val n = JSONObject().put("days", JSONArray(listOf(1))).put("requires", JSONArray(listOf(bed)))
        assertEquals("rules", st(entry(n), need(bed)).why)
    }

    @Test fun usedUpRuleIsNotRequires() {
        val s = st(entry(rule(bed)), need(bed), used = Rules.Used { _, _, _, _ -> 60.0 })
        assertFalse(s.allowed); assertEquals("rules", s.why)
    }

    @Test fun parentModeIsNeverGated() {
        assertTrue(st(entry(rule(bed)), need(bed), who = null).allowed)
        assertTrue(st(entry(rule(bed)), need(bed), who = "").allowed)
    }

    @Test fun noNeedAnotherChildOrOldDateChangesNothing() {
        val e = entry(rule(bed))
        assertTrue(st(e, null).allowed)
        assertTrue(st(e, need(bed, sid = "stu_other")).allowed)
        assertTrue(st(e, need(bed, date = "2026-11-20")).allowed)
        assertTrue(st(e, need(bed, date = "2026-11-22")).allowed)
    }

    @Test fun dateIsTodayInTheTabletZone() {
        val late = ZonedDateTime.of(2026, 11, 21, 23, 30, 0, 0, az).toInstant().toEpochMilli() // 06:30 UTC Nov 22
        assertEquals("requires", st(entry(rule(bed)), need(bed), at = late).why)
    }

    @Test fun allowForAWhileStillWins() {
        val e = entry(rule(bed)).put("extraUntil", now + 10 * 60_000)
        val s = st(e, need(bed))
        assertTrue(s.allowed); assertEquals("extra", s.why)
        assertEquals("requires", st(entry(rule(bed)).put("extraUntil", now - 1), need(bed)).why) // expired
    }

    @Test fun everyRuleGatedNeverFallsBackToLegacyUntil() {
        assertFalse(st(entry(rule(bed)).put("until", now + 60_000), need(bed)).allowed)
        assertFalse(st(entry(rule(bed)).put("until", JSONObject.NULL), need(bed), strict = true).allowed)
    }

    @Test fun entriesWithoutRulesAreUntouched() {
        val legacy = JSONObject().put("package", "p").put("until", now + 60_000)
        assertEquals("legacy", st(legacy, need(bed)).why)
        val none = JSONObject().put("package", "p").put("rules", JSONArray())
        assertEquals(Rules.state(none, now, az, sid, unused), st(none, need(bed)))
    }

    @Test fun malformedRequiresIsIgnored() {
        val r = JSONObject().put("minutesPerDay", 5).put("requires", JSONArray(listOf(5, JSONObject(), JSONObject.NULL)))
        assertTrue(st(entry(r), need(bed)).allowed)
        assertTrue(st(entry(JSONObject().put("minutesPerDay", 5).put("requires", bed)), need(bed)).allowed) // a string, not an array
        assertTrue(st(JSONObject().put("rules", JSONArray(listOf("x", 1))).put("until", now + 1), need(bed)).why != "requires")
    }

    @Test fun strictParentMode() {
        assertFalse(st(entry(rule(bed)), need(bed), who = null, strict = true).allowed)
    }

    @Test fun doesNotChangeTheEntry() {
        val e = entry(rule(bed), JSONObject().put("minutesPerDay", 10))
        val before = e.toString()
        st(e, need(bed))
        assertEquals(before, e.toString())
    }

    // --- kiosk.policy.need validation / storage form ---

    private fun v(sid: Any? = "s1", date: Any? = day, unmet: Any? = JSONArray(listOf(bed))) =
        JSONObject().apply { if (sid != null) put("studentId", sid); if (date != null) put("date", date); if (unmet != null) put("unmet", unmet) }
    private fun bad(o: JSONObject?) { try { RequiresPlan.parse(o); fail("should be refused: $o") } catch (_: IllegalArgumentException) {} }

    @Test fun parseValidates() {
        val n = RequiresPlan.parse(v(unmet = JSONArray(listOf(bed, math, bed))))
        assertEquals(RequiresPlan.Need("s1", day, setOf(bed, math)), n)
        assertEquals(emptySet<String>(), RequiresPlan.parse(v(unmet = JSONArray())).unmet)
        bad(null); bad(v(sid = null)); bad(v(sid = " ")); bad(v(sid = 5)); bad(v(date = null)); bad(v(date = "11/21/2026"))
        bad(v(unmet = null)); bad(v(unmet = "plan:x")); bad(v(unmet = JSONArray(listOf(bed, 3)))); bad(v(unmet = JSONArray(listOf(JSONObject.NULL))))
    }

    @Test fun parseLimits() {
        assertEquals(50, RequiresPlan.parse(v(unmet = JSONArray((1..50).map { "plan:$it" }))).unmet.size)
        bad(v(unmet = JSONArray((1..51).map { "plan:$it" })))
        assertEquals(220, RequiresPlan.parse(v(unmet = JSONArray(listOf("k".repeat(220))))).unmet.first().length)
        bad(v(unmet = JSONArray(listOf("k".repeat(221)))))
    }

    @Test fun refusedNeedIsNullNotThrown() {
        assertNull(RequiresPlan.parseOrNull(v(unmet = JSONArray((1..51).map { "plan:$it" }))))
        assertNull(RequiresPlan.parseOrNull(v(unmet = JSONArray(listOf("k".repeat(221))))))
        assertNull(RequiresPlan.parseOrNull(null))
        assertEquals(setOf(bed), RequiresPlan.parseOrNull(v())?.unmet)
    }

    @Test fun storedFormRoundTrips() {
        val n = need(bed, math)
        assertEquals(n, RequiresPlan.load(n.toJson().toString()))
        assertNull(RequiresPlan.load(null)); assertNull(RequiresPlan.load("not json")); assertNull(RequiresPlan.load("{}"))
    }

    @Test fun featureIsListed() = assertTrue("requires" in RemoteCommands.FEATURES)
}
