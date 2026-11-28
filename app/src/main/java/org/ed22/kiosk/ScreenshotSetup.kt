package org.ed22.kiosk

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import org.json.JSONObject

/**
 * Parent-PIN full-screen screenshot setup. Driven by `kiosk.setupScreenshots` and `policy.command setupScreenshots`.
 * No native menu or PIN prompt: the /mobile setup page owns the keypad and calls [tryGrant] after a correct PIN.
 */
object ScreenshotSetup {
    val listeners = mutableSetOf<(JSONObject) -> Unit>()

    data class Result(val ok: Boolean, val why: String)

    private val main = Handler(Looper.getMainLooper())
    private var pendingHome = false
    private var pendingPage = false

    fun status(ctx: Context): ScreenshotSetupPlan.Status =
        ScreenshotSetupPlan.status(Prefs.screenshotSetup(ctx), ShotService.ready)

    fun statusJson(ctx: Context): JSONObject = status(ctx).toJson()

    fun blocksLeave(ctx: Context): Boolean = ScreenshotSetupPlan.blocksLeave(Prefs.screenshotSetup(ctx))

    fun isOpen(ctx: Context): Boolean = ScreenshotSetupPlan.isOpen(Prefs.screenshotSetup(ctx))

    fun hidesCover(ctx: Context): Boolean = ScreenshotSetupPlan.hidesCover(Prefs.screenshotSetup(ctx))

    /** start() or the remote command. [id] defaults to now (epoch ms) for the JS helper. */
    fun start(ctx: Context, id: String? = null): JSONObject {
        val c = ctx.applicationContext
        val now = System.currentTimeMillis()
        val cmdId = id?.takeIf { it.isNotBlank() } ?: now.toString()
        onMain {
            RingDevice.wakeScreen(c, ScreenshotSetupPlan.WAKE_MS)
            if (!MainActivity.inForeground && !Prefs.isMaintenance(c)) DeviceSync.returnToKiosk(c, "screenshot setup")
            else if (MainActivity.current == null) DeviceSync.openKiosk(c)
            val s = ScreenshotSetupPlan.start(PinStore.hasPin(c), cmdId, now)
            save(c, s)
            if (s.phase == ScreenshotSetupPlan.Phase.PIN) {
                pendingHome = false
                pendingPage = true
                openPage(c)
                schedule(c, s)
            } else {
                pendingPage = false
                cancelAlarm(c)
            }
            report(c)
        }
        // The persisted state is written on the main thread just above; if we were already on main, it is visible.
        if (Looper.myLooper() == Looper.getMainLooper()) return statusJson(c)
        return ScreenshotSetupPlan.status(ScreenshotSetupPlan.start(PinStore.hasPin(c), cmdId, now), ShotService.ready).toJson()
    }

    /** For policy.command: starts the flow and acks whether it began (a missing PIN is a failed ack). */
    fun onCommand(ctx: Context, id: String?): Result {
        val json = start(ctx, id)
        val ok = json.optString("phase") == ScreenshotSetupPlan.Phase.PIN.wire
        return Result(ok, json.optString("why"))
    }

    /**
     * Post-PIN grant/enable. Writes phase `steps` when full screen is not on, or `on` when it is.
     * Does not enable anything unless a flow is in pin / steps / settings (the page treats this call as "PIN entered").
     */
    fun tryGrant(ctx: Context): JSONObject {
        val c = ctx.applicationContext
        val s = Prefs.screenshotSetup(c) ?: return statusJson(c)
        if (s.phase in ScreenshotSetupPlan.TERMINAL) return statusJson(c)
        if (Build.VERSION.SDK_INT >= ScreenshotPlan.FULL_SCREEN_SDK) {
            runCatching { KioskPolicy.grantPermission(c, Manifest.permission.WRITE_SECURE_SETTINGS) }
            runCatching { KioskPolicy.allowShotService(c) }
            runCatching { ShotService.enableSilently(c) }
        }
        val next = ScreenshotSetupPlan.afterTryGrant(s, System.currentTimeMillis(), ShotService.ready)
        save(c, next)
        schedule(c, next)
        // The page that called this is already the setup page: it shows the steps (or success) from this return and the
        // screenshotSetup event. Do not loadUrl it again: a reload restarts the page at the PIN keypad.
        if (ScreenshotSetupPlan.loadSetupUrlAfterTryGrant(next)) {
            pendingPage = true
            openPage(c)
        }
        report(c)
        MainActivity.current?.updateLockOverlay()
        return statusJson(c)
    }

