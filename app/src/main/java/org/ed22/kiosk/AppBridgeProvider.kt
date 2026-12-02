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

    private fun answer(result: String, reason: String) = Bundle().apply { putString("result", result); putString("reason", reason) }
}
