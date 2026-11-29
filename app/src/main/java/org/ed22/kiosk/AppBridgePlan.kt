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
    const val MAX_DOC_CHARS = 900_000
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
            certs = emptySet(), // TODO: SHA-256 of the 22 Text release signing cert, once the key exists
            addon = "22text", docPrefix = "22text", title = "22Text", countKey = "messages",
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
        if (raw.length > MAX_DOC_CHARS) return null to WHY_TOO_LARGE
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

    private fun num(x: Any?): Double = when (x) { is Number -> x.toDouble(); else -> 0.0 }.let { if (it.isNaN()) 0.0 else it }
    private fun js(d: Double): String = if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e21) d.toLong().toString() else d.toString()
    private fun fs(d: Double): Any = if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e15) d.toLong() else d

    /**
     * {summary, metrics} from the WHOLE doc [e] (every install). metrics = each numeric key of installs.*.metrics summed,
     * plus count = metrics[countKey]. top = installs.*.top [{label, n}] merged by label, n desc then label, first 3.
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
                val label = m["label"]?.toString()?.trim().orEmpty()
                if (label.isNotEmpty()) top[label] = (top[label] ?: 0.0) + num(m["n"])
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
     */
    fun mergeFields(day: Day, uid: String, doc: Map<String, Any?>?, at: Any?, updatedOn: Any?, updatedAt: Any?,
                    latest: (Any?, Any?) -> Any? = { _, b -> b }): Map<String, Any?> {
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
