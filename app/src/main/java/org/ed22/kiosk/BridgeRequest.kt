package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/**
 * CA-12 (Ryan t507u / t508u; ed22 tv-remote-web/CHILD-APPS-DESIGN.md §a): the bridge's generic, versioned `request` method.
 *
 *   call("request", null, Bundle{v: 1, type, params: "<JSON object>", rid?}) -> Bundle{v: 1, ok, result: "<JSON>", error, message, rid}
 *
 * Authorization is the caller's signature only (Ryan t508u: "granted in full to all apps signed by us"): any app signed with an
 * [AppBridgePlan.ED22_CERTS] key may make every request type; there is no per-type or per-app table. Requests run as the kiosk's
 * Firebase user (the parent), so Firestore rules still apply. Types (v1):
 *   getCurrentChild                       -> {studentId, name, color, img}            | no_child
 *   getToolInstance {tool?, studentId?}   -> {toolId, studentId, name, archived, off, data, access}
 *   sendCommand {target, command, studentId?, tool?} -> {id, sentAt, limitMs, via}
 *   getCommandResult {target, id}         -> {state: waiting|ok|failed, why, childSession}
 *   getTvStatus {target}                  -> a small, fixed part of the TV doc's `status` (see [tvStatus]); AE-21 (Ryan t824u)
 *   setToolFlag {name, value: boolean, tool?, studentId?} -> {tool, studentId, name, value, changed}
 *       a tool sets a boolean field on ITS OWN instance (`app:<callerPackage>`) for the CURRENT child only; contract / parent-owned fields
 *       ([RESERVED]) are refused. `leTrack: false` = "Little Explorer does not time this tool on the tablet" ([ToolTrack]).
 * The planning (validation, time left, the command stamped) is here, pure and JVM-tested; Firestore / HTTP in AppBridgeProvider.
 */
object BridgeRequest {
    const val M_REQUEST = "request"
    const val V = 1
    const val MAX_JSON = 64 * 1024

    const val GET_CURRENT_CHILD = "getCurrentChild"
    const val GET_TOOL_INSTANCE = "getToolInstance"
    const val SEND_COMMAND = "sendCommand"
    const val GET_COMMAND_RESULT = "getCommandResult"
    /** AE-21 (Ryan t824u): the TV doc's status for the TV Remote's child screen (online, window, keys, volume, muted, childSession, last answer). */
    const val GET_TV_STATUS = "getTvStatus"
    /** CA-12 follow-up: a tool sets a boolean flag on ITS OWN instance for the current child (e.g. `leTrack: false`, see [ToolTrack]). */
    const val SET_TOOL_FLAG = "setToolFlag"
    val TYPES = setOf(GET_CURRENT_CHILD, GET_TOOL_INSTANCE, SEND_COMMAND, GET_COMMAND_RESULT, GET_TV_STATUS, SET_TOOL_FLAG)

    /** Fields of a tool instance that belong to the contract, the parent or the hub: never writable through setToolFlag. */
    private val RESERVED = setOf("contract", "toolId", "studentId", "tool", "key", "title", "img", "item", "describe", "action", "usage", "progress",
        "insights", "createdOn", "createdBy", "assignedBy", "reportedOn", "archived", "tv", "id")
    private val FLAG_NAME = Regex("^[a-z][A-Za-z0-9]{0,39}$")

    // error codes (fixed list)
    const val E_NOT_ALLOWED = "not_allowed"
    const val E_NO_CHILD = "no_child"
    const val E_NOT_FOUND = "not_found"
    const val E_OFFLINE = "offline"
    const val E_INVALID = "invalid"
    const val E_DENIED = "denied"
    const val E_LIMIT = "limit"
    const val E_UNKNOWN_TYPE = "unknown_type"
    const val E_ERROR = "error"

