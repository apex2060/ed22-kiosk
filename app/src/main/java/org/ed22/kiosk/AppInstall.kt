package org.ed22.kiosk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Installs another app from an https APK link ([AppInstallPlan] has the rules). Shared by `policy.command installApp`
 * and `kiosk.apps.install()`. Download + checks run off the main thread; the install uses the same device-owner
 * PackageInstaller session as the self-updater ([Updater.installSession]). Progress goes to `status.appInstall`,
 * the `appInstall` event and (remote command only, when it ends) `status.remote`. No extra logging.
 */
object AppInstall {
    val listeners = mutableSetOf<(JSONObject) -> Unit>()

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    /** Called with the finished state of a remote-command flow (DeviceSync writes status.remote). */
    @Volatile var onRemoteDone: ((AppInstallPlan.State) -> Unit)? = null

    const val SOURCE_REMOTE = "remote"
    const val SOURCE_PAGE = "page"

    /** The stored flow (a stale running one is failed and saved first). */
    fun state(ctx: Context): AppInstallPlan.State? {
        val c = ctx.applicationContext
        val s = Prefs.appInstall(c)
        val e = AppInstallPlan.expire(s, System.currentTimeMillis())
        if (e != s && e != null) Prefs.setAppInstall(c, e)
        return e
    }

    /** Payload for kiosk.apps.installStatus(): the last flow, or {phase: ''} when none was ever started. */
    fun statusJson(ctx: Context): JSONObject = state(ctx)?.toJson()
        ?: JSONObject().put("id", "").put("at", 0).put("phase", "").put("ok", false).put("why", "")
            .put("package", "").put("versionCode", JSONObject.NULL).put("source", "")

    /** kiosk.apps.install(): parent view only, not on a House of Learning device. */
    fun startFromPage(ctx: Context, args: JSONObject): JSONObject {
        val c = ctx.applicationContext
        val now = System.currentTimeMillis()
        val pkg = args.optString("package")
        val gate = when {
            HolDevice.on(c) -> AppInstallPlan.WHY_HOL
            Prefs.activeStudentId(c) != null -> AppInstallPlan.WHY_NOT_PARENT
            else -> ""
        }
        if (gate.isNotEmpty()) return AppInstallPlan.fail(now.toString(), now, gate, pkg, null, SOURCE_PAGE).toJson()
        return start(c, args, now.toString(), SOURCE_PAGE).toJson()
    }

    /** policy.command installApp (already checked fresh and run-once by RemoteCommands.decide). */
    fun onCommand(ctx: Context, cmd: JSONObject, id: String): AppInstallPlan.State = start(ctx.applicationContext, cmd, id, SOURCE_REMOTE)

    /**
     * Validates and starts one install. A refusal before the download (bad request, protected app, not device owner, busy)
     * is returned as a failed state without replacing a running flow.
     */
    @Synchronized
    private fun start(c: Context, args: JSONObject, id: String, source: String): AppInstallPlan.State {
        val now = System.currentTimeMillis()
        val (req, why) = AppInstallPlan.parse(args)
        val pkg = args.optString("package")
        if (req == null) return refuse(c, AppInstallPlan.fail(id, now, why, pkg, null, source), save = !AppInstallPlan.busy(state(c), now))
        if (AppInstallPlan.busy(state(c), now)) return AppInstallPlan.fail(id, now, AppInstallPlan.WHY_BUSY, req.pkg, req.versionCode, source)
        if (!KioskPolicy.isDeviceOwner(c)) return refuse(c, AppInstallPlan.fail(id, now, AppInstallPlan.WHY_NOT_OWNER, req.pkg, req.versionCode, source), save = true)
        val s = AppInstallPlan.start(req, id, now, source)
        update(c, s)
        worker.execute { run(c, req, s) }
        return s
    }

    private fun refuse(c: Context, s: AppInstallPlan.State, save: Boolean): AppInstallPlan.State {
        if (save) update(c, s) else emit(s)
        if (s.source == SOURCE_REMOTE) onRemoteDone?.invoke(s)
        return s
    }

