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
 *  - `verifyParentPin` {pin} -> {result: ok|wrong|locked|no_pin, lockedForMs}  is this the device's parent PIN? ([verifyParentPin])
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
        // any app signed with an Ed22 key may use the key-only methods (verifyParentPin).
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
     * Is the typed PIN the parent PIN of this device (Parent Menu PIN, [PinStore])? Answers only {result: ok|wrong|locked|no_pin,
     * lockedForMs}: the PIN is never returned, logged or stored. Same lockout as the Parent Menu (5 wrong in a row lock it
     * 1, 2, 4, 8, max 15 min; one shared budget, so the bridge is no easier to guess than the menu). Serialized so
     * parallel calls can't dodge the strike count.
     */
    private fun verifyParentPin(ctx: Context, extras: Bundle?): Bundle {
        val a = synchronized(pinLock) {
            val has = PinStore.hasPin(ctx)
            val locked = PinStore.lockoutRemainingMs(ctx)
            val typed = AppBridgePlan.pinInput(extras?.getString("pin"))
            val check = if (!has || locked > 0 || typed == null) null
                else runCatching { PinStore.verify(ctx, typed) }.getOrDefault(PinStore.Check.WRONG)
            AppBridgePlan.pinAnswer(has, if (check == PinStore.Check.LOCKED) PinStore.lockoutRemainingMs(ctx) else locked, check)
        }
        return Bundle().apply { putString("result", a.result); putLong("lockedForMs", a.lockedForMs) }
    }

    private val pinLock = Any()

    private fun answer(result: String, reason: String) = Bundle().apply { putString("result", result); putString("reason", reason) }
}
