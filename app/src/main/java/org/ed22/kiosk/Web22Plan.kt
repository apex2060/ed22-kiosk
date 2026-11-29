package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate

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
    const val FILTER_URL = "https://us.ed22.org/mobile/filterCheck"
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

    fun docId(date: String) = "$ADDON:browse:$date"
    fun path(studentId: String, date: String) = "students/$studentId/team/portfolio/activity/${docId(date)}"

    /** A day ready to write: Firestore path, fields (with [atMs] still to become a Timestamp under `at`). */
    data class Day(val path: String, val fields: Map<String, Any?>, val atMs: Long)

    /**
     * Checks one day from 22 Web. [studentId] must be the child using the tablet now ([activeStudentId]) or one
     * the kiosk counted on that [date] ([usedOnDate], from screen time), so 22 Web can't write to another
     * student's record. The fields that say who and what it is are set here, not taken from 22 Web.
     * Returns (day, "") or (null, why) with why's result in [resultFor].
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
        val fields = LinkedHashMap(toMap(o))
        fields.remove("at")
        val webMap = LinkedHashMap(toMap(web)).apply { put("date", d); put("platform", "android") }
        val ref = (fields["source"] as? Map<*, *>)?.get("ref")
        fields["v"] = 1L
        fields["studentId"] = sid
        fields["kind"] = "progress"
        fields["source"] = mapOf("addon" to ADDON, "ref" to (ref ?: emptyMap<String, Any?>()))
        fields["by"] = uid
        fields["byRole"] = "system"
        fields["dedupeKey"] = docId(d)
        fields["web"] = webMap
        return Day(path(sid, d), fields, atMs) to ""
    }

    /**
     * The filter-check/1 body to POST: 22 Web's body with device.studentId = the active child (null = none) and
     * device.deviceId = this kiosk's device doc id. Anything that is not a filter-check/1 body is refused, so the
     * bridge can't be used to POST other things. Returns (body, "") or (null, why).
     */
    fun filterBody(raw: String?, activeStudentId: String?, deviceDocId: String?): Pair<String?, String> {
        val text = raw.orEmpty()
        if (text.length > MAX_FILTER_CHARS) return null to WHY_TOO_LARGE
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null to WHY_BAD_DOC
        if (o.optString("schema") != FILTER_SCHEMA) return null to WHY_BAD_DOC
        val device = o.optJSONObject("device") ?: JSONObject().also { o.put("device", it) }
        device.put("studentId", activeStudentId?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
        device.put("deviceId", deviceDocId?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
        return o.toString() to ""
    }

    /** Headers for the filterCheck POST: the kiosk's Firebase ID token (same JWT it uses for explorerAuth) + its device id. */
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
