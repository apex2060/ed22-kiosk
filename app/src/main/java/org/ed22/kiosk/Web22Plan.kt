package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Rules for the 22 Web bridge ([Web22Provider]): the 22 Web browser (org.ed22.web22) has no sign-in of
 * its own; it asks this kiosk who the child is, hands it each day's browsing activity to write as the
 * signed-in account, and asks for the explorerAuth token that signs ed22.org pages in.
 * Pure (no Android) so it can be unit tested. studentId only.
 */
object Web22Plan {
    const val AUTHORITY = "org.ed22.kiosk.web22"
    const val PKG = "org.ed22.web22"
    /** SHA-256 of the 22 Web release signing certificate (lowercase hex). */
    val CERTS = setOf("a6062fd8ae6382738860ee5ebf87262131ed68f18a65efba12a6a5e00a49a93e")
    const val ADDON = "22web"
    const val MAX_DOC_CHARS = 900_000
    /** 22 Web looks back 14 days; one day of slack for time zones. */
    const val MAX_AGE_DAYS = 15L

    const val M_STATUS = "status"
    const val M_PUT_DAY = "putDay"
    const val M_SITE_TOKEN = "siteToken"
    const val M_FILTER_CHECK = "filterCheck"

    /** 22 Web's image-filter report (metadata only, never pixels), forwarded unchanged except device.studentId / deviceId. */
    const val FILTER_URL = "https://us.ed22.org/project/mobile/cloud/filterCheck"
    const val FILTER_SCHEMA = "org.ed22.22web.filter-check/1"
    const val MAX_FILTER_CHARS = 64_000

    // putDay `result`: ok = written, queued = in Firestore's offline queue, denied = never retry, error = retry later.
    const val OK = "ok"
    const val QUEUED = "queued"
    const val DENIED = "denied"
    const val ERROR = "error"

    // `reason`
    const val WHY_NOT_SIGNED_IN = "not_signed_in"
    const val WHY_BAD_STUDENT = "bad_student"
    const val WHY_BAD_DATE = "bad_date"
    const val WHY_BAD_DOC = "bad_doc"
    const val WHY_TOO_LARGE = "too_large"
    const val WHY_NOT_THIS_CHILD = "not_this_child"

    private val SID = Regex("^[A-Za-z0-9_-]{1,128}$")
    private val DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")

    /** Only 22 Web, signed with its pinned certificate, may call. [pkgs] = packages of the calling uid. */
    fun callerOk(pkgs: List<String>, certsOf: (String) -> Set<String>): Boolean =
        PKG in pkgs && certsOf(PKG).any { it.lowercase() in CERTS }

    /**
     * The per-child-per-day web activity doc (contract from Little Explorer, 2026-11-28), field names in one place.
     *   students/{studentId}/team/portfolio/activity/22web:{YYYY-MM-DD}
     * Whoever writes first (this kiosk or Little Explorer's filterCheck) creates it with the base fields ([base]).
     * filterCheck owns flags, summary, metrics.count and devices. The kiosk only ever writes base fields that are
     * missing (inside a transaction, so nothing is clobbered), its own `visits.{deviceId}`, and web.* totals.
     */
    object Doc {
        const val ID_PREFIX = "22web"                 // doc id: 22web:YYYY-MM-DD (also dedupeKey)
        const val TITLE = "22Web"
        const val VISITS = "visits"                   // kiosk: visits.{deviceId} = one device's browsing that day
        const val WEB = "web"                         // kiosk: web.{date, minutes, pages, blocked, activeSeconds}
        const val FLAGS = "flags"                     // filterCheck only
        const val DEVICES = "devices"                 // filterCheck only
        const val SUMMARY = "summary"                 // filterCheck only (after creation)
        const val METRICS = "metrics"                 // filterCheck only (metrics.count, after creation)
        val NEVER_AFTER_CREATE = setOf(FLAGS, DEVICES, SUMMARY, METRICS)
    }

    /** Phoenix when the tablet's zone id (status.timeZone) is missing or unknown. */
    val FALLBACK_ZONE: ZoneId = ZoneId.of("America/Phoenix")
    fun zone(id: String?): ZoneId = runCatching { ZoneId.of(id!!) }.getOrDefault(FALLBACK_ZONE)

