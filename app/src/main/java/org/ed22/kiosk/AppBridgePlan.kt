package org.ed22.kiosk

import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate

/**
 * Rules for the generic app bridge ([AppBridgeProvider], `content://org.ed22.kiosk.apps`): any Ed22 app listed in
 * [TOOLS] (package + pinned signing cert) has no sign-in of its own; it asks this kiosk who the child is and hands it
 * each day's activity, which the kiosk writes as its signed-in account to
 *
 *   students/{studentId}/team/portfolio/activity/{docPrefix}:{YYYY-MM-DD}     installs.{installId} = the app's entry
 *
 * One doc per child per day per app, the same pattern as the 22 Web day doc (Web22Plan): one transaction (read the
 * whole doc, set with merge); base fields when the doc is new; on every write dedupeKey `tool:app:{pkg}:{date}`,
 * source {addon, ref:{date, toolId:'app:{pkg}'}}, summary + metrics rolled from every install in the doc ([roll]),
 * installs.{installId}, at (latest), updatedOn. Adding an app = one [Tool] entry, no new provider.
 * Pure (no Android) so it can be unit tested. studentId only, never childId.
 */
object AppBridgePlan {
    const val AUTHORITY = "org.ed22.kiosk.apps"

    const val M_STATUS = "status"
    const val M_PUT_DAY = "putDay"

    const val INSTALLS = "installs"
    /** One putDay wire, in UTF-8 bytes (apps cap their entry at ~600 KB). Over = denied too_large, never retried. */
    const val MAX_WIRE_BYTES = 700_000
    /** The whole merged doc, in UTF-8 bytes (Firestore's limit is 1 MiB; same cap as cloud/filterCheck's maxBytes). */
    const val MAX_DOC_BYTES = 800_000
    /** Apps look back 14 days; one day of slack for time zones. */
    const val MAX_AGE_DAYS = 15L

    /** One summary segment: `{n} {singular|plural}` from metrics[key], shown only when not 0. key [TOP] = the top labels. */
    data class Segment(val key: String, val singular: String, val plural: String = singular)
    const val TOP = "top"

    /** One app on the bridge. [certs] empty = not published yet: every call is refused. */
    data class Tool(
        val pkg: String,
        val certs: Set<String>,
        val addon: String,
        val docPrefix: String,
        val title: String,
        /** metrics key copied to metrics.count (what /me's activity list counts). */
        val countKey: String,
        val segments: List<Segment>,
    ) {
        val toolId get() = "app:$pkg"
    }

    /** Apps allowed on the bridge. 22 Web keeps its own provider (Web22Provider) for now. */
    val TOOLS: List<Tool> = listOf(
        Tool(
            pkg = "org.ed22.text22",
            // apex2060/ed22-22text-android release key (alias ed22text)
            certs = setOf("1f2cdf9bd14d4e3a0c72521f13d9b4d2d64e7e09aced682987f43b1381474cda"),
            addon = "22text", docPrefix = "22text", title = "22 Text", countKey = "messages",
            segments = listOf(
                Segment("received", "received"), Segment("sent", "sent"), Segment(TOP, ""),
                Segment("flagged", "picture flagged", "pictures flagged"),
            ),
        ),
    )

    // putDay `result` / `reason` (same strings as the 22 Web bridge)
    const val OK = Web22Plan.OK
    const val DENIED = Web22Plan.DENIED
    const val ERROR = Web22Plan.ERROR
    const val WHY_NOT_SIGNED_IN = Web22Plan.WHY_NOT_SIGNED_IN
    const val WHY_BAD_STUDENT = Web22Plan.WHY_BAD_STUDENT
    const val WHY_BAD_DATE = Web22Plan.WHY_BAD_DATE
    const val WHY_BAD_DOC = Web22Plan.WHY_BAD_DOC
    const val WHY_TOO_LARGE = Web22Plan.WHY_TOO_LARGE
    const val WHY_NOT_THIS_CHILD = Web22Plan.WHY_NOT_THIS_CHILD
    const val WHY_PIXELS = "pixels"

    /**
     * Bridge-wide no-pixels rule (same strings cloud/filterCheck refuses): a wire carrying a data:<type>/ URI, a blob: URL
     * or ;base64, anywhere is denied unread. Apps never send images; they neutralise these strings in user text first.
     */
    val NO_PIXELS = Regex("(?i)data:[a-z0-9.+-]+/|blob:|;base64,")

    private val SID = Regex("^[A-Za-z0-9_-]{1,128}$")
    private val DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val INSTALL = Regex("^[A-Za-z0-9_-]{1,80}$")

    /** The calling app's [Tool] when one of the calling uid's [pkgs] is listed and signed with its pinned cert, else null. */
    fun callerTool(pkgs: List<String>, certsOf: (String) -> Set<String>, tools: List<Tool> = TOOLS): Tool? =
        tools.firstOrNull { t -> t.pkg in pkgs && t.certs.isNotEmpty() && certsOf(t.pkg).any { it.lowercase() in t.certs } }

