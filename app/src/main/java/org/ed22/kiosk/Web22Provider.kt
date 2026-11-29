package org.ed22.kiosk

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import com.google.android.gms.tasks.Tasks
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Date
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The 22 Web bridge, `content://org.ed22.kiosk.web22`, used only through ContentProvider.call():
 *  - `status`    -> {signedIn, studentId}  the child using the tablet ("" = parent mode / nobody)
 *  - `putDay`    {studentId, date, doc} -> {result: ok|queued|denied|error, reason}
 *                writes students/{studentId}/team/portfolio/activity/22web:browse:{date} as this kiosk's account
 *  - `siteToken` -> {token, uid}  an explorerAuth custom token for ed22.org pages in 22 Web (never logged)
 *  - `filterCheck` {body} -> {result: ok|error|denied, status}  POSTs 22 Web's filter-check/1 report to
 *                [Web22Plan.FILTER_URL] with this kiosk's JWT; 2xx = ok, anything else 22 Web retries
 * Every call is refused unless the calling uid is org.ed22.web22 signed with [Web22Plan.CERTS].
 * No logging beyond what the kiosk already reports.
 */
class Web22Provider : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val caller = Binder.getCallingUid()
        val pkgs = ctx.packageManager.getPackagesForUid(caller)?.toList().orEmpty()
        if (!Web22Plan.callerOk(pkgs) { certs(ctx, it) }) throw SecurityException("Only 22 Web can use this")
        val token = Binder.clearCallingIdentity()
        try {
            return when (method) {
                Web22Plan.M_STATUS -> status(ctx)
                Web22Plan.M_PUT_DAY -> putDay(ctx, extras ?: Bundle())
                Web22Plan.M_SITE_TOKEN -> siteToken(ctx)
                Web22Plan.M_FILTER_CHECK -> filterCheck(ctx, extras ?: Bundle())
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

    private fun putDay(ctx: Context, b: Bundle): Bundle {
        val date = b.getString("date")
        val used = runCatching { ScreenTime.statusMap(ctx)[date]?.keys.orEmpty() }.getOrDefault(emptySet())
        val (day, why) = Web22Plan.checkDay(b.getString("studentId"), date, b.getString("doc"),
            FirebaseAuth.getInstance().currentUser?.uid, Prefs.activeStudentId(ctx), used, LocalDate.now())
        if (day == null) return answer(Web22Plan.resultFor(why), why)
        val fields = HashMap(day.fields).apply { put("at", Timestamp(Date(day.atMs))) }
        return try {
            Tasks.await(FirebaseFirestore.getInstance().document(day.path).set(fields), 15, TimeUnit.SECONDS)
            answer(Web22Plan.OK, "")
        } catch (e: TimeoutException) {
            answer(Web22Plan.QUEUED, "offline") // kept in Firestore's local write queue and sent when online
        } catch (e: Exception) {
            val fe = (e.cause as? FirebaseFirestoreException) ?: (e as? FirebaseFirestoreException)
            if (fe?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) answer(Web22Plan.DENIED, "permission_denied")
            else answer(Web22Plan.ERROR, "write_failed")
        }
    }

    private fun jwt(): String? {
        val user = FirebaseAuth.getInstance().currentUser ?: return null
        return runCatching { Tasks.await(user.getIdToken(false), 20, TimeUnit.SECONDS).token }.getOrNull()
    }

    private fun filterCheck(ctx: Context, b: Bundle): Bundle {
        val (body, why) = Web22Plan.filterBody(b.getString("body"), Prefs.activeStudentId(ctx), DeviceSync.deviceDocId(ctx))
        if (body == null) return answer(Web22Plan.DENIED, why).apply { putInt("status", 0) }
        val jwt = jwt() ?: return answer(Web22Plan.ERROR, Web22Plan.WHY_NOT_SIGNED_IN).apply { putInt("status", 0) }
        return try {
            val c = URL(Web22Plan.FILTER_URL).openConnection() as HttpURLConnection
            try {
                c.requestMethod = "POST"; c.connectTimeout = 15_000; c.readTimeout = 30_000; c.doOutput = true
                Web22Plan.filterHeaders(jwt, Prefs.deviceId(ctx)).forEach { (k, v) -> c.setRequestProperty(k, v) }
                c.outputStream.use { it.write(body.toByteArray()) }
                val code = c.responseCode
                (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() }
                answer(if (code in 200..299) Web22Plan.OK else Web22Plan.ERROR, "http_$code").apply { putInt("status", code) }
            } finally { c.disconnect() }
        } catch (e: Exception) {
            answer(Web22Plan.ERROR, "network").apply { putInt("status", 0) }
        }
    }

    private fun siteToken(ctx: Context): Bundle {
        val user = FirebaseAuth.getInstance().currentUser ?: return Bundle()
        return try {
            val jwt = jwt() ?: return Bundle()
            val c = URL(EXPLORER_AUTH_URL).openConnection() as HttpURLConnection
            try {
                c.requestMethod = "POST"; c.connectTimeout = 15_000; c.readTimeout = 20_000; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(JSONObject().put("jwt", jwt).put("deviceId", Prefs.deviceId(ctx)).toString().toByteArray()) }
                if (c.responseCode !in 200..299) return Bundle()
                val t = JSONObject(c.inputStream.use { String(it.readBytes()) }).optString("token")
                if (t.isEmpty()) Bundle() else Bundle().apply { putString("token", t); putString("uid", user.uid) }
            } finally { c.disconnect() }
        } catch (e: Exception) { Bundle() }
    }

    private fun answer(result: String, reason: String) = Bundle().apply { putString("result", result); putString("reason", reason) }

    companion object {
        const val EXPLORER_AUTH_URL = "https://us.ed22.org/project/mobile/cloud/explorerAuth"

        /** SHA-256 of each signing certificate of [pkg] (lowercase hex). */
        fun certs(ctx: Context, pkg: String): Set<String> = try {
            val pm = ctx.packageManager
            val sigs = if (Build.VERSION.SDK_INT >= 28) {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
                if (info == null) emptyArray() else if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
            } else {
                @Suppress("DEPRECATION") pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures
            }
            sigs.orEmpty().map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
        } catch (e: Exception) { emptySet() }
    }
}