    fun docId(date: String) = "${Doc.ID_PREFIX}:$date"
    fun path(studentId: String, date: String) = "students/$studentId/team/portfolio/activity/${docId(date)}"

    /** One device's day from 22 Web: written to visits.{[deviceId]} = [entry]. */
    data class Day(val studentId: String, val path: String, val date: String, val deviceId: String,
                   val entry: Map<String, Any?>, val atMs: Long)

    private val DEVICE_KEY = Regex("^[A-Za-z0-9_-]{1,80}$")

    fun minutes(sec: Double): Long = when { sec <= 0 -> 0L; sec < 60 -> 1L; else -> Math.round(sec / 60) }

    /**
     * Checks one day from 22 Web (22 Web sends its activity-v1 day; only web.* is used). [studentId] must be the
     * child using the tablet now ([activeStudentId]) or one the kiosk counted on that [date] ([usedOnDate], screen
     * time), so 22 Web can't write to another student's record. Returns (day, "") or (null, why); see [resultFor].
     */
    fun checkDay(studentId: String?, date: String?, docJson: String?, uid: String?, activeStudentId: String?,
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
        val web = o.optJSONObject("web") ?: return null to WHY_BAD_DOC
        val atMs = runCatching { Instant.parse(o.optString("at")).toEpochMilli() }.getOrNull() ?: return null to WHY_BAD_DOC
        val w = toMap(web)
        val rawDev = web.optString("deviceId").ifEmpty { o.optJSONObject("source")?.optJSONObject("ref")?.optString("deviceId").orEmpty() }
        val dev = if (DEVICE_KEY.matches(rawDev)) rawDev else "dev-" + rawDev.hashCode().toUInt().toString(16)
        val active = (w["activeSeconds"] as? Number)?.toDouble() ?: 0.0
        val entry = linkedMapOf<String, Any?>(
            "platform" to "android",
            "activeSeconds" to Math.round(active),
            "minutes" to minutes(active),
            "pageViews" to ((w["pageViews"] as? Number)?.toLong() ?: 0L),
            "blocked" to ((w["blocked"] as? Number)?.toLong() ?: 0L),
            "sites" to (w["sites"] as? List<*> ?: emptyList<Any?>()),       // [{host, category, minutes, visits}]
            "pages" to (w["visits"] as? List<*> ?: emptyList<Any?>()),      // [{at, url, title, host, kind}] newest first
        )
        return Day(sid, path(sid, d), d, dev, entry, atMs) to ""
    }

    /** The base fields Little Explorer specified, for the writer that creates the doc. */
    fun base(studentId: String, date: String, uid: String, at: Any?, updatedOn: Any?): Map<String, Any?> = linkedMapOf(
        "v" to 1L, "studentId" to studentId, "kind" to "progress",
        "source" to linkedMapOf("addon" to ADDON, "ref" to linkedMapOf("date" to date)),
        "planId" to null, "title" to Doc.TITLE, Doc.SUMMARY to "", Doc.METRICS to linkedMapOf("count" to 0L),
        "subject" to null, "tags" to emptyList<Any?>(), "at" to at, "by" to uid, "byRole" to "system", "href" to null,
        "dedupeKey" to docId(date), Doc.WEB to linkedMapOf("date" to date), Doc.FLAGS to emptyMap<String, Any?>(),
        Doc.DEVICES to emptyMap<String, Any?>(), "updatedOn" to updatedOn,
    )

    /** web.* totals over every device in visits (this one included). */
    fun webTotals(date: String, visits: Map<String, Map<String, Any?>>): Map<String, Any?> {
        var active = 0L; var pages = 0L; var blocked = 0L
        for (v in visits.values) {
            active += (v["activeSeconds"] as? Number)?.toLong() ?: 0L
            pages += (v["pageViews"] as? Number)?.toLong() ?: 0L
            blocked += (v["blocked"] as? Number)?.toLong() ?: 0L
        }
        return linkedMapOf("date" to date, "minutes" to minutes(active.toDouble()), "pages" to pages, "blocked" to blocked, "activeSeconds" to active)
    }