    /** Pinned release certs per package, for kiosk.install (AppInstallPlan.PINNED_CERTS). */
    fun pinnedCerts(tools: List<Tool> = TOOLS): Map<String, Set<String>> = tools.filter { it.certs.isNotEmpty() }.associate { it.pkg to it.certs }

    fun docId(tool: Tool, date: String) = "${tool.docPrefix}:$date"
    fun path(tool: Tool, studentId: String, date: String) = "students/$studentId/team/portfolio/activity/${docId(tool, date)}"
    fun dedupeKey(tool: Tool, date: String) = "tool:${tool.toolId}:$date"
    fun source(tool: Tool, date: String): Map<String, Any?> =
        linkedMapOf("addon" to tool.addon, "ref" to linkedMapOf("date" to date, "toolId" to tool.toolId))

    /** One install's day from an app: written to installs.{[installId]} = [entry]. */
    data class Day(val tool: Tool, val studentId: String, val path: String, val date: String, val installId: String,
                   val entry: Map<String, Any?>, val atMs: Long)

    /**
     * Checks one putDay. Wire [docJson] = `{at: ISO-8601, installId, entry: {...}}`. [studentId] must be the child using
     * the device now ([activeStudentId]) or one the kiosk counted on that [date] ([usedOnDate]), so an app can't write
     * to another student's record. Returns (day, "") or (null, why).
     */
    fun checkDay(tool: Tool, studentId: String?, date: String?, docJson: String?, uid: String?, activeStudentId: String?,
                 usedOnDate: Set<String>, today: LocalDate): Pair<Day?, String> {
        if (uid.isNullOrEmpty()) return null to WHY_NOT_SIGNED_IN
        val sid = studentId.orEmpty()
        if (!SID.matches(sid)) return null to WHY_BAD_STUDENT
        val d = date.orEmpty()
        val day = if (DATE.matches(d)) runCatching { LocalDate.parse(d) }.getOrNull() else null
        if (day == null || day.isAfter(today.plusDays(1)) || day.isBefore(today.minusDays(MAX_AGE_DAYS))) return null to WHY_BAD_DATE
        if (sid != activeStudentId && sid !in usedOnDate) return null to WHY_NOT_THIS_CHILD
        val raw = docJson.orEmpty()
        if (utf8(raw) > MAX_WIRE_BYTES) return null to WHY_TOO_LARGE
        if (NO_PIXELS.containsMatchIn(raw)) return null to WHY_PIXELS
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null to WHY_BAD_DOC
        val entry = o.optJSONObject("entry") ?: return null to WHY_BAD_DOC
        val install = o.optString("installId")
        if (!INSTALL.matches(install)) return null to WHY_BAD_DOC
        val atMs = runCatching { Instant.parse(o.optString("at")).toEpochMilli() }.getOrNull() ?: return null to WHY_BAD_DOC
        return Day(tool, sid, path(tool, sid, d), d, install, Web22Plan.toMap(entry), atMs) to ""
    }

    /** Base fields for a NEW doc (same shape as the 22 Web day doc, without flags/devices). */
    fun base(tool: Tool, studentId: String, date: String, uid: String, at: Any?): Map<String, Any?> = linkedMapOf(
        "v" to 1L, "studentId" to studentId, "kind" to "progress", "source" to source(tool, date),
        "planId" to null, "title" to tool.title, "subject" to null, "tags" to emptyList<Any?>(), "at" to at, "by" to uid,
        "byRole" to "system", "href" to null, "date" to date,
    )