    fun openAccessibility(ctx: Context): JSONObject = openSettings(ctx, accessibilityIntent(ctx))

    fun openAppInfo(ctx: Context): JSONObject = openSettings(ctx, appInfoIntent(ctx))

    fun cancel(ctx: Context): JSONObject {
        val c = ctx.applicationContext
        val s = Prefs.screenshotSetup(c) ?: return statusJson(c)
        val next = ScreenshotSetupPlan.afterCancel(s) ?: return statusJson(c)
        if (next == s && s.phase in ScreenshotSetupPlan.TERMINAL) return statusJson(c)
        if (next.phase == ScreenshotSetupPlan.Phase.CANCEL) {
            save(c, next)
            cancelAlarm(c)
            finishHome(c)
            report(c)
            MainActivity.current?.updateLockOverlay()
        }
        return statusJson(c)
    }

    /** PIN or post-PIN deadline: go home and write timeout. */
    fun enforce(ctx: Context) {
        val c = ctx.applicationContext
        val s = Prefs.screenshotSetup(c) ?: return
        val now = System.currentTimeMillis()
        if (!ScreenshotSetupPlan.pinTimeoutDue(s, now) && !ScreenshotSetupPlan.stepsTimeoutDue(s, now)) return
        timeout(c, s)
    }

    /** Reboot: do not resume a PIN gate; mark the in-progress flow timed out. */
    fun onBoot(ctx: Context) {
        val s = Prefs.screenshotSetup(ctx) ?: return
        if (s.phase in ScreenshotSetupPlan.TERMINAL) return
        pendingPage = false
        pendingHome = false
        save(ctx, ScreenshotSetupPlan.onTimeout(s))
        cancelAlarm(ctx)
        report(ctx)
    }

    /** MainActivity in front: open the setup page, or go home after a timeout/cancel/success. */
    fun onKioskInFront(activity: MainActivity) {
        enforce(activity)
        val s = Prefs.screenshotSetup(activity)
        if (s?.phase == ScreenshotSetupPlan.Phase.TIMEOUT || s?.phase == ScreenshotSetupPlan.Phase.CANCEL) {
            val bringHome = pendingHome
            pendingHome = false
            pendingPage = false // do not reopen the setup URL after Home / cancel
            val here = if (webViewIsReady(activity)) activity.webView.url.orEmpty() else ""
            // Leave the setup page once. Do not reload START_URL on later resumes, and never bounce back to setup.
            if (bringHome || "setup=screenshots" in here) activity.goHome()
            activity.updateLockOverlay() // restore a policy.locked cover now that hidesCover is false
            return
        }
        if (pendingPage || s?.phase == ScreenshotSetupPlan.Phase.PIN || s?.phase == ScreenshotSetupPlan.Phase.STEPS
            || s?.phase == ScreenshotSetupPlan.Phase.SETTINGS || s?.phase == ScreenshotSetupPlan.Phase.ON) {
            pendingPage = false
            if (webViewIsReady(activity)) {
                val here = activity.webView.url.orEmpty()
                // Stay on the setup page (including after Settings, so the page can show success).
                if (ScreenshotSetupPlan.loadSetupUrlOnKioskInFront(s, here)) {
                    activity.webView.loadUrl(ScreenshotSetupPlan.SETUP_URL)
                }
            }
        }
        activity.updateLockOverlay()
    }

    fun onShotReady(ctx: Context) {
        val c = ctx.applicationContext
        val s = Prefs.screenshotSetup(c) ?: return
        if (s.phase in ScreenshotSetupPlan.TERMINAL) return
        if (s.phase != ScreenshotSetupPlan.Phase.STEPS && s.phase != ScreenshotSetupPlan.Phase.SETTINGS && s.phase != ScreenshotSetupPlan.Phase.PIN) return
        // PIN gate is still up: a leftover connection is not "the parent just finished". Only steps/settings count.
        if (s.phase == ScreenshotSetupPlan.Phase.PIN) return
        val next = ScreenshotSetupPlan.onConnected(s)
        save(c, next)
        cancelAlarm(c)
        pendingPage = false
        report(c)
        DeviceSync.openKiosk(c)
    }

