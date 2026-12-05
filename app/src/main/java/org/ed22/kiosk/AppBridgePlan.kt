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
 *
 * The day row is team-visible like all activity, so it only carries counts and flag categories ([Tool.entryKeys],
 * [cleanEntry]): no names, numbers or text. An app with [Tool.messagesPath] (22 Text) also sends its per-item details,
 * which the kiosk writes AFTER the day row, in one batch, each as a full replace, to
 *
 *   students/{studentId}/{messagesPath}/{installId}_{logSeq}      e.g. students/{sid}/private/22text/messages/{msgId}
 *
 * readable and writable only by the student's createdBy parent (rules: everything under students/{sid}/private is createdBy-only).
 * See 22 Text REPORTING-SPEC.md rev 3 / spec-change-per-message.md.
 * Pure (no Android) so it can be unit tested. studentId only, never childId.
 */
object AppBridgePlan {
    const val AUTHORITY = "org.ed22.kiosk.apps"

    const val M_STATUS = "status"
    const val M_PUT_DAY = "putDay"
    /** Any Ed22-signed app asks "is this the parent PIN?"; answered ok/wrong/locked/no_pin/error only (see [ProfilePinCheck]). */
    const val M_VERIFY_PARENT_PIN = "verifyParentPin"
    /** 22 Text (TOOLS) pushes the current unread SMS/MMS count so the kiosk can draw its own banner. */
    const val M_PUT_UNREAD = "putUnread"

    const val INSTALLS = "installs"
    /** One putDay wire, in UTF-8 bytes (entry + messages; apps chunk under ~600 KB). Over = denied too_large, never retried. */
    const val MAX_WIRE_BYTES = 700_000
    /** The whole merged doc, in UTF-8 bytes (Firestore's limit is 1 MiB; same cap as cloud/filterCheck's maxBytes). */
    const val MAX_DOC_BYTES = 800_000
    /** Apps look back 14 days; one day of slack for time zones. */
    const val MAX_AGE_DAYS = 15L

    /** At most this many message docs per putDay (Firestore: 500 writes per batch); the app sends the rest next time. */
    const val MAX_MESSAGES = 400
    /** At most this many flags kept per install on the day row (newest first). */
    const val MAX_FLAGS = 200