    /** UTF-8 byte length of [s]. */
    fun utf8(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    /**
     * Estimated stored size in bytes: the UTF-8 length of [v] rendered as JSON (escapes ignored; timestamps and other
     * objects count 32). Used for the [MAX_DOC_BYTES] doc cap, which leaves ~240 KB of margin under Firestore's 1 MiB.
     */
    fun jsonBytes(v: Any?): Long = when (v) {
        null -> 4
        is Boolean -> 5
        is Number -> v.toString().length.toLong()
        is String -> utf8(v) + 2L
        is Map<*, *> -> 2L + v.entries.sumOf { (k, x) -> utf8(k.toString()) + 4L + jsonBytes(x) }
        is List<*> -> 2L + v.sumOf { jsonBytes(it) + 1L }
        else -> 32
    }

    /**
     * Fits this install's entry into the doc: when the merged doc (stored doc with installs.{installId} = entry) is over
     * [MAX_DOC_BYTES], drops this install's OLDEST messages (entry.messages is newest first) and sets messagesTruncated.
     * Metrics stay the app's full counts, so summary and totals stay true. null = it can't fit even with no messages.
     */
    fun fitEntry(day: Day, doc: Map<String, Any?>?): Map<String, Any?>? {
        val others = LinkedHashMap(doc.orEmpty()).apply {
            put(INSTALLS, LinkedHashMap((get(INSTALLS) as? Map<*, *>).orEmpty()).apply { remove(day.installId) })
        }
        // doc size ~ others + key + entry (+ summary/metrics/dedupeKey/source/updatedOn written now: small, allowed for)
        val budget = MAX_DOC_BYTES - jsonBytes(others) - utf8(day.installId) - 2_048
        var size = jsonBytes(day.entry)
        if (size <= budget) return day.entry
        val msgs = (day.entry["messages"] as? List<*>).orEmpty().toMutableList()
        while (size > budget && msgs.isNotEmpty()) size -= jsonBytes(msgs.removeAt(msgs.size - 1)) + 1
        if (size > budget) return null
        return LinkedHashMap(day.entry).apply { put("messages", msgs); put("messagesTruncated", true) }
    }

    private fun num(x: Any?): Double = when (x) { is Number -> x.toDouble(); else -> 0.0 }.let { if (it.isNaN()) 0.0 else it }
    private fun js(d: Double): String = if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e21) d.toLong().toString() else d.toString()
    private fun fs(d: Double): Any = if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e15) d.toLong() else d

    /**
     * {summary, metrics} from the WHOLE doc [e] (every install). metrics = each numeric key of installs.*.metrics summed,
     * plus count = metrics[countKey]. top = installs.*.top [{label: string, n: number}] merged by label, n desc then label
     * (code-unit order), first 3.
     * summary = the tool's segments with a value, joined with " · " (null when nothing), e.g.
     * `12 received · 8 sent · Top: Mom, Sam · 1 picture flagged`.
     */
    fun roll(tool: Tool, e: Map<String, Any?>): Map<String, Any?> {
        val installs = (e[INSTALLS] as? Map<*, *>)?.values.orEmpty().filterIsInstance<Map<*, *>>()
        val sums = LinkedHashMap<String, Double>()
        val top = LinkedHashMap<String, Double>()
        for (i in installs) {
            (i["metrics"] as? Map<*, *>)?.forEach { (k, v) -> if (k is String && v is Number) sums[k] = (sums[k] ?: 0.0) + num(v) }
            (i[TOP] as? List<*>)?.forEach { x ->
                val m = x as? Map<*, *> ?: return@forEach
                    val label = (m["label"] as? String)?.trim().orEmpty()     // contract: label is a non-empty string,
                val n = m["n"] as? Number ?: return@forEach                  // n is a number (others are skipped, as in the JS)
                if (label.isNotEmpty()) top[label] = (top[label] ?: 0.0) + num(n)
            }
        }
        val topLabels = top.entries.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key }).take(3).map { it.key }
        val parts = tool.segments.mapNotNull { s ->
            if (s.key == TOP) (if (topLabels.isEmpty()) null else "Top: ${topLabels.joinToString(", ")}")
            else (sums[s.key] ?: 0.0).takeIf { it != 0.0 }?.let { "${js(it)} ${if (it == 1.0) s.singular else s.plural}" }
        }
        val metrics = LinkedHashMap<String, Any?>()
        sums.forEach { (k, v) -> metrics[k] = fs(v) }
        metrics["count"] = fs(sums[tool.countKey] ?: 0.0)
        return linkedMapOf("summary" to parts.joinToString(" · ").ifEmpty { null }, "metrics" to metrics)
    }

    /**
     * What the kiosk merges (set with merge) inside its transaction, given the doc as read ([doc], null = new):
     * base fields when new; every write dedupeKey, source, installs.{installId} (+ updatedAt), summary + metrics rolled
     * from the doc as it will be after this write, at (the later of stored and new via [latest]), updatedOn.
     * The entry is first fitted to [MAX_DOC_BYTES] ([fitEntry]); null = it can't fit (the caller answers denied too_large).
     */
    fun mergeFields(day: Day, uid: String, doc: Map<String, Any?>?, at: Any?, updatedOn: Any?, updatedAt: Any?,
                    latest: (Any?, Any?) -> Any? = { _, b -> b }): Map<String, Any?>? {
        val entry = fitEntry(day, doc) ?: return null
        @Suppress("NAME_SHADOWING") val day = day.copy(entry = entry)
        val out = LinkedHashMap<String, Any?>()
        if (doc == null) out.putAll(base(day.tool, day.studentId, day.date, uid, at))
        @Suppress("UNCHECKED_CAST")
        val installs = LinkedHashMap((doc?.get(INSTALLS) as? Map<String, Map<String, Any?>>).orEmpty())
        installs[day.installId] = day.entry
        val after = LinkedHashMap(doc.orEmpty()).apply { put(INSTALLS, installs) }
        out["dedupeKey"] = dedupeKey(day.tool, day.date)
        out["source"] = source(day.tool, day.date)
        out.putAll(roll(day.tool, after))
        out[INSTALLS] = mapOf(day.installId to (day.entry + ("updatedAt" to updatedAt)))
        out["at"] = if (doc == null) at else latest(doc["at"], at)
        out["updatedOn"] = updatedOn
        return out
    }
}
