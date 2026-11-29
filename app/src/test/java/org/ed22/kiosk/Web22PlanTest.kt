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

    @Test fun validDayBecomesThisDevicesVisitsEntry() {
        val (day, why) = check()
        assertEquals("", why)
        assertNotNull(day!!)
        assertEquals("students/k1/team/portfolio/activity/22web:2026-11-28", day.path)
        assertEquals("22web-abc", day.deviceId)
        assertEquals(Instant.parse("2026-11-28T17:02:03Z").toEpochMilli(), day.atMs)
        assertEquals(190L, day.entry["activeSeconds"])
        assertEquals(3L, day.entry["minutes"])
        assertEquals(2L, day.entry["pageViews"])
        assertEquals("https://khanacademy.org/", ((day.entry["pages"] as List<*>)[0] as Map<*, *>)["url"])
        assertEquals("khanacademy.org", ((day.entry["sites"] as List<*>)[0] as Map<*, *>)["host"])
    }

    @Test fun firstWriterCreatesTheDocWithTheContractBaseFields() {
        val day = check().first!!
        val f = Web22Plan.mergeFields(day, "1Ryan", emptySet(), emptyMap(), "AT", "NOW", "UPD")
        assertEquals(listOf("v", "studentId", "kind", "source", "planId", "title", "summary", "metrics", "subject", "tags", "at",
            "by", "byRole", "href", "dedupeKey", "web", "flags", "devices", "updatedOn", "visits"), f.keys.toList())
        assertEquals(1L, f["v"]); assertEquals("k1", f["studentId"]); assertEquals("progress", f["kind"])
        assertEquals(mapOf("addon" to "22web", "ref" to mapOf("date" to "2026-11-28")), f["source"])
        assertNull(f["planId"]); assertNull(f["subject"]); assertNull(f["href"])
        assertEquals("22Web", f["title"]); assertEquals("", f["summary"]); assertEquals(mapOf("count" to 0L), f["metrics"])
        assertEquals(emptyList<Any?>(), f["tags"]); assertEquals("AT", f["at"]); assertEquals("1Ryan", f["by"]); assertEquals("system", f["byRole"])
        assertEquals("22web:2026-11-28", f["dedupeKey"]); assertEquals(emptyMap<String, Any?>(), f["flags"]); assertEquals(emptyMap<String, Any?>(), f["devices"])
        assertEquals("NOW", f["updatedOn"])
        val web = f["web"] as Map<*, *>
        assertEquals("2026-11-28", web["date"]); assertEquals(3L, web["minutes"]); assertEquals(2L, web["pages"])
        val mine = (f["visits"] as Map<*, *>)["22web-abc"] as Map<*, *>
        assertEquals("UPD", mine["updatedAt"]); assertEquals(190L, mine["activeSeconds"])
    }

    @Test fun laterWritesNeverTouchFilterCheckFieldsOrBaseFields() {
        val day = check().first!!
        val existing = setOf("v", "studentId", "kind", "source", "planId", "title", "summary", "metrics", "subject", "tags", "at",
            "by", "byRole", "href", "dedupeKey", "web", "flags", "devices", "updatedOn", "visits")
        val other = mapOf("22web-other" to mapOf<String, Any?>("activeSeconds" to 600L, "pageViews" to 5L, "blocked" to 1L))
        val f = Web22Plan.mergeFields(day, "1Ryan", existing, other, "AT", "NOW", "UPD")
        assertEquals(setOf("visits", "web"), f.keys)                          // only the kiosk's own fields
        assertEquals(setOf("22web-abc"), (f["visits"] as Map<*, *>).keys)     // other devices' entries are not rewritten
        val web = f["web"] as Map<*, *>
        assertEquals(790L, web["activeSeconds"]); assertEquals(13L, web["minutes"]); assertEquals(7L, web["pages"]); assertEquals(1L, web["blocked"])
        // filterCheck created the doc but some base fields are missing: only those are added
        val partial = Web22Plan.mergeFields(day, "1Ryan", setOf("flags", "devices", "summary", "metrics", "studentId"), emptyMap(), "AT", "NOW", "UPD")
        Web22Plan.Doc.NEVER_AFTER_CREATE.forEach { assertFalse(it, partial.containsKey(it)) }
        assertFalse(partial.containsKey("studentId")); assertTrue(partial.containsKey("title")); assertTrue(partial.containsKey("v"))
        // offline: only this device's entry + web.date
        val off = Web22Plan.offlineFields(day, "UPD")
        assertEquals(setOf("visits", "web"), off.keys); assertEquals(mapOf("date" to "2026-11-28"), off["web"])
    }

    @Test fun zoneFallsBackToPhoenix() {
        assertEquals("America/New_York", Web22Plan.zone("America/New_York").id)
        assertEquals("America/Phoenix", Web22Plan.zone(null).id)
        assertEquals("America/Phoenix", Web22Plan.zone("Not/AZone").id)
    }

    @Test fun filterCheckResponses() {
        assertEquals(Web22Plan.OK, Web22Plan.filterResult(200))
        assertEquals(Web22Plan.OK, Web22Plan.filterResult(204))
        assertEquals(Web22Plan.RETRY_AUTH, Web22Plan.filterResult(401))
        assertEquals(Web22Plan.ERROR, Web22Plan.filterResult(429))
        assertEquals(Web22Plan.ERROR, Web22Plan.filterResult(500))
        assertEquals(Web22Plan.ERROR, Web22Plan.filterResult(0))     // network
        assertEquals(Web22Plan.DENIED, Web22Plan.filterResult(400))
        assertEquals(Web22Plan.DENIED, Web22Plan.filterResult(403))
        assertEquals(Web22Plan.DENIED, Web22Plan.filterResult(404))
    }

    @Test fun installedAppsCarryVersions() {
        assertEquals(mapOf("package" to "org.ed22.web22", "label" to "22 Web", "versionCode" to 4L, "versionName" to "1.2.4"),
            InstalledAppPlan.entry("org.ed22.web22", "22 Web", 4L, "1.2.4"))
        assertEquals("", InstalledAppPlan.entry("x.y", "X", -1L, null)["versionName"])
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
        val (out, why) = Web22Plan.filterBody(body.toString(), "k1", "exp_1Ryan_dev9")
        assertEquals("", why)
        val o = JSONObject(out!!)
        assertEquals("k1", o.getJSONObject("device").getString("studentId"))   // missing -> active child
        assertEquals("exp_1Ryan_dev9", o.getJSONObject("device").getString("deviceId"))
        // stamped by 22 Web when the image was seen: kept even if the active child changed since
        body.getJSONObject("device").put("studentId", "k2").put("installId", "i-123")
        val kept = JSONObject(Web22Plan.filterBody(body.toString(), "k1", "exp_1Ryan_dev9").first!!).getJSONObject("device")
        assertEquals("k2", kept.getString("studentId")); assertEquals("i-123", kept.getString("installId"))
        body.getJSONObject("device").put("studentId", JSONObject.NULL)
        assertEquals("22Web", o.getJSONObject("device").getString("app"))   // rest unchanged
        assertEquals(0.93, o.getJSONObject("event").getDouble("score"), 0.0)
        assertTrue(JSONObject(Web22Plan.filterBody(body.toString(), null, "d").first!!).getJSONObject("device").isNull("studentId"))
        assertEquals(Web22Plan.WHY_BAD_DOC, Web22Plan.filterBody(JSONObject().put("schema", "other").toString(), "k1", "d").second)
        assertEquals(Web22Plan.WHY_BAD_DOC, Web22Plan.filterBody("nope", "k1", "d").second)
        assertEquals(Web22Plan.WHY_TOO_LARGE, Web22Plan.filterBody("x".repeat(Web22Plan.MAX_FILTER_CHARS + 1), "k1", "d").second)
        val h = Web22Plan.filterHeaders("JWT", "android-id")
        assertEquals("Bearer JWT", h["Authorization"]); assertEquals("android-id", h["X-Ed22-Device"]); assertEquals("application/json", h["Content-Type"])
        assertEquals("https://us.ed22.org/project/mobile/cloud/filterCheck", Web22Plan.FILTER_URL)
    }
}
