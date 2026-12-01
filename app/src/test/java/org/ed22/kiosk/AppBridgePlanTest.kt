package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun flag(install: String, seq: Int, kind: String = "picture", why: String = "hidden", at: String = "2026-11-29T17:00:00Z") =
        JSONObject().put("msgId", "${install}_$seq").put("at", at).put("kind", kind).put("why", why).put("ref", "private/22text/messages/${install}_$seq")

    private fun entry(received: Int, sent: Int, flagged: Int = 0, install: String = "22text-abc") = JSONObject()
        .put("platform", "android").put("appVersion", "1.0.5")
        .put("metrics", JSONObject().put("messages", received + sent).put("received", received).put("sent", sent).put("flagged", flagged).put("blocked", 0))
        .put("flags", JSONArray().apply { for (i in 1..flagged) put(flag(install, i)) })

    private fun msg(seq: Int, install: String = "22text-abc", sid: String = "k1", date: String = "2026-11-29", text: String = "hi") = JSONObject()
        .put("v", 1).put("studentId", sid).put("date", date).put("at", "2026-11-29T17:00:00Z").put("installId", install).put("logSeq", seq)
        .put("dir", "in").put("contact", JSONObject().put("name", "Mom").put("number", "+15551234567")).put("others", JSONArray())
        .put("text", text).put("textTruncated", false).put("codesRedacted", false).put("status", "received").put("emergency", false)
        .put("attachments", JSONArray())

    private fun wire(install: String = "22text-abc", e: JSONObject = entry(2, 1, install = install), messages: JSONArray? = null) =
        JSONObject().put("at", "2026-11-29T17:00:00Z").put("installId", install).put("entry", e)
            .apply { if (messages != null) put("messages", messages) }.toString()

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

    // --- verifyParentPin: callers trusted by Ed22 signing key only, no per-package entry ---

    private val tvCert = "731057fb90a1b68fd1a59e3ad2851d59d1c8bf8802602d40370ccca43ea34737"

    @Test fun ed22KeyCallersAreTrustedWithoutAListing() {
        // TV Remote is not in TOOLS, yet its Ed22 key is trusted for the key-only method
        assertNull(AppBridgePlan.callerTool(listOf("org.ed22.tvremote"), { setOf(tvCert) }, tools))
        assertTrue(AppBridgePlan.callerTrusted(listOf("org.ed22.tvremote"), { setOf(tvCert) }))
        assertTrue(AppBridgePlan.callerTrusted(listOf("org.ed22.anything.new"), { setOf(tvCert.uppercase()) })) // any package, case-insensitive
        // the real release keys: Little Explorer, 22 Web, 22 Text, TV Remote
        for (c in listOf("20b1728dc8261dc160f421cb4f22ccc618f507689b8c455cdfd87d80152ec549",
            "a6062fd8ae6382738860ee5ebf87262131ed68f18a65efba12a6a5e00a49a93e",
            "1f2cdf9bd14d4e3a0c72521f13d9b4d2d64e7e09aced682987f43b1381474cda", tvCert))
            assertTrue(c, AppBridgePlan.callerTrusted(listOf("x"), { setOf(c) }))
        assertEquals(4, AppBridgePlan.ED22_CERTS.size)
        assertTrue(AppBridgePlan.ED22_CERTS.all { it.matches(Regex("^[0-9a-f]{64}$")) })
        // another key, no key, no packages: not trusted
        assertFalse(AppBridgePlan.callerTrusted(listOf("org.ed22.tvremote"), { setOf("00".repeat(32)) }))
        assertFalse(AppBridgePlan.callerTrusted(listOf("org.ed22.tvremote"), { emptySet() }))
        assertFalse(AppBridgePlan.callerTrusted(emptyList(), { setOf(tvCert) }))
        // a shared uid is trusted when one of its packages is, but each package is looked up by name from the uid, not from the caller
        assertTrue(AppBridgePlan.callerTrusted(listOf("com.other", "org.ed22.tvremote"), { if (it == "org.ed22.tvremote") setOf(tvCert) else emptySet() }))
    }

    @Test fun perMethodRulesStayAndVerifyIsOpenToTrustedCallers() {
        // status / putDay: only listed apps (as before), a trusted-but-unlisted app is refused
        assertTrue(AppBridgePlan.methodAllowed("status", text, trusted = true))
        assertTrue(AppBridgePlan.methodAllowed("putDay", text, trusted = true))
        assertFalse(AppBridgePlan.methodAllowed("status", null, trusted = true))
        assertFalse(AppBridgePlan.methodAllowed("putDay", null, trusted = true))
        // verifyParentPin: any trusted caller, listed or not; never an untrusted one
        assertTrue(AppBridgePlan.methodAllowed("verifyParentPin", null, trusted = true))
        assertTrue(AppBridgePlan.methodAllowed("verifyParentPin", text, trusted = true))
        assertFalse(AppBridgePlan.methodAllowed("verifyParentPin", null, trusted = false))
        assertFalse(AppBridgePlan.methodAllowed("somethingElse", text, trusted = true))
    }

    @Test fun pinAnswerNeverCarriesThePinAndMapsEveryOutcome() {
        val ok = PinStore.Check.OK; val wrong = PinStore.Check.WRONG; val locked = PinStore.Check.LOCKED
        assertEquals(AppBridgePlan.PinAnswer("no_pin"), AppBridgePlan.pinAnswer(false, 0, null))
        assertEquals(AppBridgePlan.PinAnswer("no_pin"), AppBridgePlan.pinAnswer(false, 5000, ok))
        assertEquals(AppBridgePlan.PinAnswer("ok"), AppBridgePlan.pinAnswer(true, 0, ok))
        assertEquals(AppBridgePlan.PinAnswer("wrong"), AppBridgePlan.pinAnswer(true, 0, wrong))
        assertEquals(AppBridgePlan.PinAnswer("wrong"), AppBridgePlan.pinAnswer(true, 0, null))       // nothing usable typed
        assertEquals(AppBridgePlan.PinAnswer("locked", 60_000), AppBridgePlan.pinAnswer(true, 60_000, null))
        assertEquals(AppBridgePlan.PinAnswer("locked", 60_000), AppBridgePlan.pinAnswer(true, 60_000, ok))  // a lockout in force wins, even over a right PIN
        assertEquals(AppBridgePlan.PinAnswer("locked", 7_000), AppBridgePlan.pinAnswer(true, 7_000, locked))
    }

    @Test fun typedPinInput() {
        assertEquals("2468", AppBridgePlan.pinInput("2468"))
        assertNull(AppBridgePlan.pinInput(null))
        assertNull(AppBridgePlan.pinInput(""))
        assertNull(AppBridgePlan.pinInput("1".repeat(AppBridgePlan.MAX_PIN_CHARS + 1)))
        assertEquals("1".repeat(AppBridgePlan.MAX_PIN_CHARS), AppBridgePlan.pinInput("1".repeat(AppBridgePlan.MAX_PIN_CHARS)))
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
        // ...including the message docs
        assertEquals(AppBridgePlan.WHY_PIXELS, check(json = wire(messages = JSONArray().put(msg(1, text = "data:image/png;base64,AA")))).second)
        assertEquals(Web22Plan.DENIED, Web22Plan.resultFor(AppBridgePlan.WHY_PIXELS))
        assertEquals(Web22Plan.DENIED, Web22Plan.resultFor(AppBridgePlan.WHY_TOO_LARGE))
        assertEquals(Web22Plan.DENIED, Web22Plan.resultFor(AppBridgePlan.WHY_NOT_THIS_CHILD))
    }

    @Test fun newDocGetsBaseFieldsAndEveryWriteRollsAllInstalls() {
        val d1 = check(json = wire("phoneA", entry(3, 2, flagged = 1, install = "phoneA")))!!.first!!
        val w1 = AppBridgePlan.mergeFields(d1, "1Ryan", null, "AT1", "NOW", "UPD")!!
        assertEquals(1L, w1["v"]); assertEquals("k1", w1["studentId"]); assertEquals("progress", w1["kind"]); assertEquals("Messages", w1["title"])
        assertEquals("1Ryan", w1["by"]); assertEquals("system", w1["byRole"]); assertEquals("AT1", w1["at"])
        assertEquals("tool:app:org.ed22.text22:2026-11-29", w1["dedupeKey"])
        assertEquals(mapOf("addon" to "22text", "ref" to mapOf("date" to "2026-11-29", "toolId" to "app:org.ed22.text22")), w1["source"])
        assertEquals("3 received · 2 sent · 1 needs review", w1["summary"])
        assertEquals(5L, (w1["metrics"] as Map<*, *>)["count"])
        val inst = (w1[AppBridgePlan.INSTALLS] as Map<*, *>)["phoneA"] as Map<*, *>
        assertEquals("UPD", inst["updatedAt"])

        // second install, existing doc: no base fields, totals over both installs, `at` keeps the later one
        val stored = LinkedHashMap(w1).apply { put(AppBridgePlan.INSTALLS, mapOf("phoneA" to d1.entry)) }
        val d2 = check(json = wire("phoneB", entry(1, 0, flagged = 1, install = "phoneB")))!!.first!!
        val w2 = AppBridgePlan.mergeFields(d2, "1Ryan", stored, "AT2", "NOW", "UPD", latest = { a, _ -> a })!!
        assertNull(w2["v"]); assertNull(w2["by"]); assertEquals("AT1", w2["at"])
        assertEquals("4 received · 2 sent · 2 need review", w2["summary"])
        val m = w2["metrics"] as Map<*, *>
        assertEquals(6L, m["messages"]); assertEquals(6L, m["count"]); assertEquals(0L, m["blocked"])
        assertEquals(setOf("phoneB"), (w2[AppBridgePlan.INSTALLS] as Map<*, *>).keys) // merge writes only this install
    }

    @Test fun dayRowCarriesNoNamesNumbersOrText() {
        val e = entry(2, 1, flagged = 1)
            .put("top", JSONArray().put(JSONObject().put("label", "Mom").put("n", 3)))
            .put("contacts", JSONArray().put(JSONObject().put("address", "+15551234567").put("name", "Mom")))
            .put("messages", JSONArray().put(JSONObject().put("body", "secret")))
        e.getJSONObject("metrics").put("note", "Mom")
        e.getJSONArray("flags").put(JSONObject().put("msgId", "22text-abc_9").put("at", "2026-11-29T18:00:00Z").put("kind", "text")
            .put("why", "emergency").put("ref", "private/22text/messages/22text-abc_9").put("text", "help"))
            .put(flag("other-install", 3))                                       // not this install's message
            .put(flag("22text-abc", 4).put("ref", "team/x"))                     // ref must be the private path
            .put(flag("22text-abc", 5, why = "Mom said hi"))                     // why is a category, never text
            .put(flag("22text-abc", 6, kind = "video"))
        val d = check(json = wire(e = e))!!.first!!
        assertEquals(setOf("platform", "appVersion", "metrics", "flags"), d.entry.keys)
        assertEquals(null, (d.entry["metrics"] as Map<*, *>)["note"])
        val flags = d.entry["flags"] as List<*>
        assertEquals(listOf("22text-abc_9", "22text-abc_1"), flags.map { (it as Map<*, *>)["msgId"] })   // newest first
        assertEquals(setOf("msgId", "at", "kind", "why", "ref"), (flags[0] as Map<*, *>).keys)
        val w = AppBridgePlan.mergeFields(d, "1Ryan", null, "AT", "NOW", "UPD")!!
        val all = JSONObject(w.filterKeys { it != "at" && it != "updatedOn" }).toString()
        for (bad in listOf("Mom", "+1555", "secret", "help")) assertTrue(bad, !all.contains(bad))
        // at most 200 flags kept
        val many = entry(0, 0).put("flags", JSONArray().apply { for (i in 1..250) put(flag("22text-abc", i, at = "2026-11-29T%02d:%02d:00Z".format(i / 60, i % 60))) })
        val kept = check(json = wire(e = many))!!.first!!.entry["flags"] as List<*>
        assertEquals(AppBridgePlan.MAX_FLAGS, kept.size)
        assertEquals("22text-abc_250", (kept.first() as Map<*, *>)["msgId"])
    }

    @Test fun messagesGoToTheCreatedByOnlyPath() {
        val d = check(json = wire(messages = JSONArray().put(msg(7)).put(msg(8).put("extra", "dropped")).put(msg(7, text = "resent"))))!!.first!!
        assertEquals(listOf("22text-abc_7", "22text-abc_8"), d.messages.map { it.id })            // same msgId = one doc
        assertEquals("students/k1/private/22text/messages/22text-abc_7", d.messages[0].path)
        assertEquals("resent", d.messages[0].fields["text"])
        assertNull(d.messages[1].fields["extra"])
        assertEquals("+15551234567", (d.messages[0].fields["contact"] as Map<*, *>)["number"])
        val f = AppBridgePlan.messageFields(text, d.messages[0], "1Ryan", "NOW") { "TS$it" }
        assertEquals("TS${d.messages[0].atMs}", f["at"]); assertEquals("1Ryan", f["by"]); assertEquals("NOW", f["updatedOn"])
        assertEquals(java.time.Instant.parse("2026-11-29T17:00:00Z").toEpochMilli(), d.messages[0].atMs)
        // no messages: nothing to write
        assertTrue(check()!!.first!!.messages.isEmpty())
        // must be this student, day and install, with a whole logSeq
        assertEquals(AppBridgePlan.WHY_BAD_DOC, check(json = wire(messages = JSONArray().put(msg(1, sid = "k2")))).second)
        assertEquals(AppBridgePlan.WHY_BAD_DOC, check(json = wire(messages = JSONArray().put(msg(1, date = "2026-11-28")))).second)
        assertEquals(AppBridgePlan.WHY_BAD_DOC, check(json = wire(messages = JSONArray().put(msg(1, install = "other")))).second)
        assertEquals(AppBridgePlan.WHY_BAD_DOC, check(json = wire(messages = JSONArray().put(msg(1).put("logSeq", 1.5)))).second)
        assertEquals(AppBridgePlan.WHY_BAD_DOC, check(json = wire(messages = JSONArray().put(msg(1).put("at", "x")))).second)
        assertEquals(AppBridgePlan.WHY_BAD_DOC, check(json = wire(messages = JSONArray().put("x"))).second)
        // at most 400 per putDay
        val many = JSONArray().apply { for (i in 1..401) put(msg(i, text = "")) }
        assertEquals(AppBridgePlan.WHY_TOO_LARGE, check(json = wire(messages = many)).second)
        many.remove(0)
        assertEquals(400, check(json = wire(messages = many))!!.first!!.messages.size)
        // an app without a details path can't send any
        val noPath = text.copy(messagesPath = null)
        assertEquals(AppBridgePlan.WHY_BAD_DOC, AppBridgePlan.checkDay(noPath, "k1", "2026-11-29", wire(messages = JSONArray().put(msg(1))), "1Ryan", "k1", emptySet(), today).second)
        assertEquals(Web22Plan.DENIED, Web22Plan.resultFor(AppBridgePlan.WHY_TOO_LARGE))
    }

    @Test fun messageDocsExpire45DaysAfterTheirAt() {
        assertEquals(45L, AppBridgePlan.TOOLS.single { it.pkg == "org.ed22.text22" }.messageTtlDays)
        val m = JSONArray().put(msg(1).put("at", "2026-11-29T17:00:00Z").put("expireAt", "2099-01-01T00:00:00Z"))
            .put(msg(2).put("at", "2026-11-01T23:59:59.500Z"))
        val d = AppBridgePlan.checkDay(text, "k1", "2026-11-29", wire(messages = m), "1Ryan", "k1", emptySet(), today).first!!
        val ts = { ms: Long -> java.time.Instant.ofEpochMilli(ms) }
        val f1 = AppBridgePlan.messageFields(text, d.messages[0], "1Ryan", "NOW", ts)
        assertEquals(java.time.Instant.parse("2027-01-13T17:00:00Z"), f1["expireAt"])        // at + 45 days, not the app's value
        assertEquals(java.time.Instant.parse("2026-11-29T17:00:00Z"), f1["at"])
        val f2 = AppBridgePlan.messageFields(text, d.messages[1], "1Ryan", "NOW", ts)
        assertEquals(java.time.Instant.parse("2026-12-16T23:59:59.500Z"), f2["expireAt"])    // exact to the millisecond
        // a tool without a TTL writes no expireAt (and drops an app-sent one)
        val f3 = AppBridgePlan.messageFields(text.copy(messageTtlDays = null), d.messages[0], "1Ryan", "NOW", ts)
        assertTrue(!f3.containsKey("expireAt"))
        // day rows never get expireAt
        val w = AppBridgePlan.mergeFields(d, "1Ryan", null, "AT", "NOW", "UPD")!!
        assertTrue(!JSONObject(w.filterKeys { it != "at" && it != "updatedOn" }).toString().contains("expireAt"))
    }

    @Test fun docCapIsCheckedOnTheMergedDoc() {
        val small = check()!!.first!!
        assertTrue(AppBridgePlan.docFits(small, null))
        val full = mapOf(AppBridgePlan.INSTALLS to mapOf("phoneB" to mapOf("pad" to "x".repeat(AppBridgePlan.MAX_DOC_BYTES))))
        assertTrue(!AppBridgePlan.docFits(small, full))
        assertNull(AppBridgePlan.mergeFields(small, "1Ryan", full, "AT", "NOW", "UPD"))
        // its own previous entry doesn't count against it (it is replaced)
        val own = mapOf(AppBridgePlan.INSTALLS to mapOf("22text-abc" to mapOf("pad" to "x".repeat(AppBridgePlan.MAX_DOC_BYTES))))
        assertTrue(AppBridgePlan.docFits(small, own))
    }

    /** Golden vectors shared with the Ed22-side node test (spec section 3 JS): same doc -> same {summary, metrics}. */
    @Test fun rollMatchesSharedGoldenVectors() {
        val raw = javaClass.classLoader!!.getResource("app-bridge-roll-vectors.json")!!.readText()
        val v = JSONObject(raw)
        val tool = AppBridgePlan.TOOLS.single { it.pkg == v.getString("tool") }
        val cases = v.getJSONArray("cases")
        assertTrue(cases.length() >= 7)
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
