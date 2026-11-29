package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

class Web22PlanTest {
    private val cert = "a6062fd8ae6382738860ee5ebf87262131ed68f18a65efba12a6a5e00a49a93e"
    private val today = LocalDate.parse("2026-11-28")

    private fun doc(sid: String = "k1", date: String = "2026-11-28") = JSONObject()
        .put("v", 1).put("studentId", sid).put("kind", "progress")
        .put("source", JSONObject().put("addon", "22web").put("ref", JSONObject().put("deviceId", "22web-abc")))
        .put("title", "Browsing in 22 Web").put("summary", "3 min · 2 pages")
        .put("metrics", JSONObject().put("minutes", 3).put("pages", 2).put("count", 2))
        .put("at", "2026-11-28T17:02:03Z").put("by", "").put("byRole", "system").put("href", "").put("dedupeKey", "22web:browse:$date")
        .put("web", JSONObject().put("date", date).put("deviceId", "22web-abc").put("platform", "android")
            .put("activeSeconds", 190).put("pageViews", 2).put("blocked", 0)
            .put("sites", JSONArray().put(JSONObject().put("host", "khanacademy.org").put("category", "education").put("minutes", 3).put("visits", 2)))
            .put("visits", JSONArray().put(JSONObject().put("at", "2026-11-28T17:02:03Z").put("url", "https://khanacademy.org/").put("title", "").put("host", "khanacademy.org").put("kind", "visit"))))

    private fun check(sid: String? = "k1", date: String? = "2026-11-28", json: String? = doc().toString(), uid: String? = "1Ryan",
                      active: String? = "k1", used: Set<String> = emptySet()) =
        Web22Plan.checkDay(sid, date, json, uid, active, used, today)

    @Test fun onlySigned22WebMayCall() {
        assertTrue(Web22Plan.callerOk(listOf("org.ed22.web22")) { setOf(cert) })
        assertTrue(Web22Plan.callerOk(listOf("org.ed22.web22")) { setOf(cert.uppercase(), "ff") })
        assertFalse(Web22Plan.callerOk(listOf("org.ed22.web22")) { setOf("00".repeat(32)) }) // same name, other key
        assertFalse(Web22Plan.callerOk(listOf("org.ed22.web22")) { emptySet() })
        assertFalse(Web22Plan.callerOk(listOf("com.evil.app")) { setOf(cert) })
        assertFalse(Web22Plan.callerOk(emptyList()) { setOf(cert) })
    }

    @Test fun validDayIsWrittenToTheChildsActivityAsTheKioskAccount() {
        val (day, why) = check()
        assertEquals("", why)
        assertNotNull(day!!)
        assertEquals("students/k1/team/portfolio/activity/22web:browse:2026-11-28", day.path)
        assertEquals(Instant.parse("2026-11-28T17:02:03Z").toEpochMilli(), day.atMs)
        assertFalse(day.fields.containsKey("at")) // the provider adds it as a Timestamp
        assertEquals("1Ryan", day.fields["by"])
        assertEquals("k1", day.fields["studentId"])
        assertEquals(3L, (day.fields["metrics"] as Map<*, *>)["minutes"])
        val web = day.fields["web"] as Map<*, *>
        assertEquals(190L, web["activeSeconds"])
        assertEquals("https://khanacademy.org/", ((web["visits"] as List<*>)[0] as Map<*, *>)["url"])
        assertEquals("22web", (day.fields["source"] as Map<*, *>)["addon"])
    }

    @Test fun identityFieldsComeFromTheKioskNot22Web() {
        val forged = doc().put("studentId", "someoneElse").put("by", "attacker").put("dedupeKey", "x").put("kind", "award")
            .put("source", JSONObject().put("addon", "other"))
        forged.getJSONObject("web").put("date", "2020-01-01")
        val (day, _) = check(json = forged.toString())
        assertEquals("k1", day!!.fields["studentId"])
        assertEquals("1Ryan", day.fields["by"])
        assertEquals("22web:browse:2026-11-28", day.fields["dedupeKey"])
        assertEquals("progress", day.fields["kind"])
        assertEquals("22web", (day.fields["source"] as Map<*, *>)["addon"])
        assertEquals("2026-11-28", (day.fields["web"] as Map<*, *>)["date"])
    }