    private fun openSettings(ctx: Context, intent: Intent): JSONObject {
        val c = ctx.applicationContext
        val s = Prefs.screenshotSetup(c) ?: return statusJson(c)
        if (s.phase == ScreenshotSetupPlan.Phase.PIN) {
            // The page only offers these after tryGrant; if it calls one first, treat it as post-PIN.
            val stepped = ScreenshotSetupPlan.afterTryGrant(s, System.currentTimeMillis(), ShotService.ready)
            save(c, stepped)
            if (stepped.phase == ScreenshotSetupPlan.Phase.ON) {
                schedule(c, stepped)
                report(c)
                return statusJson(c)
            }
        } else if (s.phase in ScreenshotSetupPlan.TERMINAL) {
            return statusJson(c)
        }
        val activity = MainActivity.current
        if (activity == null) {
            pendingPage = true
            DeviceSync.openKiosk(c)
            return statusJson(c)
        }
        ShotService.setReturnAfterSetup(activity, true)
        KioskPolicy.release(activity, ParentPause.Kind.SETTINGS)
        val opened = runCatching { activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        if (!opened) {
            Prefs.endPause(activity)
            KioskPolicy.apply(activity)
            KioskPolicy.startLockTask(activity)
            val cur = Prefs.screenshotSetup(c) ?: s
            save(c, cur.copy(phase = ScreenshotSetupPlan.Phase.STEPS, ok = false, why = ScreenshotSetupPlan.WHY_BLOCKED))
            schedule(c, Prefs.screenshotSetup(c))
            report(c)
            return statusJson(c)
        }
        val next = ScreenshotSetupPlan.afterOpenSettings(Prefs.screenshotSetup(c) ?: s, System.currentTimeMillis())
        save(c, next)
        schedule(c, next)
        report(c)
        return statusJson(c)
    }

    private fun timeout(ctx: Context, s: ScreenshotSetupPlan.State) {
        val next = ScreenshotSetupPlan.onTimeout(s)
        save(ctx, next)
        cancelAlarm(ctx)
        finishHome(ctx)
        report(ctx)
        MainActivity.current?.updateLockOverlay()
    }

    private fun finishHome(ctx: Context) {
        pendingPage = false
        val a = MainActivity.current
        if (a != null && MainActivity.inForeground && !a.isFinishing) a.goHome()
        else {
            pendingHome = true
            if (!Prefs.isMaintenance(ctx)) DeviceSync.openKiosk(ctx)
        }
    }

    private fun openPage(ctx: Context) {
        val a = MainActivity.current
        if (a != null && webViewIsReady(a) && MainActivity.inForeground) {
            pendingPage = false
            a.webView.loadUrl(ScreenshotSetupPlan.SETUP_URL)
            a.updateLockOverlay()
        } else {
            pendingPage = true
        }
    }

    private fun webViewIsReady(a: MainActivity): Boolean = runCatching { a.webView }.isSuccess

    private fun save(ctx: Context, s: ScreenshotSetupPlan.State) = Prefs.setScreenshotSetup(ctx, s)

    private fun report(ctx: Context) {
        val json = statusJson(ctx)
        listeners.toList().forEach { runCatching { it(json) } }
        runCatching { DeviceSync.reportStatus(ctx) }
    }

    private fun accessibilityIntent(ctx: Context): Intent =
        if (Build.VERSION.SDK_INT >= 30) {
            Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                .putExtra(Intent.EXTRA_COMPONENT_NAME, ShotService.component(ctx))
        } else {
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        }

    private fun appInfoIntent(ctx: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))

    private fun alarm(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx, 0, Intent(ctx, ScreenshotSetupAlarmReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun schedule(ctx: Context, s: ScreenshotSetupPlan.State?) {
        val at = ScreenshotSetupPlan.alarmAt(s)
        val am = ctx.getSystemService(AlarmManager::class.java)
        if (at == null) {
            am.cancel(alarm(ctx))
            return
        }
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at + 500, alarm(ctx))
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at + 500, alarm(ctx))
        }
    }

    private fun cancelAlarm(ctx: Context) = ctx.getSystemService(AlarmManager::class.java).cancel(alarm(ctx))

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }
}

class ScreenshotSetupAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = ScreenshotSetup.enforce(context)
}
