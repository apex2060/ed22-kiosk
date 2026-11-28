package org.ed22.kiosk

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.os.UserManager
import android.widget.Toast

/**
 * The "Set up Google Play" window (pure rules, JVM-tested; stored by [Prefs], applied by [PlaySetup]).
 *
 * Why: Play can't sign in on a locked-down tablet. [KioskPolicy.RESTRICTIONS] forbids adding accounts and the
 * Google account screens (com.google.android.gms / gsf) are never allowed in lock task ([EscapeGuard.ALWAYS_BLOCKED]).
 * Behind the parent PIN, a parent can open a short window in which only those things are relaxed:
 *  - [RELAXED] user restrictions are cleared (all other restrictions stay),
 *  - [PACKAGES] are added to the lock-task list and are not reclaimed by [EscapeGuard.shouldReclaim].
 * The window ends when the parent comes back to Little Explorer (Home, Back, recents), after [WINDOW_MS], or on a
 * reboot. Anything unexpected reads as closed: every rule here fails toward locked.
 */
object PlaySetupPlan {
    /** The packages Play sign-in and installs need; the only ones the window lets through lock task. */
    val PACKAGES = listOf("com.google.android.gms", "com.google.android.gsf", "com.android.vending")

    /** The only user restrictions the window clears. */
    val RELAXED = listOf(UserManager.DISALLOW_MODIFY_ACCOUNTS, UserManager.DISALLOW_CONFIG_CREDENTIALS)

    const val WINDOW_MS = 15 * 60_000L

    /** [until] wall-clock deadline; [boot] Settings.Global.BOOT_COUNT when it was opened (-1 = unknown). */
    data class State(val until: Long, val boot: Int)

    /** Open now: not past its deadline, not dated further ahead than a window (clock set back), same boot. */
    fun open(s: State?, now: Long, boot: Int): Boolean {
        if (s == null) return false
        if (s.boot != boot) return false
        return now < s.until && s.until - now <= WINDOW_MS
    }

    /** A stored window that is no longer open (expired, stale after a reboot, or clock-skewed): clear it and lock. */
    fun stale(s: State?, now: Long, boot: Int): Boolean = s != null && !open(s, now, boot)

    fun deadline(now: Long): Long = now + WINDOW_MS

    /** [all] restrictions to (add, clear): while open the [RELAXED] ones are cleared and the rest still added. */
    fun restrictions(all: List<String>, open: Boolean): Pair<List<String>, List<String>> =
        if (!open) all to emptyList() else all.filter { it !in RELAXED } to all.filter { it in RELAXED }

    /** The lock-task list: [base] as is when closed, plus [PACKAGES] while open. */
    fun lockTaskPackages(base: List<String>, open: Boolean): List<String> =
        if (!open) base else (base + PACKAGES).distinct()

    /** [pkg] may stay in front of the kiosk instead of being reclaimed. */
    fun reclaimExempt(pkg: String?, open: Boolean): Boolean = open && pkg != null && pkg in PACKAGES
}

object PlaySetup {
    private const val VENDING = "com.android.vending"

    private fun boot(ctx: Context): Int =
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun isOpen(ctx: Context): Boolean =
        PlaySetupPlan.open(Prefs.playSetup(ctx), System.currentTimeMillis(), boot(ctx))

    /** The parent PIN, then [open]. Used by the bridge (`kiosk.play.setup()`); the Parent menu item is already behind it. */
    fun request(activity: MainActivity) = ParentMenu.prompt(activity) { open(it) }

    /** Opens the window (PIN already checked) and starts Google Play. A failure leaves the kiosk locked. */
    fun open(activity: MainActivity) {
        val intent = activity.packageManager.getLaunchIntentForPackage(VENDING)
        if (intent == null) {
            toast(activity, "Google Play isn't installed on this tablet.")
            return
        }
        if (KioskPolicy.isDeviceOwner(activity)) {
            val now = System.currentTimeMillis()
            Prefs.startPlaySetup(activity, PlaySetupPlan.State(PlaySetupPlan.deadline(now), boot(activity)))
            KioskPolicy.apply(activity)
            schedule(activity, PlaySetupPlan.deadline(now))
        }
        val started = runCatching { activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        if (!started) {
            close(activity)
            toast(activity, "Could not open Google Play.")
            return
        }
        toast(activity, "Google Play setup is open for 15 minutes. Press Home when you are done.")
    }

    /** Back in Little Explorer (any way): lock again. */
    fun onKioskInFront(ctx: Context) {
        if (Prefs.playSetup(ctx) != null) close(ctx)
    }

    /** The timeout, a stale window after a reboot or clock change: lock again. Cheap when nothing is stored. */
    fun enforce(ctx: Context) {
        if (PlaySetupPlan.stale(Prefs.playSetup(ctx), System.currentTimeMillis(), boot(ctx))) close(ctx)
    }

    /**
     * Ends the window. Idempotent. The stored window is cleared first, so even if applying the policy fails the next
     * [KioskPolicy.apply] (the kiosk starting, the watchdog) finds it closed and locks.
     */
    fun close(ctx: Context, bringKioskBack: Boolean = true) {
        val c = ctx.applicationContext
        Prefs.endPlaySetup(c)
        runCatching { cancel(c) }
        if (!KioskPolicy.isDeviceOwner(c) || Prefs.isMaintenance(c)) return
        runCatching { KioskPolicy.apply(c) }
        // Dropping gms/gsf/vending from the lock-task list removes their tasks; make sure the kiosk is what is left.
        if (bringKioskBack && !MainActivity.inForeground) runCatching { DeviceSync.returnToKiosk(c, "Google Play setup ended") }
    }

    private fun alarm(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx, 0, Intent(ctx, PlaySetupAlarmReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun schedule(ctx: Context, at: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at + 500, alarm(ctx))
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at + 500, alarm(ctx))
        }
    }

    private fun cancel(ctx: Context) = ctx.getSystemService(AlarmManager::class.java).cancel(alarm(ctx))

    private fun toast(ctx: Context, text: String) = Toast.makeText(ctx.applicationContext, text, Toast.LENGTH_LONG).show()
}

/** Fires at the window's deadline (the watchdog also checks once a minute). */
class PlaySetupAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = PlaySetup.enforce(context)
}