    @Test fun onlyTheCurrentChildOrOneUsedThatDay() {
        assertEquals(Web22Plan.WHY_NOT_THIS_CHILD, check(sid = "k2").second)
        assertEquals(Web22Plan.WHY_NOT_THIS_CHILD, check(active = null).second) // parent mode, k1 not counted that day
        assertEquals("", check(sid = "k2", used = setOf("k2")).second)          // k2 used the tablet earlier that day
        assertEquals(Web22Plan.DENIED, Web22Plan.resultFor(Web22Plan.WHY_NOT_THIS_CHILD))
    }

    @Test fun badInputIsDeniedAndSignedOutIsRetried() {
        assertEquals(Web22Plan.WHY_NOT_SIGNED_IN, check(uid = null).second)
        assertEquals(Web22Plan.ERROR, Web22Plan.resultFor(Web22Plan.WHY_NOT_SIGNED_IN))
        assertEquals(Web22Plan.WHY_BAD_STUDENT, check(sid = "../profile/x").second)
        assertEquals(Web22Plan.WHY_BAD_STUDENT, check(sid = "").second)
        assertEquals(Web22Plan.WHY_BAD_DATE, check(date = "2026-13-01").second)
        assertEquals(Web22Plan.WHY_BAD_DATE, check(date = "2026-11-01").second)  // older than 15 days
        assertEquals(Web22Plan.WHY_BAD_DATE, check(date = "2026-12-05").second)  // future
        assertEquals(Web22Plan.WHY_BAD_DATE, check(date = null).second)
        assertEquals(Web22Plan.WHY_BAD_DOC, check(json = "not json").second)
        assertEquals(Web22Plan.WHY_BAD_DOC, check(json = doc().apply { remove("web") }.toString()).second)
        assertEquals(Web22Plan.WHY_BAD_DOC, check(json = doc().put("at", "yesterday").toString()).second)
        assertEquals(Web22Plan.WHY_TOO_LARGE, check(json = "x".repeat(Web22Plan.MAX_DOC_CHARS + 1)).second)
        assertNull(check(sid = "k2").first)
    }

    @Test fun filterCheckIsForwardedWithKioskStudentAndDevice() {
        val body = JSONObject().put("schema", "org.ed22.22web.filter-check/1").put("event", JSONObject().put("score", 0.93))
            .put("device", JSONObject().put("deviceId", "22web-abc").put("studentId", JSONObject.NULL).put("app", "22Web").put("platform", "android"))
        val (out, why) = Web22Plan.filterBody(body.toString(), "k1", "dev-doc-9")
        assertEquals("", why)
        val o = JSONObject(out!!)
        assertEquals("k1", o.getJSONObject("device").getString("studentId"))
        assertEquals("dev-doc-9", o.getJSONObject("device").getString("deviceId"))
        assertEquals("22Web", o.getJSONObject("device").getString("app"))   // rest unchanged
        assertEquals(0.93, o.getJSONObject("event").getDouble("score"), 0.0)
        assertTrue(JSONObject(Web22Plan.filterBody(body.toString(), null, "d").first!!).getJSONObject("device").isNull("studentId"))
        assertEquals(Web22Plan.WHY_BAD_DOC, Web22Plan.filterBody(JSONObject().put("schema", "other").toString(), "k1", "d").second)
        assertEquals(Web22Plan.WHY_BAD_DOC, Web22Plan.filterBody("nope", "k1", "d").second)
        assertEquals(Web22Plan.WHY_TOO_LARGE, Web22Plan.filterBody("x".repeat(Web22Plan.MAX_FILTER_CHARS + 1), "k1", "d").second)
        val h = Web22Plan.filterHeaders("JWT", "android-id")
        assertEquals("Bearer JWT", h["Authorization"]); assertEquals("android-id", h["X-Ed22-Device"]); assertEquals("application/json", h["Content-Type"])
        assertEquals("https://us.ed22.org/mobile/filterCheck", Web22Plan.FILTER_URL)
    }
}
