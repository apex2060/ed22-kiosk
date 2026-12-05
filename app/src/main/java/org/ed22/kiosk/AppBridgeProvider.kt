package org.ed22.kiosk

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import com.google.android.gms.tasks.Tasks
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The generic Ed22 app bridge, `content://org.ed22.kiosk.apps`, used only through ContentProvider.call():
 *  - `status`  -> {signedIn, studentId}  the child using the device ("" = parent mode / nobody)
 *  - `putDay`  {studentId, date, doc} -> {result: ok|denied|error, reason}
 *              merges installs.{installId} into students/{studentId}/team/portfolio/activity/{docPrefix}:{date}
 *              in one transaction ([AppBridgePlan.mergeFields]); then, for an app with per-item details (22 Text),
 *              one batch setting each students/{studentId}/{messagesPath}/{msgId} (full replace). The day row goes
 *              first so counts and flags reach the team even when the details are refused (denied not_creator).
 *  - `verifyParentPin` {pin} -> {result: ok|wrong|locked|no_pin|error, lockedForMs}  is this the signed-in parent's profile PIN? ([verifyParentPin])
 *  - `putUnread` {count, sender?} -> {result: ok}  22 Text's unread inbox count for the kiosk-drawn banner ([putUnread])
 *  - `request` {v, type, params, rid} -> {v, ok, result, error, message, rid}  the generic versioned protocol ([BridgeRequest], CA-12):
 *              any Ed22-signed app, every type (signature-only, Ryan t508u)
 * Every call is refused unless the calling uid is an app listed in [AppBridgePlan.TOOLS], signed with its pinned cert
 * (status, putDay), or signed with an Ed22 key ([AppBridgePlan.ED22_CERTS]; verifyParentPin, no listing needed).
 * Same answers and failure handling as the 22 Web bridge ([Web22Provider]); no logging beyond what the kiosk already reports.
 */
class AppBridgeProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val pkgs = ctx.packageManager.getPackagesForUid(Binder.getCallingUid())?.toList().orEmpty()
        // Caller = the calling uid's packages (Binder), never a name the caller sends. Registered apps (TOOLS) keep status/putDay;
        // any app signed with an Ed22 key may use the key-only methods (verifyParentPin); putUnread is 22 Text only.
        val tool = AppBridgePlan.callerTool(pkgs, { Web22Provider.certs(ctx, it) })
        val trusted = AppBridgePlan.callerTrusted(pkgs, { Web22Provider.certs(ctx, it) })
        if (tool == null && !trusted) throw SecurityException("Not an allowed Ed22 app")
        if (!AppBridgePlan.methodAllowed(method, tool, trusted)) {
            if (method == AppBridgePlan.M_STATUS || method == AppBridgePlan.M_PUT_DAY) throw SecurityException("Not an allowed Ed22 app")
            return null
        }
        val token = Binder.clearCallingIdentity()
        try {
            // CA-12: signature only (Ryan t508u): every request type for any Ed22-signed caller, no access table.
            if (method == BridgeRequest.M_REQUEST) {
                val caller = BridgeRequest.callerPackage(pkgs, { Web22Provider.certs(ctx, it) }) ?: throw SecurityException("Not an allowed Ed22 app")
                return request(ctx, caller, extras ?: Bundle())
            }
            return when (method) {
                AppBridgePlan.M_STATUS -> status(ctx)
                AppBridgePlan.M_PUT_DAY -> putDay(ctx, tool!!, extras ?: Bundle())
                AppBridgePlan.M_VERIFY_PARENT_PIN -> verifyParentPin(ctx, extras)
                AppBridgePlan.M_PUT_UNREAD -> putUnread(ctx, extras ?: Bundle())
                else -> null
            }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun status(ctx: Context): Bundle {
        val signedIn = FirebaseAuth.getInstance().currentUser != null
        return Bundle().apply {
            putBoolean("signedIn", signedIn)
            putString("studentId", if (signedIn) Prefs.activeStudentId(ctx).orEmpty() else "")
        }
    }

    private fun putDay(ctx: Context, tool: AppBridgePlan.Tool, b: Bundle): Bundle {
        val date = b.getString("date")
        val uid = FirebaseAuth.getInstance().currentUser?.uid
        val used = runCatching { ScreenTime.statusMap(ctx)[date]?.keys.orEmpty() }.getOrDefault(emptySet())
        val today = LocalDate.now(Web22Plan.zone(ZoneId.systemDefault().id))
        val (day, why) = AppBridgePlan.checkDay(tool, b.getString("studentId"), date, b.getString("doc"), uid,
            Prefs.activeStudentId(ctx), used, today)
        if (day == null || uid == null) return answer(Web22Plan.resultFor(why), why)
        val db = FirebaseFirestore.getInstance()
        val ref = db.document(day.path)
        val at = Timestamp(Date(day.atMs))
        return try {
            val fits = Tasks.await(db.runTransaction { tx ->
                val snap = tx.get(ref)
                val doc = if (snap.exists()) snap.data.orEmpty() else null
                // Doc cap (800 KB, UTF-8) checked on the merged doc inside the transaction.
                val fields = AppBridgePlan.mergeFields(day, uid, doc, at, FieldValue.serverTimestamp(), FieldValue.serverTimestamp(),
                    latest = { old, new -> if (old is Timestamp && new is Timestamp && old > new) old else new }) ?: return@runTransaction false
                tx.set(ref, fields, SetOptions.merge())
                true
            }, 15, TimeUnit.SECONDS)
            if (fits != true) return answer(AppBridgePlan.DENIED, AppBridgePlan.WHY_TOO_LARGE)
            if (day.messages.isEmpty()) return answer(AppBridgePlan.OK, "")
            putMessages(db, day, uid)
        } catch (e: Exception) {
            // Offline / timeout / failure: nothing is written outside the transaction; the app keeps the day queued and retries.
            // permission_denied (device's parent not on this child's team) and an oversized doc are final: denied, never retried.
            val fe = (e.cause as? FirebaseFirestoreException) ?: (e as? FirebaseFirestoreException)
            if (fe?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) answer(AppBridgePlan.DENIED, "permission_denied")
            else if (fe?.code == FirebaseFirestoreException.Code.INVALID_ARGUMENT) answer(AppBridgePlan.DENIED, AppBridgePlan.WHY_TOO_LARGE)
            else answer(AppBridgePlan.ERROR, if (e is TimeoutException || fe?.code == FirebaseFirestoreException.Code.UNAVAILABLE) "offline" else "write_failed")
        }
    }

    /** Step 2: the details, createdBy parent only (rules). permission_denied = denied not_creator; offline/timeout = error, retried. */
    private fun putMessages(db: FirebaseFirestore, day: AppBridgePlan.Day, uid: String): Bundle = try {
        val batch = db.batch()
        for (m in day.messages)
            batch.set(db.document(m.path), AppBridgePlan.messageFields(day.tool, m, uid, FieldValue.serverTimestamp()) { Timestamp(Date(it)) })
        Tasks.await(batch.commit(), 15, TimeUnit.SECONDS)
        answer(AppBridgePlan.OK, "")
    } catch (e: Exception) {
        val fe = (e.cause as? FirebaseFirestoreException) ?: (e as? FirebaseFirestoreException)
        when {
            fe?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED -> answer(AppBridgePlan.DENIED, AppBridgePlan.WHY_NOT_CREATOR)
            fe?.code == FirebaseFirestoreException.Code.INVALID_ARGUMENT -> answer(AppBridgePlan.DENIED, AppBridgePlan.WHY_TOO_LARGE)
            else -> answer(AppBridgePlan.ERROR, if (e is TimeoutException || fe?.code == FirebaseFirestoreException.Code.UNAVAILABLE) "offline" else "write_failed")
        }
    }

    /**
     * 22 Text's current unread count (and optional latest sender label, never a message body).
     * Stored for the kiosk-drawn banner; the status bar stays off. The PIN / profile path is unused.
     */
    private fun putUnread(ctx: Context, extras: Bundle): Bundle {
        val count = extras.getInt("count", 0)
        val state = UnreadBanner.parse(count, extras.getString("sender"))
        UnreadStore.set(ctx, state)
        return answer(AppBridgePlan.OK, "")
    }

    /**
     * Is the typed PIN the signed-in parent's profile PIN (`profile/{uid}.pin`)? Answers only {result: ok|wrong|locked|no_pin|error,
     * lockedForMs}: see [ProfilePinCheck]. The PIN is never returned, logged or stored here. Serialized so parallel calls
     * can't dodge the strike count.
     */
    private fun verifyParentPin(ctx: Context, extras: Bundle?): Bundle {
        val a = synchronized(pinLock) {
            ProfilePinCheck.verify(extras?.getString("pin"), profileSource, PinAttempts(ctx), System.currentTimeMillis())
        }
        return Bundle().apply { putString("result", a.result); putLong("lockedForMs", a.lockedForMs) }
    }

    private val pinLock = Any()

    /** The kiosk's own Firebase session reads its own profile doc (rules: a uid may read profile/{uid}). */
    private val profileSource = object : ProfilePinCheck.Source {
        override fun uid(): String? = FirebaseAuth.getInstance().currentUser?.uid
        override fun read(uid: String): ProfilePinCheck.Read = try {
            val snap = Tasks.await(FirebaseFirestore.getInstance().collection("profile").document(uid).get(Source.SERVER), 10, TimeUnit.SECONDS)
            if (snap.exists() && snap.contains("pin")) ProfilePinCheck.Read.Pin(snap.get("pin")) else ProfilePinCheck.Read.None
        } catch (e: Exception) {
            val fe = (e.cause as? FirebaseFirestoreException) ?: (e as? FirebaseFirestoreException)
            if (fe?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) ProfilePinCheck.Read.None else ProfilePinCheck.Read.Error
        }
    }

    /** The bridge's own wrong-guess counter (private prefs), apart from the Parent Menu's. */
    private class PinAttempts(ctx: Context) : ProfilePinCheck.Attempts {
        private val p = ctx.getSharedPreferences("bridge_pin_attempts", Context.MODE_PRIVATE)
        override fun lockedForMs(now: Long) = (p.getLong("locked_until", 0) - now).coerceAtLeast(0)
        override fun state() = PinStore.Attempts(p.getInt("failures", 0), p.getInt("lockouts", 0))
        override fun save(state: PinStore.Attempts, lockedUntil: Long) {
            val e = p.edit().putInt("failures", state.failures).putInt("lockouts", state.lockouts)
            if (lockedUntil > 0) e.putLong("locked_until", lockedUntil)
            e.commit()
        }
    }

    // ---------------------------------------------------------------- request v1 (CA-12; BridgeRequest)
    private fun request(ctx: Context, caller: String, b: Bundle): Bundle {
        val rid = b.getString("rid")
        val out = try {
            val r = BridgeRequest.parse(b.getInt("v", 1), b.getString("type"), b.getString("params"), rid)
            BridgeRequest.ok(when (r.type) {
                BridgeRequest.GET_CURRENT_CHILD -> currentChild(ctx)
                BridgeRequest.GET_TOOL_INSTANCE -> toolInstance(ctx, caller, r.params)
                BridgeRequest.SEND_COMMAND -> sendCommand(ctx, caller, r.params)
                BridgeRequest.SET_TOOL_FLAG -> setToolFlag(ctx, caller, r.params)
                BridgeRequest.GET_TV_STATUS -> tvStatus(r.params)
                else -> commandResult(r.params)
            }, r.rid)
        } catch (f: BridgeRequest.Fail) {
            BridgeRequest.fail(f, rid)
        } catch (e: Exception) {
            BridgeRequest.fail(failOf(e), rid)
        }
        return Bundle().apply {
            putInt("v", out["v"] as Int); putBoolean("ok", out["ok"] as Boolean)
            putString("result", out["result"] as String); putString("error", out["error"] as String); putString("message", out["message"] as String)
            putString("rid", out["rid"] as String?)
        }
    }

    private fun failOf(e: Exception): BridgeRequest.Fail {
        val fe = (e.cause as? FirebaseFirestoreException) ?: (e as? FirebaseFirestoreException)
        return when {
            fe?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED -> BridgeRequest.Fail(BridgeRequest.E_DENIED, "Firestore denied it")
            e is TimeoutException || fe?.code == FirebaseFirestoreException.Code.UNAVAILABLE -> BridgeRequest.Fail(BridgeRequest.E_OFFLINE, "offline")
            else -> BridgeRequest.Fail(BridgeRequest.E_ERROR, e.javaClass.simpleName)
        }
    }

    private val zone: ZoneId get() = Web22Plan.zone(ZoneId.systemDefault().id)

    private fun json(v: Any?): JSONObject = BridgeRequest.toJson(v) { if (it is Timestamp) it.toDate().time else it.toString() } as? JSONObject ?: JSONObject()

    /** Server first; offline -> the cache, marked stale. null = no doc. */
    private fun read(path: String): Pair<JSONObject?, Boolean> {
        val ref = FirebaseFirestore.getInstance().document(path)
        return try {
            Tasks.await(ref.get(Source.SERVER), 10, TimeUnit.SECONDS).let { (if (it.exists()) json(it.data) else null) to false }
        } catch (e: Exception) {
            if (failOf(e).code != BridgeRequest.E_OFFLINE) throw e
            Tasks.await(ref.get(Source.CACHE), 5, TimeUnit.SECONDS).let { (if (it.exists()) json(it.data) else null) to true }
        }
    }

    private fun signedIn() { if (FirebaseAuth.getInstance().currentUser == null) throw BridgeRequest.Fail(BridgeRequest.E_DENIED, "the tablet is not signed in") }

    private fun currentChild(ctx: Context): JSONObject {
        signedIn()
        val sid = BridgeRequest.studentId(JSONObject(), Prefs.activeStudentId(ctx))
        val st = read("students/$sid").first ?: throw BridgeRequest.Fail(BridgeRequest.E_NOT_FOUND, "child not found")
        return JSONObject().put("studentId", sid).put("name", st.optString("name")).put("color", st.opt("color") ?: JSONObject.NULL).put("img", st.opt("img") ?: JSONObject.NULL)
    }

    private class Tool(val id: String, val sid: String, val student: JSONObject, val doc: JSONObject, val stale: Boolean, val access: JSONObject)

    /** The child's tool doc + the time left, from appAccess and today's TV time (BridgeRequest.usedTodayMs). */
    private fun tool(ctx: Context, caller: String, p: JSONObject): Tool {
        signedIn()
        val toolId = BridgeRequest.toolId(p, caller)
        val sid = BridgeRequest.studentId(p, Prefs.activeStudentId(ctx))
        val student = read("students/$sid").first ?: throw BridgeRequest.Fail(BridgeRequest.E_NOT_FOUND, "child not found")
        val (doc, stale) = read(BridgeRequest.toolPath(sid, toolId))
        if (doc == null) throw BridgeRequest.Fail(BridgeRequest.E_NOT_FOUND, "$toolId is not assigned to this child")
        val tvs = HashMap<String, JSONObject?>()
        doc.optJSONObject("tv")?.optJSONObject("targets")?.let { t ->
            for (k in t.keys()) {
                val path = t.optJSONObject(k)?.optString("path").orEmpty()
                tvs[k] = if (path.isEmpty()) null else runCatching { read(path).first?.optJSONObject("status") }.getOrNull()
            }
        }
        val now = System.currentTimeMillis()
        val dayStart = java.time.LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
        val tabletMs = (AppUsage.usedMinutes(ctx, toolId.removePrefix("app:"), sid, dayStart, now) * 60_000).toLong()
        val used = BridgeRequest.usedTodayMs(doc, sid, tvs, now, zone, tabletMs)
        val access = BridgeRequest.access(student.optJSONObject("appAccess")?.optJSONObject(BridgeRequest.accessKey(toolId)), toolId.removePrefix("app:"), sid, used, now, zone)
        if (doc.optBoolean("archived")) access.put("allowed", false).put("why", "archived").put("leftMs", 0)
        return Tool(toolId, sid, student, doc, stale, access)
    }

    private fun toolInstance(ctx: Context, caller: String, p: JSONObject): JSONObject {
        val t = tool(ctx, caller, p)
        val a = t.student.optJSONObject("appAccess")?.optJSONObject(BridgeRequest.accessKey(t.id))
        return JSONObject().put("toolId", t.id).put("studentId", t.sid).put("name", t.student.optString("name"))
            .put("archived", t.doc.optBoolean("archived")).put("off", a?.optBoolean("off") ?: false).put("stale", t.stale)
            .put("data", BridgeRequest.toolData(t.doc, System.currentTimeMillis(), zone)).put("access", t.access)
    }

    private fun sendCommand(ctx: Context, caller: String, p: JSONObject): JSONObject {
        signedIn()
        val target = BridgeRequest.target(p)
        val child = if (p.optString("studentId").isNotBlank()) tool(ctx, caller, p) else null
        if (child?.stale == true) throw BridgeRequest.Fail(BridgeRequest.E_OFFLINE, "offline")
        val now = System.currentTimeMillis()
        val cmd = BridgeRequest.stamp(p, caller, now, child?.let { it.sid to it.student.optString("name") }, child?.access)
        val map = jsonToMap(cmd)
        var via = "direct"
        try {
            Tasks.await(FirebaseFirestore.getInstance().document(target).update(mapOf("command" to map, "updatedOn" to FieldValue.serverTimestamp())), 10, TimeUnit.SECONDS)
        } catch (e: Exception) {
            val f = failOf(e)
            if (f.code != BridgeRequest.E_DENIED || !BridgeRequest.viaShare(target)) throw f
            postShare(target, cmd); via = "tvShare"     // a TV the parent controls through a share (Q7)
        }
        return JSONObject().put("id", cmd.getString("id")).put("sentAt", now).put("limitMs", cmd.opt("limitMs") ?: JSONObject.NULL).put("via", via)
    }

    /** A tool sets a boolean flag on its own instance for the current child (CA-12 follow-up; [ToolTrack]). Idempotent: no write when it already is. */
    private fun setToolFlag(ctx: Context, caller: String, p: JSONObject): JSONObject {
        signedIn()
        val f = BridgeRequest.flagReq(p, caller, Prefs.activeStudentId(ctx))
        val path = BridgeRequest.toolPath(f.studentId, f.toolId)
        val doc = read(path).first ?: throw BridgeRequest.Fail(BridgeRequest.E_NOT_FOUND, "${f.toolId} is not assigned to this child")
        val changed = !doc.has(f.name) || doc.opt(f.name) != f.value
        if (changed) Tasks.await(FirebaseFirestore.getInstance().document(path).update(mapOf(f.name to f.value)), 10, TimeUnit.SECONDS)
        if (f.name == ToolTrack.FLAG) {
            ToolTrack.set(ctx, f.studentId, f.toolId.removePrefix("app:"), f.value)
            if (changed) android.os.Handler(android.os.Looper.getMainLooper()).post { DeviceSync.enforce(ctx) }
        }
        return JSONObject().put("tool", f.toolId).put("studentId", f.studentId).put("name", f.name).put("value", f.value).put("changed", changed)
    }

    private fun postShare(target: String, cmd: JSONObject) {
        val user = FirebaseAuth.getInstance().currentUser ?: throw BridgeRequest.Fail(BridgeRequest.E_DENIED, "not signed in")
        val jwt = Tasks.await(user.getIdToken(false), 15, TimeUnit.SECONDS).token ?: throw BridgeRequest.Fail(BridgeRequest.E_DENIED, "no token")
        val c = URL(BridgeRequest.TV_SHARE_URL).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.connectTimeout = 10_000; c.readTimeout = 15_000; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(BridgeRequest.shareBody(target, cmd, jwt).toString().toByteArray()) }
            val code = c.responseCode
            val body = (if (code >= 400) c.errorStream else c.inputStream)?.use { String(it.readBytes()) }.orEmpty()
            if (code !in 200..299) throw BridgeRequest.Fail(if (code in 400..499) BridgeRequest.E_DENIED else BridgeRequest.E_ERROR,
                runCatching { JSONObject(body).optString("error") }.getOrNull()?.ifEmpty { null } ?: "tvShare $code")
        } catch (e: java.io.IOException) {
            throw BridgeRequest.Fail(BridgeRequest.E_OFFLINE, "offline")
        } finally { c.disconnect() }
    }

    /** AE-21 (Ryan t824u): the TV doc's status (a fixed subset, [BridgeRequest.tvStatus]); the same read as getCommandResult, read as the parent. */
    private fun tvStatus(p: JSONObject): JSONObject {
        signedIn()
        val (doc, stale) = read(BridgeRequest.target(p))
        if (doc == null) throw BridgeRequest.Fail(BridgeRequest.E_NOT_FOUND, "target not found")
        return BridgeRequest.tvStatus(doc.optJSONObject("status"), stale)
    }

    private fun commandResult(p: JSONObject): JSONObject {
        signedIn()
        val target = BridgeRequest.target(p)
        val id = p.optString("id").trim().ifEmpty { throw BridgeRequest.Fail(BridgeRequest.E_INVALID, "id is required") }
        val doc = read(target).first ?: throw BridgeRequest.Fail(BridgeRequest.E_NOT_FOUND, "target not found")
        return BridgeRequest.commandResult(doc.optJSONObject("status"), id)
    }

    private fun jsonToMap(o: JSONObject): Map<String, Any?> = o.keys().asSequence().associateWith { k -> unjson(o.get(k)) }
    private fun unjson(v: Any?): Any? = when (v) {
        JSONObject.NULL -> null
        is JSONObject -> jsonToMap(v)
        is org.json.JSONArray -> (0 until v.length()).map { unjson(v.get(it)) }
        else -> v
    }

    private fun answer(result: String, reason: String) = Bundle().apply { putString("result", result); putString("reason", reason) }
}