    private fun run(c: Context, req: AppInstallPlan.Request, start: AppInstallPlan.State) {
        var s = start
        fun step(next: AppInstallPlan.State) { s = next; update(c, next) }
        fun fail(why: String) { step(s.copy(at = System.currentTimeMillis(), phase = AppInstallPlan.Phase.FAILED, ok = false, why = why)); done(c, s) }
        val apk = File(c.cacheDir, "install-${req.pkg}.apk")
        val sha = try {
            Updater.download(URL(req.url), apk)
        } catch (e: IllegalArgumentException) {
            apk.delete(); return fail(if (e.message == "APK too large") AppInstallPlan.WHY_TOO_LARGE else AppInstallPlan.WHY_BAD_URL)
        } catch (e: Exception) {
            apk.delete(); return fail(AppInstallPlan.WHY_DOWNLOAD)
        }
        step(s.copy(at = System.currentTimeMillis(), phase = AppInstallPlan.Phase.VERIFY))
        val info = if (sha == req.sha256) archiveInfo(c, apk) else null
        val apkCode = info?.let { versionCode(it) } ?: 0L
        val installed = installedVersionCode(c, req.pkg)
        val why = AppInstallPlan.checkApk(req, sha, info?.packageName, apkCode, info?.let { certs(it) }.orEmpty(), installed)
        if (why.isNotEmpty()) { apk.delete(); return fail(why) }
        s = s.copy(versionCode = apkCode)
        if (AppInstallPlan.alreadyInstalled(apkCode, installed)) {
            apk.delete()
            step(s.copy(at = System.currentTimeMillis(), phase = AppInstallPlan.Phase.INSTALLED, ok = true, why = AppInstallPlan.WHY_ALREADY))
            return done(c, s)
        }
        step(s.copy(at = System.currentTimeMillis(), phase = AppInstallPlan.Phase.INSTALL))
        try {
            Updater.installSession(c, apk, req.pkg, Intent(c, AppInstallResultReceiver::class.java).putExtra(EXTRA_ID, s.id))
        } catch (e: Exception) {
            fail(AppInstallPlan.WHY_INSTALL_FAILED)
        }
    }

    /** PackageInstaller answered (see [AppInstallResultReceiver]). Ignored if another flow started meanwhile. */
    fun onResult(ctx: Context, id: String?, status: Int) {
        val c = ctx.applicationContext
        val s = Prefs.appInstall(c) ?: return
        if (s.id != id || s.phase in AppInstallPlan.TERMINAL) return
        val now = System.currentTimeMillis()
        val next = when (status) {
            PackageInstaller.STATUS_SUCCESS -> s.copy(at = now, phase = AppInstallPlan.Phase.INSTALLED, ok = true, why = "")
            PackageInstaller.STATUS_PENDING_USER_ACTION -> s.copy(at = now, phase = AppInstallPlan.Phase.FAILED, ok = false, why = AppInstallPlan.WHY_NEEDS_CONFIRM)
            else -> s.copy(at = now, phase = AppInstallPlan.Phase.FAILED, ok = false, why = AppInstallPlan.WHY_INSTALL_FAILED)
        }
        update(c, next)
        done(c, next)
    }

    private fun done(c: Context, s: AppInstallPlan.State) {
        if (s.source == SOURCE_REMOTE) main.post { onRemoteDone?.invoke(s) }
    }

    /** Save, tell the page, upload status (status.appInstall; status.installedApps too once the app is there). */
    private fun update(c: Context, s: AppInstallPlan.State) {
        Prefs.setAppInstall(c, s)
        emit(s)
        main.post { runCatching { DeviceSync.reportStatus(c) } }
    }

    private fun emit(s: AppInstallPlan.State) {
        val json = s.toJson()
        main.post { listeners.toList().forEach { runCatching { it(json) } } }
    }

    // --- package details ---

    @Suppress("DEPRECATION")
    private fun archiveInfo(c: Context, apk: File): PackageInfo? = runCatching {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        c.packageManager.getPackageArchiveInfo(apk.path, flags)
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun versionCode(p: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    private fun installedVersionCode(c: Context, pkg: String): Long? = runCatching {
        versionCode(c.packageManager.getPackageInfo(pkg, 0))
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun certs(p: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) {
            p.signingInfo?.apkContentsSigners
        } else p.signatures
        return sigs.orEmpty().map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    const val EXTRA_ID = "appInstallId"
}

/** Receives the PackageInstaller result for [AppInstall]. */
class AppInstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AppInstall.onResult(context, intent.getStringExtra(AppInstall.EXTRA_ID),
            intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE))
    }
}
