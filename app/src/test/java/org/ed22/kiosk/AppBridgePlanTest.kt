package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class AppBridgePlanTest {
    private val cert = "ab".repeat(32)
    private val text = AppBridgePlan.TOOLS.single { it.pkg == "org.ed22.text22" }.copy(certs = setOf(cert))
    private val tools = listOf(text)
    private val today = LocalDate.parse("2026-11-29")

    private fun entry(received: Int, sent: Int, flagged: Int = 0, top: List<Pair<String, Int>> = emptyList()) = JSONObject()
        .put("platform", "android")
        .put("metrics", JSONObject().put("messages", received + sent).put("received", received).put("sent", sent).put("flagged", flagged).put("blocked", 0))
        .put("top", JSONArray().apply { top.forEach { (l, n) -> put(JSONObject().put("label", l).put("n", n)) } })
        .put("messages", JSONArray().put(JSONObject().put("at", "2026-11-29T17:00:00Z").put("direction", "in").put("body", "hi")))

    private fun wire(install: String = "22text-abc", e: JSONObject = entry(2, 1)) =
        JSONObject().put("at", "2026-11-29T17:00:00Z").put("installId", install).put("entry", e).toString()

    private fun check(sid: String? = "k1", date: String? = "2026-11-29", json: String? = wire(), uid: String? = "1Ryan",
                      active: String? = "k1", used: Set<String> = emptySet()) =
        AppBridgePlan.checkDay(text, sid, date, json, uid, active, used, today)

    @Test fun onlyListedAppsSignedWithTheirPinnedCertMayCall() {
        assertEquals(text, AppBridgePlan.callerTool(listOf("org.ed22.text22"), { setOf(cert.uppercase()) }, tools))
        assertNull(AppBridgePlan.callerTool(listOf("org.ed22.text22"), { setOf("00".repeat(32)) }, tools)) // same name, other key
        assertNull(AppBridgePlan.callerTool(listOf("com.evil.app"), { setOf(cert) }, tools))
        assertNull(AppBridgePlan.callerTool(listOf("org.ed22.web22"), { setOf(cert) }, tools))       // 22 Web keeps its own bridge
        assertNull(AppBridgePlan.callerTool(emptyList(), { setOf(cert) }, tools))
        // a tool without a release cert yet is refused, whatever it is signed with
        assertNull(AppBridgePlan.callerTool(listOf("org.ed22.text22"), { setOf(cert) }, listOf(text.copy(certs = emptySet()))))
        assertTrue(AppBridgePlan.pinnedCerts(listOf(text.copy(certs = emptySet()))).isEmpty())
        assertEquals(mapOf("org.ed22.text22" to setOf(cert)), AppBridgePlan.pinnedCerts(tools))
    }

    @Test fun checksStudentDateAndWire() {
        val (d, why) = check(); assertEquals("", why); assertNotNull(d)
        assertEquals("students/k1/team/portfolio/activity/22text:2026-11-29", d!!.path)
        assertEquals("22text-abc", d.installId)
        assertEquals(AppBridgePlan.WHY_NOT_SIGNED_IN, check(uid = null).second)
        assertEquals(AppBridgePlan.WHY_BAD_STUDENT, check(sid = "a/b").second)
        assertEquals(AppBridgePlan.WHY_BAD_DATE, check(date = "2026-12-05").second)
        assertEquals(AppBridgePlan.WHY_BAD_DATE, check(date = "2026-10-01").second)
        assertEquals(AppBridgePlan.WHY_NOT_THIS_CHILD, check(active = "k2").second)
        assertEquals("", check(active = "k2", used = setOf("k1")).second)
        assertEquals(AppBridgePlan.WHY_BAD_DOC, check(json = "nope").second)
        assertEquals(AppBridgePlan.WHY_BAD_DOC, check(json = wire(install = "../x")).second)
        assertEquals(AppBridgePlan.WHY_BAD_DOC, check(json = JSONObject().put("at", "x").put("installId", "a").put("entry", JSONObject()).toString()).second)
        // size is UTF-8 bytes, not characters: 200k emoji = 400k chars but 800k bytes
        val emoji = "\uD83D\uDE00".repeat(200_000)
        assertTrue(emoji.length < AppBridgePlan.MAX_WIRE_BYTES)
        assertEquals(AppBridgePlan.WHY_TOO_LARGE, check(json = wire(e = entry(1, 0).put("note", emoji))).second)
        assertEquals("", check(json = wire(e = entry(1, 0).put("note", "\uD83D\uDE00".repeat(100_000)))).second)
        // no pixels anywhere, for every bridge app
        for (bad in listOf("data:image/png", "DATA:image/jpeg", "blob:https://x/1", "x;base64,AAAA"))
            assertEquals(bad, AppBridgePlan.WHY_PIXELS, check(json = wire(e = entry(1, 0).put("body", "see $bad"))).second)
        assertEquals("", check(json = wire(e = entry(1, 0).put("body", "my data: 5GB left, metadata:ok, base64 is a word"))).second)
        assertEquals(Web22Plan.DENIED, Web22Plan.resultFor(AppBridgePlan.WHY_PIXELS))
        assertEquals(Web22Plan.DENIED, Web22Plan.resultFor(AppBridgePlan.WHY_TOO_LARGE))
        assertEquals(Web22Plan.DENIED, Web22Plan.resultFor(AppBridgePlan.WHY_NOT_THIS_CHILD))
    }

    @Test fun newDocGetsBaseFieldsAndEveryWriteRollsAllInstalls() {
        val d1 = check(json = wire("phoneA", entry(3, 2, flagged = 1, top = listOf("Mom" to 3, "Sam" to 2))))!!.first!!
        val w1 = AppBridgePlan.mergeFields(d1, "1Ryan", null, "AT1", "NOW", "UPD")!!
        assertEquals(1L, w1["v"]); assertEquals("k1", w1["studentId"]); assertEquals("progress", w1["kind"]); assertEquals("22 Text", w1["title"])
        assertEquals("1Ryan", w1["by"]); assertEquals("system", w1["byRole"]); assertEquals("AT1", w1["at"])
        assertEquals("tool:app:org.ed22.text22:2026-11-29", w1["dedupeKey"])
        assertEquals(mapOf("addon" to "22text", "ref" to mapOf("date" to "2026-11-29", "toolId" to "app:org.ed22.text22")), w1["source"])
        assertEquals("3 received · 2 sent · Top: Mom, Sam · 1 picture flagged", w1["summary"])
        assertEquals(5L, (w1["metrics"] as Map<*, *>)["count"])
        val inst = (w1[AppBridgePlan.INSTALLS] as Map<*, *>)["phoneA"] as Map<*, *>
        assertEquals("UPD", inst["updatedAt"])

        // second install, existing doc: no base fields, totals over both installs, `at` keeps the later one
        val stored = LinkedHashMap(w1).apply { put(AppBridgePlan.INSTALLS, mapOf("phoneA" to d1.entry)) }
        val d2 = check(json = wire("phoneB", entry(1, 0, flagged = 1, top = listOf("Sam" to 2))))!!.first!!
        val w2 = AppBridgePlan.mergeFields(d2, "1Ryan", stored, "AT2", "NOW", "UPD", latest = { a, _ -> a })!!
        assertNull(w2["v"]); assertNull(w2["by"]); assertEquals("AT1", w2["at"])
        assertEquals("4 received · 2 sent · Top: Sam, Mom · 2 pictures flagged", w2["summary"]) // Sam 4 > Mom 3
        val m = w2["metrics"] as Map<*, *>
        assertEquals(6L, m["messages"]); assertEquals(6L, m["count"]); assertEquals(0L, m["blocked"])
        assertEquals(setOf("phoneB"), (w2[AppBridgePlan.INSTALLS] as Map<*, *>).keys) // merge writes only this install
    }

    private fun bigEntry(n: Int, body: String) = entry(n, 0).put("messages", JSONArray().apply {
        for (i in 0 until n) put(JSONObject().put("at", "2026-11-29T17:00:00Z").put("logSeq", n - i).put("body", body))
    })

    @Test fun docCapDropsThisInstallsOldestMessagesInsideTheMerge() {
        // 300 messages x ~3 KB = ~900 KB > the 800 KB doc cap (each fits the 700 KB wire separately: built directly here)
        val e = Web22Plan.toMap(bigEntry(300, "\u00e9".repeat(1500)))   // 2-byte chars: 3,000 bytes each
        val day = AppBridgePlan.Day(text, "k1", "p", "2026-11-29", "phoneA", e, 0)
        val fitted = AppBridgePlan.fitEntry(day, null)!!
        val kept = fitted["messages"] as List<*>
        assertTrue(kept.size in 200 until 300)
        assertEquals(true, fitted["messagesTruncated"])
        assertEquals(300L, (kept.first() as Map<*, *>)["logSeq"])                     // newest kept, oldest dropped
        assertEquals((fitted["metrics"] as Map<*, *>)["received"], 300L)              // metrics stay the full count
        assertTrue(AppBridgePlan.jsonBytes(fitted) <= AppBridgePlan.MAX_DOC_BYTES)
        val w = AppBridgePlan.mergeFields(day, "1Ryan", null, "AT", "NOW", "UPD")!!
        assertEquals(kept.size, (((w[AppBridgePlan.INSTALLS] as Map<*, *>)["phoneA"] as Map<*, *>)["messages"] as List<*>).size)
        // a small entry is untouched
        val small = day.copy(entry = Web22Plan.toMap(bigEntry(3, "hi")))
        assertEquals(small.entry, AppBridgePlan.fitEntry(small, null))
        // other installs already fill the doc: this one can't fit at all -> null (provider answers denied too_large)
        val full = mapOf(AppBridgePlan.INSTALLS to mapOf("phoneB" to mapOf("pad" to "x".repeat(AppBridgePlan.MAX_DOC_BYTES))))
        assertNull(AppBridgePlan.fitEntry(small, full))
        assertNull(AppBridgePlan.mergeFields(small, "1Ryan", full, "AT", "NOW", "UPD"))
        // its own previous entry doesn't count against it (it is replaced)
        val own = mapOf(AppBridgePlan.INSTALLS to mapOf("phoneA" to mapOf("pad" to "x".repeat(AppBridgePlan.MAX_DOC_BYTES))))
        assertEquals(small.entry, AppBridgePlan.fitEntry(small, own))
    }

    /** Golden vectors shared with the Ed22-side node test (spec section 3 JS): same doc -> same {summary, metrics}. */
    @Test fun rollMatchesSharedGoldenVectors() {
        val raw = javaClass.classLoader!!.getResource("app-bridge-roll-vectors.json")!!.readText()
        val v = JSONObject(raw)
        val tool = AppBridgePlan.TOOLS.single { it.pkg == v.getString("tool") }
        val cases = v.getJSONArray("cases")
        assertTrue(cases.length() >= 8)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val got = AppBridgePlan.roll(tool, Web22Plan.toMap(c.getJSONObject("doc")))
            val want = Web22Plan.toMap(c.getJSONObject("expect"))
            assertEquals(c.getString("name"), want["summary"], got["summary"])
            assertEquals(c.getString("name"), want["metrics"], got["metrics"])
        }
    }

    @Test fun emptyDayHasNullSummary() {
        val r = AppBridgePlan.roll(text, mapOf(AppBridgePlan.INSTALLS to mapOf("a" to mapOf("metrics" to mapOf("received" to 0)))))
        assertNull(r["summary"]); assertEquals(0L, (r["metrics"] as Map<*, *>)["count"])
        assertEquals("1 received", AppBridgePlan.roll(text, mapOf(AppBridgePlan.INSTALLS to mapOf("a" to mapOf("metrics" to mapOf("received" to 1, "messages" to 1)))))["summary"])
    }
}