    /** One summary segment: `{n} {singular|plural}` from metrics[key], shown only when not 0. */
    data class Segment(val key: String, val singular: String, val plural: String = singular)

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
        /** The only keys of an install entry written to the team-visible day row (others are dropped). */
        val entryKeys: Set<String> = setOf("platform", "appVersion", "metrics", "flags"),
        /** Per-item details path under students/{sid} (createdBy-parent-only area), or null = the app sends none. */
        val messagesPath: String? = null,
        /** The only keys of a message doc kept (others are dropped). */
        val messageKeys: Set<String> = emptySet(),
        /** Days after a message's `at` when its doc expires (`expireAt`, for a Firestore TTL policy); null = never. */
        val messageTtlDays: Long? = null,
    ) {
        val toolId get() = "app:$pkg"
    }

    /** Apps allowed on the bridge. 22 Web keeps its own provider (Web22Provider) for now. */
    val TOOLS: List<Tool> = listOf(
        Tool(
            pkg = "org.ed22.text22",
            // apex2060/ed22-22text-android release key (alias ed22text)
            certs = setOf("1f2cdf9bd14d4e3a0c72521f13d9b4d2d64e7e09aced682987f43b1381474cda"),
            addon = "22text", docPrefix = "22text", title = "Messages", countKey = "messages",
            segments = listOf(
                Segment("received", "received"), Segment("sent", "sent"), Segment("flagged", "needs review", "need review"),
            ),
            messagesPath = "private/22text/messages",
            messageKeys = setOf("v", "studentId", "date", "at", "installId", "logSeq", "dir", "contact", "others", "text",
                "textTruncated", "codesRedacted", "status", "emergency", "attachments", "hiddenAt"),
            messageTtlDays = 45, // Ryan: "expire in 45 days"
        ),
    )

    /**
     * The Ed22 signing certificates (SHA-256, lowercase hex) the bridge trusts for key-only methods ([M_VERIFY_PARENT_PIN]):
     * an app is trusted when its calling uid ([android.os.Binder.getCallingUid] -> packages -> signing certs, never a
     * caller-supplied package name) carries one of these, with no per-package entry. Ed22 apps are NOT signed with one key
     * (each repo has its own release key), so this is the set of Ed22 release keys. A new Ed22 app signed with an existing
     * key needs no change here; a new key is added here once.
     *   20b1728d…  Little Explorer (this kiosk)        a6062fd8…  22 Web (org.ed22.web22)
     *   1f2cdf9b…  22 Text (org.ed22.text22)           731057fb…  TV Remote (org.ed22.tvremote) and other apps on the ED22_* key
     */
    val ED22_CERTS: Set<String> = setOf(
        "20b1728dc8261dc160f421cb4f22ccc618f507689b8c455cdfd87d80152ec549",
        "a6062fd8ae6382738860ee5ebf87262131ed68f18a65efba12a6a5e00a49a93e",
        "1f2cdf9bd14d4e3a0c72521f13d9b4d2d64e7e09aced682987f43b1381474cda",
        "731057fb90a1b68fd1a59e3ad2851d59d1c8bf8802602d40370ccca43ea34737",
    )

    /** One of the calling uid's [pkgs] is signed with an [ED22_CERTS] key. */
    fun callerTrusted(pkgs: List<String>, certsOf: (String) -> Set<String>, trusted: Set<String> = ED22_CERTS): Boolean =
        pkgs.any { p -> certsOf(p).any { it.lowercase() in trusted } }

    /**
     * Per-method rules. status and putDay stay for apps listed in [TOOLS] (package + their own pinned cert), as before;
     * [M_VERIFY_PARENT_PIN] is open to any [callerTrusted] app, listed or not.
     * [M_PUT_UNREAD] is 22 Text only (a listed tool), same as status/putDay: only Messages has the inbox count.
     */
    fun methodAllowed(method: String, tool: Tool?, trusted: Boolean): Boolean = when (method) {
        M_STATUS, M_PUT_DAY, M_PUT_UNREAD -> tool != null
        M_VERIFY_PARENT_PIN -> tool != null || trusted
        BridgeRequest.M_REQUEST -> trusted      // CA-12: any Ed22-signed app, every request type (signature only, Ryan t508u)
        else -> false
    }

    // verifyParentPin `result`
    const val PIN_OK = "ok"
    const val PIN_WRONG = "wrong"
    const val PIN_LOCKED = "locked"
    /** Nothing to check against (no parent signed in, no profile PIN set, or the profile can't be read): the app uses its own fallback. */
    const val PIN_NONE = "no_pin"
    /** A parent PIN exists but couldn't be checked right now (offline, timeout): the app asks to try again, no fallback. */
    const val PIN_ERROR = "error"
    /** A typed PIN longer than this is wrong without being hashed. */
    const val MAX_PIN_CHARS = 64

    /** What verifyParentPin answers: the result and, when locked, how long (ms) until the next try. Never the PIN. */
    data class PinAnswer(val result: String, val lockedForMs: Long = 0)

    /** The typed PIN to check, or null = nothing usable (missing, empty or over [MAX_PIN_CHARS]): wrong, no strike, not hashed. */
    fun pinInput(raw: String?): String? = raw?.takeIf { it.isNotEmpty() && it.length <= MAX_PIN_CHARS }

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
    /** The day row was written, the message batch was refused: the kiosk's account isn't the student's createdBy parent. */
    const val WHY_NOT_CREATOR = "not_creator"

    /**
     * Bridge-wide no-pixels rule (same strings cloud/filterCheck refuses): a wire carrying a data:<type>/ URI, a blob: URL
     * or ;base64, anywhere is denied unread. Apps never send images; they neutralise these strings in user text first.
     */
    val NO_PIXELS = Regex("(?i)data:[a-z0-9.+-]+/|blob:|;base64,")

    private val SID = Regex("^[A-Za-z0-9_-]{1,128}$")
    private val DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val INSTALL = Regex("^[A-Za-z0-9_-]{1,80}$")
    private val MSG_ID = Regex("^[A-Za-z0-9_-]{1,80}_\\d{1,18}$")
    private val WHY = Regex("^[a-z_]{1,32}$")
    private val FLAG_KINDS = setOf("text", "picture")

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

    fun messagesPath(tool: Tool, studentId: String) = tool.messagesPath?.let { "students/$studentId/$it" }
    fun msgId(installId: String, logSeq: Long) = "${installId}_$logSeq"
    /** A flag's ref, relative to students/{sid}. */
    fun flagRef(tool: Tool, msgId: String) = "${tool.messagesPath}/$msgId"

    /** One message doc to write: the app's fields (allowed keys only) with at as epoch ms; the provider adds Timestamp, by, updatedOn. */
    data class Message(val id: String, val path: String, val atMs: Long, val fields: Map<String, Any?>)

    /** One install's day from an app: written to installs.{[installId]} = [entry]; then [messages] to [messagesPath]. */
    data class Day(val tool: Tool, val studentId: String, val path: String, val date: String, val installId: String,
                   val entry: Map<String, Any?>, val atMs: Long, val messages: List<Message> = emptyList())

    /**
     * The entry as written to the team-visible day row: only [Tool.entryKeys]; metrics keep numbers only; flags keep
     * well-formed {msgId, at, kind, why, ref} (ref must be this tool's path for that msgId, msgId from this install),
     * newest first, at most [MAX_FLAGS]. Nothing else (no names, numbers or text) reaches the team.
     */
    fun cleanEntry(tool: Tool, installId: String, entry: Map<String, Any?>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in entry) if (k in tool.entryKeys) out[k] = when (k) {
            "platform", "appVersion" -> (v as? String)?.take(40)
            "metrics" -> (v as? Map<*, *>).orEmpty().entries.filter { it.key is String && it.value is Number }.associate { it.key as String to it.value }
            "flags" -> (v as? List<*>).orEmpty().mapNotNull { cleanFlag(tool, installId, it) }
                .sortedByDescending { it["at"] as String }.take(MAX_FLAGS)
            else -> v
        }
        return out
    }

    private fun cleanFlag(tool: Tool, installId: String, x: Any?): Map<String, Any?>? {
        val f = x as? Map<*, *> ?: return null
        val id = f["msgId"] as? String ?: return null
        if (!MSG_ID.matches(id) || !id.startsWith("${installId}_") || tool.messagesPath == null) return null
        val at = (f["at"] as? String)?.takeIf { runCatching { Instant.parse(it) }.isSuccess } ?: return null
        val kind = (f["kind"] as? String)?.takeIf { it in FLAG_KINDS } ?: return null
        val why = (f["why"] as? String)?.takeIf { WHY.matches(it) } ?: return null
        if (f["ref"] != flagRef(tool, id)) return null
        return linkedMapOf("msgId" to id, "at" to at, "kind" to kind, "why" to why, "ref" to flagRef(tool, id))
    }

    /** The wire's messages as docs to write, or null = malformed (denied bad_doc). Each must be this student, day and install. */
    fun checkMessages(tool: Tool, sid: String, date: String, installId: String, arr: List<*>): List<Message>? {
        if (arr.isEmpty()) return emptyList()
        val base = messagesPath(tool, sid) ?: return null
        val out = LinkedHashMap<String, Message>()
        for (x in arr) {
            val m = x as? Map<*, *> ?: return null
            val seq = (m["logSeq"] as? Number)?.toDouble()?.takeIf { it >= 0 && it == Math.floor(it) && it < 1e18 }?.toLong() ?: return null
            if (m["studentId"] != sid || m["date"] != date || m["installId"] != installId) return null
            val atMs = runCatching { Instant.parse(m["at"] as String).toEpochMilli() }.getOrNull() ?: return null
            val id = msgId(installId, seq)
            val fields = LinkedHashMap<String, Any?>()
            for ((k, v) in m) if (k is String && k in tool.messageKeys) fields[k] = v
            out[id] = Message(id, "$base/$id", atMs, fields)
        }
        return out.values.toList()
    }

    /**
     * Checks one putDay. Wire [docJson] = `{at: ISO-8601, installId, entry: {...}, messages?: [...]}` (at most [MAX_MESSAGES]). [studentId] must be the child using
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
        val arr = o.optJSONArray("messages")
        if (arr != null && arr.length() > MAX_MESSAGES) return null to WHY_TOO_LARGE
        val msgs = checkMessages(tool, sid, d, install, arr?.let { Web22Plan.toMap(JSONObject().put("m", it))["m"] as? List<*> }.orEmpty())
            ?: return null to WHY_BAD_DOC
        return Day(tool, sid, path(tool, sid, d), d, install, cleanEntry(tool, install, Web22Plan.toMap(entry)), atMs, msgs) to ""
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
     * True when the merged doc (stored doc with installs.{installId} = entry, plus the fields written now) stays within
     * [MAX_DOC_BYTES]. Entries are counts plus at most [MAX_FLAGS] flags (a few KB), so this only trips on a broken doc.
     */
    fun docFits(day: Day, doc: Map<String, Any?>?): Boolean {
        val others = LinkedHashMap(doc.orEmpty()).apply {
            put(INSTALLS, LinkedHashMap((get(INSTALLS) as? Map<*, *>).orEmpty()).apply { remove(day.installId) })
        }
        return jsonBytes(others) + utf8(day.installId) + jsonBytes(day.entry) + 2_048 <= MAX_DOC_BYTES
    }

    private fun num(x: Any?): Double = when (x) { is Number -> x.toDouble(); else -> 0.0 }.let { if (it.isNaN()) 0.0 else it }
    private fun js(d: Double): String = if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e21) d.toLong().toString() else d.toString()
    private fun fs(d: Double): Any = if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e15) d.toLong() else d

    /**
     * {summary, metrics} from the WHOLE doc [e] (every install). metrics = each numeric key of installs.*.metrics summed,
     * plus count = metrics[countKey]. summary = the tool's segments with a value, joined with " · " (null when nothing),
     * e.g. `12 received · 8 sent · 2 need review`. No names: anything else in an install (a stray `top`) is ignored.
     */
    fun roll(tool: Tool, e: Map<String, Any?>): Map<String, Any?> {
        val installs = (e[INSTALLS] as? Map<*, *>)?.values.orEmpty().filterIsInstance<Map<*, *>>()
        val sums = LinkedHashMap<String, Double>()
        for (i in installs)
            (i["metrics"] as? Map<*, *>)?.forEach { (k, v) -> if (k is String && v is Number) sums[k] = (sums[k] ?: 0.0) + num(v) }
        val parts = tool.segments.mapNotNull { s ->
            (sums[s.key] ?: 0.0).takeIf { it != 0.0 }?.let { "${js(it)} ${if (it == 1.0) s.singular else s.plural}" }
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
     * null = the merged doc would be over [MAX_DOC_BYTES] ([docFits]; the caller answers denied too_large).
     */
    fun mergeFields(day: Day, uid: String, doc: Map<String, Any?>?, at: Any?, updatedOn: Any?, updatedAt: Any?,
                    latest: (Any?, Any?) -> Any? = { _, b -> b }): Map<String, Any?>? {
        if (!docFits(day, doc)) return null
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

    /** When [m]'s doc expires, in epoch ms: its `at` + the tool's [Tool.messageTtlDays], or null (never). */
    fun expireAtMs(tool: Tool, m: Message): Long? = tool.messageTtlDays?.let { m.atMs + it * 86_400_000L }

    /**
     * One message doc as written (full replace): the app's fields (an app-sent expireAt is dropped with the other unknown
     * keys) with at = [toTs] of its time, by = [uid], updatedOn, and expireAt = [toTs] of [expireAtMs] when the tool sets a TTL.
     * Only message docs get expireAt; day rows never do.
     */
    fun messageFields(tool: Tool, m: Message, uid: String, updatedOn: Any?, toTs: (Long) -> Any?): Map<String, Any?> =
        LinkedHashMap(m.fields).apply {
            put("at", toTs(m.atMs)); put("by", uid); put("updatedOn", updatedOn)
            expireAtMs(tool, m)?.let { put("expireAt", toTs(it)) }
        }
}