    /** A family TV the parent controls through a share: the command goes through this handler (tv.write) instead. */
    const val TV_SHARE_URL = "https://us.ed22.org/project/tv/cloud/tvShare"
    private val SHARE_TV = Regex("^share/library/myItems/kiosk_[A-Za-z0-9_-]{1,128}_[A-Za-z0-9_-]{1,64}$")
    private val TARGET = Regex("^share/library/myItems/[A-Za-z0-9_-]{1,200}$")
    private val UID = Regex("^[A-Za-z0-9_-]{1,128}$")
    private val TOOL = Regex("^app:[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val TYPE = Regex("^[A-Za-z][A-Za-z0-9_]{0,39}$")
    /** What tvShare tv.write accepts for a child open (its config); the rest of the stamp stays off that route. */
    private val SHARE_OPEN_KEYS = listOf("id", "type", "package", "limitMs", "studentId", "studentName")
    /**
     * AE-21: the remote's own commands (the same shapes /me sends, and tvShare's `command` check accepts) go through tvShare with
     * exactly these fields: tvShare refuses any extra one (`at`, `by`...), so the stamp is left off. Unknown type -> id + type only,
     * which tvShare refuses ("That command is not allowed.").
     */
    private val SHARE_FIELDS: Map<String, List<String>> = mapOf(
        "open" to SHARE_OPEN_KEYS,
        "key" to listOf("id", "type", "keys"), "text" to listOf("id", "type", "text"),
        "volume" to listOf("id", "type", "delta", "mute", "level"), "media" to listOf("id", "type", "action"),
        "screen" to listOf("id", "type", "on"), "home" to listOf("id", "type"), "reload" to listOf("id", "type"))

    class Fail(val code: String, message: String) : Exception(message)

    data class Req(val v: Int, val type: String, val params: JSONObject, val rid: String?)

    /** The wire in; a [Fail] for a bad version / type / params. */
    fun parse(v: Int, type: String?, params: String?, rid: String?): Req {
        if (v < 1) throw Fail(E_INVALID, "v must be 1 or more")
        val t = type?.trim().orEmpty()
        if (t.isEmpty()) throw Fail(E_INVALID, "type is required")
        if (t !in TYPES) throw Fail(E_UNKNOWN_TYPE, "unknown type $t")
        if ((params?.length ?: 0) > MAX_JSON) throw Fail(E_INVALID, "params over 64 KB")
        val p = if (params.isNullOrBlank()) JSONObject() else runCatching { JSONObject(params) }.getOrElse { throw Fail(E_INVALID, "params is not a JSON object") }
        return Req(V, t, p, rid?.take(100))
    }

    /** Answer fields (the provider puts them in the Bundle). [result] over 64 KB -> error. */
    fun ok(result: JSONObject, rid: String?): Map<String, Any?> {
        val s = result.toString()
        return if (s.length > MAX_JSON) fail(Fail(E_ERROR, "result over 64 KB"), rid) else mapOf("v" to V, "ok" to true, "result" to s, "error" to "", "message" to "", "rid" to rid)
    }

    fun fail(f: Fail, rid: String?): Map<String, Any?> = mapOf("v" to V, "ok" to false, "result" to "{}", "error" to f.code, "message" to (f.message ?: ""), "rid" to rid)

    /** The tool instance's `leTrack`: false only when exactly false (absent / true = Little Explorer times it). */
    fun tracked(tool: JSONObject?): Boolean = tool?.opt(ToolTrack.FLAG) != false

    /** setToolFlag: the caller's OWN tool, the CURRENT child, a plain flag name and a boolean. */
    data class FlagReq(val toolId: String, val studentId: String, val name: String, val value: Boolean)

    fun flagReq(p: JSONObject, callerPkg: String, currentSid: String?): FlagReq {
        val own = "app:$callerPkg"
        val t = p.optString("tool").trim().ifEmpty { own }
        if (t != own) throw Fail(E_NOT_ALLOWED, "a tool can set flags only on its own instance")
        val cur = currentSid?.trim().orEmpty().ifEmpty { throw Fail(E_NO_CHILD, "no child is using this tablet") }
        val s = p.optString("studentId").trim().ifEmpty { cur }
        if (s != cur) throw Fail(E_NOT_ALLOWED, "only for the child using this tablet")
        val name = p.optString("name").trim()
        if (!FLAG_NAME.matches(name) || name in RESERVED) throw Fail(E_INVALID, "bad flag name")
        val v = p.opt("value") as? Boolean ?: throw Fail(E_INVALID, "value must be true or false")
        return FlagReq(own, cur, name, v)
    }

    /** The caller's own package: the first of the calling uid's packages signed with an Ed22 key. */
    fun callerPackage(pkgs: List<String>, certsOf: (String) -> Set<String>, trusted: Set<String> = AppBridgePlan.ED22_CERTS): String? =
        pkgs.firstOrNull { p -> certsOf(p).any { it.lowercase() in trusted } }

    /** `tool` param (default the caller's own App tool, `app:<callerPackage>`). */
    fun toolId(p: JSONObject, callerPkg: String): String {
        val t = p.optString("tool").trim().ifEmpty { "app:$callerPkg" }
        if (!TOOL.matches(t)) throw Fail(E_INVALID, "tool must be app:<package>")
        return t
    }

    /** `studentId` param, else the child on this tablet; [E_NO_CHILD] in parent mode. */
    fun studentId(p: JSONObject, current: String?): String {
        val s = p.optString("studentId").trim().ifEmpty { current?.trim().orEmpty() }
        if (s.isEmpty()) throw Fail(E_NO_CHILD, "no child is using this tablet")
        if (!UID.matches(s)) throw Fail(E_INVALID, "bad studentId")
        return s
    }

    fun target(p: JSONObject): String {
        val t = p.optString("target").trim()
        if (!TARGET.matches(t)) throw Fail(E_INVALID, "target must be a share/library/myItems/<doc> path")
        return t
    }

    fun viaShare(target: String) = SHARE_TV.matches(target)

    fun toolPath(studentId: String, toolId: String) = "students/$studentId/team/portfolio/tools/$toolId"

    /** students/{sid}.appAccess key of an App tool: package dots -> '~' (appTools.js). */
    fun accessKey(toolId: String) = toolId.removePrefix("app:").replace('.', '~')

    fun docId(path: String) = path.substringAfterLast('/')

    fun today(nowMs: Long, zone: ZoneId): String = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().toString()

    /**
     * Today's TV time in ms (Q3: only TV time counts): for every TV listed in the tool's `tv.targets`, the larger of the tool doc's
     * `usage.<today>.<tvDocId>.seconds` (the TV writes it at a session's end) and that TV doc's `status.childUsage.<sid>` when its
     * date is today (written always, also when the TV may not write the tool doc), plus a running session of this child on that TV.
     * [tvDocs] = TV doc id -> the TV doc's `status` (may be missing). Tablet slots are not counted.
     */
    fun usedTodayMs(tool: JSONObject, sid: String, tvStatus: Map<String, JSONObject?>, nowMs: Long, zone: ZoneId, tabletMs: Long = 0): Long {
        val day = today(nowMs, zone)
        // The tablet's own screen time counts only while the tool is tracked by Little Explorer (not leTrack:false, see [ToolTrack]).
        var ms = if (tracked(tool)) tabletMs else 0L
        val targets = tool.optJSONObject("tv")?.optJSONObject("targets") ?: return ms
        val slots = tool.optJSONObject("usage")?.optJSONObject(day)
        for (tv in targets.keys()) {
            val slot = slots?.optJSONObject(tv)?.optLong("seconds", 0) ?: 0
            val st = tvStatus[tv]
            val cu = st?.optJSONObject("childUsage")?.optJSONObject(sid)
            val share = if (cu != null && cu.optString("date") == day) cu.optLong("seconds", 0) else 0
            ms += maxOf(slot, share) * 1000
            val cs = st?.optJSONObject("childSession")
            if (cs != null && cs.optBoolean("active") && cs.optString("studentId") == sid) {
                val start = cs.optLong("startedAt", nowMs); val until = if (cs.isNull("until")) nowMs else cs.optLong("until", nowMs)
                ms += (minOf(nowMs, until) - start).coerceAtLeast(0)
            }
        }
        return ms
    }

    /**
     * The tool's time allowed − spent, with the same [Rules.state] the kiosk enforces, from `students/{sid}.appAccess.<key>`
     * ({package, rules, off, extraUntil}). No entry or no rules = allowed, no limit. leftMs null = no limit (Ryan Q1).
     * [used] = minutes in a rule's own window (from, to); missing = [usedMs] for every window (today's total).
     * leftMs stops at a window's end (or midnight) only when the tool is closed right after it, so a caller counting it down
     * doesn't show Time's Up at midnight or between two back-to-back rules.
     */
    fun access(appAccess: JSONObject?, pkg: String, sid: String, usedMs: Long, nowMs: Long, zone: ZoneId, used: Rules.Used? = null): JSONObject {
        val out = JSONObject().put("usedTodayMs", usedMs)
        if (appAccess != null && appAccess.optBoolean("off")) return out.put("allowed", false).put("why", "off").put("leftMs", 0).put("minutesPerDay", JSONObject.NULL)
        val rules = appAccess?.optJSONArray("rules")
        val entry = JSONObject().put("package", pkg)
        if (rules != null && rules.length() > 0) {
            entry.put("rules", rules)
            appAccess.opt("extraUntil")?.let { if (it is Number) entry.put("extraUntil", it) }
        }
        val usedMin = usedMs / 60_000.0
        val u = used ?: Rules.Used { _, _, _, _ -> usedMin }
        val st = Rules.state(entry, nowMs, zone, sid, u)
        val mpd = (0 until (rules?.length() ?: 0)).mapNotNull { rules!!.optJSONObject(it)?.opt("minutesPerDay") as? Number }.maxOfOrNull { it.toDouble() }
        var left: Long? = if (st.left.isInfinite()) null else (st.left * 60_000).toLong()
        if (st.until != null && st.why != "legacy" && (used == null || !Rules.state(entry, st.until + 1000, zone, sid, u).allowed))
            left = minOf(left ?: Long.MAX_VALUE, st.until - nowMs)
        if (!st.allowed) left = 0
        return out.put("allowed", st.allowed && (left == null || left > 0)).put("why", st.why)
            .put("leftMs", left ?: JSONObject.NULL).put("minutesPerDay", mpd ?: JSONObject.NULL)
    }

    /** The tool doc for the caller: everything but the usage history, plus today's usage slots. */
    fun toolData(tool: JSONObject, nowMs: Long, zone: ZoneId): JSONObject {
        val d = JSONObject(tool.toString())
        val today = d.optJSONObject("usage")?.optJSONObject(today(nowMs, zone))
        d.remove("usage")
        d.put("usageToday", today ?: JSONObject())
        return d
    }

    /**
     * sendCommand's command: the caller's object with LE's own stamp (`id` epoch ms, `at`, `by: app:<pkg>`); for a child (studentId)
     * also `studentId`, `studentName` and `limitMs` = LE's own time left ([access] leftMs; null = no limit), never the caller's.
     */
    fun stamp(p: JSONObject, callerPkg: String, nowMs: Long, child: Pair<String, String>?, access: JSONObject?): JSONObject {
        val c = p.optJSONObject("command") ?: throw Fail(E_INVALID, "command must be a JSON object")
        if (!TYPE.matches(c.optString("type"))) throw Fail(E_INVALID, "command.type is required")
        val out = JSONObject(c.toString())
        for (k in listOf("id", "at", "by", "checkedBy", "studentId", "studentName", "limitMs")) out.remove(k)
        out.put("id", nowMs.toString()).put("at", nowMs).put("by", "app:$callerPkg")
        if (child != null) {
            if (access == null || !access.optBoolean("allowed")) throw Fail(E_LIMIT, "no time left now")
            out.put("studentId", child.first).put("studentName", child.second.take(40)).put("limitMs", access.opt("leftMs") ?: JSONObject.NULL)
        }
        return out
    }

    /** The tvShare tv.write body for a TV controlled through a share (only the fields tvShare accepts for a child open). */
    fun shareBody(target: String, command: JSONObject, jwt: String): JSONObject {
        val c = JSONObject()
        for (k in SHARE_FIELDS[command.optString("type")] ?: listOf("id", "type")) if (command.has(k)) c.put(k, command.get(k))
        return JSONObject().put("action", "tv.write").put("jwt", jwt).put("path", target).put("patch", JSONObject().put("command", c))
    }

    /**
     * getTvStatus: only these parts of the TV doc's `status` go to the tool (never the apps list, log, model...): `lastSeen` (ms; the TV
     * reports every few minutes, online = within 20 min), `window {open, until}` (keys run only while a window is open), `keyService
     * {paired}` (false = the remote isn't set up on the TV), `volume`, `volumeFixed`, `muted`, `screenOn`, `appVersion`, `nowPlaying
     * {state, title}`, `childSession`, `remote {id, ok, why, at}` (the TV's answer to the last command). [stale] = read from the
     * cache while offline. Pure, JVM-tested.
     */
    fun tvStatus(status: JSONObject?, stale: Boolean): JSONObject {
        val out = JSONObject().put("stale", stale).put("hasStatus", status != null)
        if (status == null) return out
        for (k in listOf("lastSeen", "volume", "volumeFixed", "muted", "screenOn", "appVersion")) if (status.has(k) && !status.isNull(k)) out.put(k, status.get(k))
        status.optJSONObject("window")?.let { w -> out.put("window", JSONObject().put("open", w.optBoolean("open")).put("until", if (w.has("until") && !w.isNull("until")) w.get("until") else JSONObject.NULL)) }
        status.optJSONObject("keyService")?.let { k -> if (k.has("paired")) out.put("keyService", JSONObject().put("paired", k.optBoolean("paired"))) }
        status.optJSONObject("nowPlaying")?.let { n -> out.put("nowPlaying", JSONObject().put("state", n.optString("state")).put("title", n.optString("title").take(80))) }
        status.optJSONObject("childSession")?.let { out.put("childSession", it) }
        status.optJSONObject("remote")?.let { r -> out.put("remote", JSONObject().put("id", r.opt("id")?.toString() ?: "").put("ok", r.optBoolean("ok")).put("why", r.optString("why")).put("at", r.optLong("at"))) }
        return out
    }

    /** getCommandResult from the target's `status` (null = not readable / no status yet). */
    fun commandResult(status: JSONObject?, id: String): JSONObject {
        val r = status?.optJSONObject("remote")
        val out = JSONObject().put("childSession", status?.optJSONObject("childSession") ?: JSONObject.NULL)
        if (r == null || r.opt("id")?.toString() != id) return out.put("state", "waiting").put("why", "")
        return out.put("state", if (r.optBoolean("ok")) "ok" else "failed").put("why", r.optString("why"))
    }

    /** Firestore values -> JSON (Timestamps etc. through [other]: epoch ms). */
    fun toJson(v: Any?, other: (Any) -> Any? = { it.toString() }): Any = when (v) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject().also { o -> v.forEach { (k, x) -> o.put(k.toString(), toJson(x, other)) } }
        is List<*> -> JSONArray().also { a -> v.forEach { a.put(toJson(it, other)) } }
        is String, is Boolean, is Int, is Long, is Double -> v
        is Number -> v.toDouble()
        else -> other(v)?.let { toJson(it, other) } ?: JSONObject.NULL
    }
}
