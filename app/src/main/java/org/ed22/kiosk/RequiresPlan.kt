package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/**
 * "Must finish first" on the tablet. /mobile evaluates every prerequisite (routines, web-tool minutes) and tells the tablet only which
 * keys ('plan:<planId>', 'tool:<toolId>', apps 'tool:app:<package>') are unmet for a child today (kiosk.policy.need). An allowedApps rule
 * whose `requires` (array of those keys) has an unmet key is skipped. No stored need, another child's, or an old date: nothing is gated
 * (unknown never blocks). Parent mode is never gated; [Rules] itself is unchanged and older builds ignore `requires`.
 */
object RequiresPlan {
    private const val MAX_KEYS = 50
    private const val MAX_KEY_LEN = 220
    private val DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")

    data class Need(val studentId: String, val date: String, val unmet: Set<String>) {
        fun toJson(): JSONObject = JSONObject().put("studentId", studentId).put("date", date).put("unmet", JSONArray(unmet.toList()))
    }

    /** The bridge's `need` argument; throws IllegalArgumentException when it is not {studentId, date 'yyyy-MM-dd', unmet: [string]}. */
    fun parse(v: JSONObject?): Need {
        if (v == null) throw IllegalArgumentException("need is required")
        val sid = (v.opt("studentId") as? String)?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("studentId is required")
        val date = (v.opt("date") as? String)?.takeIf { DATE.matches(it) } ?: throw IllegalArgumentException("date must be yyyy-MM-dd")
        val a = v.opt("unmet") as? JSONArray ?: throw IllegalArgumentException("unmet must be an array")
        if (a.length() > MAX_KEYS) throw IllegalArgumentException("unmet has more than $MAX_KEYS keys")
        val keys = LinkedHashSet<String>()
        for (i in 0 until a.length()) {
            val k = a.opt(i) as? String ?: throw IllegalArgumentException("unmet must be strings")
            if (k.length > MAX_KEY_LEN) throw IllegalArgumentException("unmet key longer than $MAX_KEY_LEN")
            keys += k
        }
        return Need(sid, date, keys)
    }

    /** [parse], or null when refused (too many or too long keys, bad shape): the bridge keeps the last good need and resolves null. */
    fun parseOrNull(v: JSONObject?): Need? = try { parse(v) } catch (_: IllegalArgumentException) { null }

    /** The stored need, or null when missing or unreadable. */
    fun load(json: String?): Need? = runCatching { parse(JSONObject(json ?: return null)) }.getOrNull()

    private fun gated(r: Any?, unmet: Set<String>): Boolean {
        val req = (r as? JSONObject)?.opt("requires") as? JSONArray ?: return false
        return (0 until req.length()).any { (req.opt(it) as? String) in unmet }
    }

    /**
     * [Rules.state] of [entry] for [sid] with the rules gated by [need] left out. Everything gated: only "Allow for a while" (extraUntil)
     * still allows, never the legacy `until`. Blocked only by the gate: why 'requires'.
     */
    fun state(entry: JSONObject, need: Need?, nowMs: Long, zone: ZoneId, sid: String?, used: Rules.Used?, strict: Boolean = false): Rules.State {
        val rules = entry.opt("rules") as? JSONArray
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().toString()
        if (sid.isNullOrEmpty() || rules == null || need == null || need.studentId != sid || need.date != today || need.unmet.isEmpty() ||
            (0 until rules.length()).none { gated(rules.opt(it), need.unmet) }) return Rules.state(entry, nowMs, zone, sid, used, strict)
        val keep = JSONArray()
        for (i in 0 until rules.length()) if (!gated(rules.opt(i), need.unmet)) keep.put(rules.opt(i))
        val s = when {
            keep.length() > 0 -> Rules.state(JSONObject(entry.toString()).put("rules", keep), nowMs, zone, sid, used, strict)
            (entry.opt("extraUntil") as? Number)?.toDouble()?.let { it > nowMs } == true -> Rules.state(entry, nowMs, zone, sid, used, strict)
            else -> Rules.State(false, "rules")
        }
        return if (!s.allowed && Rules.state(entry, nowMs, zone, sid, used, strict).allowed) Rules.State(false, "requires") else s
    }
}