    /**
     * What the kiosk merges (Firestore set with merge) inside its transaction. [present] = top-level fields the doc
     * already has (empty when it doesn't exist): only missing base fields are added, so a doc filterCheck created is
     * never overwritten; then visits.{deviceId} and web totals. [otherVisits] = the doc's visits map as read.
     */
    fun mergeFields(day: Day, uid: String, present: Set<String>, otherVisits: Map<String, Map<String, Any?>>,
                    at: Any?, updatedOn: Any?, updatedAt: Any?): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        base(day.studentId, day.date, uid, at, updatedOn).forEach { (k, v) -> if (k !in present) out[k] = v }
        val entry = day.entry + ("updatedAt" to updatedAt)
        out[Doc.VISITS] = mapOf(day.deviceId to entry)
        out[Doc.WEB] = webTotals(day.date, otherVisits + (day.deviceId to day.entry))
        return out
    }

    /** Offline (no transaction possible): only this device's visits entry and web.date; base fields come later. */
    fun offlineFields(day: Day, updatedAt: Any?): Map<String, Any?> = linkedMapOf(
        Doc.VISITS to mapOf(day.deviceId to (day.entry + ("updatedAt" to updatedAt))),
        Doc.WEB to linkedMapOf("date" to day.date),
    )

    /**
     * filterCheck HTTP status -> what to do: 2xx stored (incl. duplicate / full / no active student) = [OK];
     * 401 = refresh the token and retry ([RETRY_AUTH]); 429, 5xx, network (0) = [ERROR] (retry with backoff);
     * any other 4xx = [DENIED] (drop).
     */
    const val RETRY_AUTH = "retry_auth"
    fun filterResult(code: Int): String = when {
        code in 200..299 -> OK
        code == 401 -> RETRY_AUTH
        code == 429 || code == 0 || code >= 500 -> ERROR
        code in 400..499 -> DENIED
        else -> ERROR
    }

    /**
     * The filter-check/1 body to POST: 22 Web's body, with device.studentId kept as 22 Web stamped it when the image
     * was seen (filled with the active child only when missing) and device.deviceId = this kiosk's device doc id
     * (exp_<uid>_<id>). device.installId (22 Web's per-install id) and logSeq pass through unchanged. Anything that
     * is not a filter-check/1 body is refused, so the bridge can't be used to POST other things.
     */
    fun filterBody(raw: String?, activeStudentId: String?, deviceDocId: String?): Pair<String?, String> {
        val text = raw.orEmpty()
        if (text.length > MAX_FILTER_CHARS) return null to WHY_TOO_LARGE
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null to WHY_BAD_DOC
        if (o.optString("schema") != FILTER_SCHEMA) return null to WHY_BAD_DOC
        val device = o.optJSONObject("device") ?: JSONObject().also { o.put("device", it) }
        if (device.isNull("studentId") || device.optString("studentId").isBlank())
            device.put("studentId", activeStudentId?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
        device.put("deviceId", deviceDocId?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
        return o.toString() to ""
    }

    /** Headers for the filterCheck POST: the kiosk's Firebase ID token + the RAW device id (Prefs.deviceId, the explorerDevice claim). */
    fun filterHeaders(jwt: String, deviceId: String): Map<String, String> = linkedMapOf(
        "Content-Type" to "application/json", "Authorization" to "Bearer $jwt", "X-Ed22-Device" to deviceId)

    fun resultFor(why: String): String = if (why == WHY_NOT_SIGNED_IN) ERROR else DENIED

    /** JSON -> Firestore-friendly values (whole numbers as Long, nested maps/lists). */
    fun toMap(o: JSONObject): Map<String, Any?> = o.keys().asSequence().associateWith { value(o.opt(it)) }

    private fun value(v: Any?): Any? = when (v) {
        null, JSONObject.NULL -> null
        is JSONObject -> toMap(v)
        is JSONArray -> (0 until v.length()).map { value(v.opt(it)) }
        is Int -> v.toLong()
        is Long -> v
        is Number -> v.toDouble().let { if (it == Math.floor(it) && !it.isInfinite() && kotlin.math.abs(it) < 1e15) it.toLong() else it }
        else -> v
    }
}
