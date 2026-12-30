package org.ed22.kiosk

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import org.json.JSONObject

/**
 * The Google Play setup window (pure rules, JVM-tested; stored by [Prefs], applied by [PlaySetup]).
 *
 * Why: Play can't sign in on a locked-down tablet. [KioskPolicy.RESTRICTIONS] forbids adding accounts and the
 * Google account screens (com.google.android.gms / gsf) are never allowed in lock task ([EscapeGuard.ALWAYS_BLOCKED]).
 * [kiosk.play.open] or `policy.command` `{type:'playWindow', minutes}` opens a short window in which only those
 * things are relaxed:
 *  - [RELAXED] user restrictions are cleared (all other restrictions stay),
 *  - [PACKAGES] are added to the lock-task list and are not reclaimed by [EscapeGuard.shouldReclaim].
 * There is no native menu or prompt: /mobile or /me decides when to open it (typically after the page's own parent
 * PIN). The window ends when the parent comes back to Little Explorer (Home, Back, recents), after the deadline,
 * on a Parent menu pause, or on a reboot. Anything unexpected reads as closed: every rule here fails toward locked.
 */
object PlaySetupPlan {
    const val VENDING = "com.android.vending"

    /** The packages Play sign-in and installs need; the only ones the window lets through lock task. */
    val PACKAGES = listOf("com.google.android.gms", "com.google.android.gsf", VENDING)

    /** The only user restrictions the window clears. */
    val RELAXED = listOf(UserManager.DISALLOW_MODIFY_ACCOUNTS, UserManager.DISALLOW_CONFIG_CREDENTIALS)

    const val DEFAULT_MINUTES = 15
    const val MAX_MINUTES = 60
    const val WINDOW_MS = DEFAULT_MINUTES * 60_000L

    /** [until] wall-clock deadline; [boot] Settings.Global.BOOT_COUNT when it was opened (-1 = unknown). */
    data class State(val until: Long, val boot: Int)

    data class Status(val open: Boolean, val deadline: Long?, val remainingMs: Long?) {
        fun toJson(): JSONObject = JSONObject()
            .put("open", open)
            .put("deadline", deadline ?: JSONObject.NULL)
            .put("remainingMs", remainingMs ?: JSONObject.NULL)
    }

    sealed class Command {
        data class Open(val minutes: Int) : Command()
        object Close : Command()
    }

    /** Open now: not past its deadline, not dated further ahead than [MAX_MINUTES], same boot. */
    fun open(s: State?, now: Long, boot: Int): Boolean {
        if (s == null) return false
        if (s.boot != boot) return false
        return now < s.until && s.until - now <= MAX_MINUTES * 60_000L
    }

    /** A stored window that is no longer open (expired, stale after a reboot, or clock-skewed): clear it and lock. */
    fun stale(s: State?, now: Long, boot: Int): Boolean = s != null && !open(s, now, boot)

    fun openMinutes(requested: Int?): Int = (requested ?: DEFAULT_MINUTES).coerceIn(1, MAX_MINUTES)

    fun deadline(now: Long, minutes: Int = DEFAULT_MINUTES): Long = now + openMinutes(minutes) * 60_000L

    fun status(s: State?, now: Long, boot: Int): Status {
        if (!open(s, now, boot)) return Status(false, null, null)
        val until = s!!.until
        return Status(true, until, (until - now).coerceAtLeast(0L))
    }

    /**
     * [playWindow] with [minutes] 0, or [playWindowClose], closes. [playWindow] otherwise opens (default 15, max 60).
     * Other types are ignored.
     */
    fun command(type: String?, minutes: Int?): Command? = when (type) {
        "playWindowClose" -> Command.Close
        "playWindow" -> if (minutes == 0) Command.Close else Command.Open(openMinutes(minutes))
        else -> null
    }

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
    val listeners = mutableSetOf<(JSONObject) -> Unit>()

    data class Result(val ok: Boolean, val why: String)

    private fun boot(ctx: Context): Int =
        Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun isOpen(ctx: Context): Boolean =
        PlaySetupPlan.open(Prefs.playSetup(ctx), System.currentTimeMillis(), boot(ctx))

    /** Allow-all only for a still-open window that the house explorer `playWindow` command opened. */
    fun houseAllowAll(ctx: Context): Boolean =
        HolPlayPlan.allowAll(Prefs.housePlayAllowAll(ctx), isOpen(ctx))

    fun status(ctx: Context): PlaySetupPlan.Status =
        PlaySetupPlan.status(Prefs.playSetup(ctx), System.currentTimeMillis(), boot(ctx))

    fun statusJson(ctx: Context): JSONObject = status(ctx).toJson()

    /** Opens or extends the window and starts Google Play. Throws if Play cannot be started; the kiosk stays locked. */
    fun open(ctx: Context, requestedMinutes: Int? = null): JSONObject {
        val r = openOrError(ctx, requestedMinutes)
        if (!r.ok) throw IllegalStateException(r.why)
        return statusJson(ctx)
    }

    /** `policy.command` playWindow / playWindowClose. */
    fun onCommand(ctx: Context, type: String?, minutes: Int?): Result = when (val op = PlaySetupPlan.command(type, minutes)) {
        is PlaySetupPlan.Command.Open ->
            if (HolDevice.on(ctx)) houseOpenOrError(ctx, op.minutes) else openOrError(ctx, op.minutes)
        PlaySetupPlan.Command.Close -> {
            close(ctx)
            Result(true, "")
        }
        null -> Result(false, "unknown play command")
    }

    private fun openOrError(ctx: Context, requestedMinutes: Int?): Result {
        val c = ctx.applicationContext
        val minutes = PlaySetupPlan.openMinutes(requestedMinutes)
        val intent = c.packageManager.getLaunchIntentForPackage(PlaySetupPlan.VENDING)
            ?: return Result(false, "Google Play isn't installed on this tablet.")
        if (KioskPolicy.isDeviceOwner(c)) {
            val now = System.currentTimeMillis()
            Prefs.startPlaySetup(c, PlaySetupPlan.State(PlaySetupPlan.deadline(now, minutes), boot(c)))
            KioskPolicy.apply(c)
            schedule(c, PlaySetupPlan.deadline(now, minutes))
        }
        val started = runCatching { c.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        if (!started) {
            close(c, bringKioskBack = false)
            return Result(false, "Could not open Google Play.")
        }
        emit(c)
        runCatching { DeviceSync.reportStatus(c) }
        return Result(true, "")
    }

    /**
     * House Install More: lift the kiosk first (unhide apps, lock-task allowlist, account restrictions,
     * web filter), then look for Play. A missing Play Store closes the window again so nothing stays open.
     */
    private fun houseOpenOrError(ctx: Context, requestedMinutes: Int?): Result {
        val c = ctx.applicationContext
        val minutes = PlaySetupPlan.openMinutes(requestedMinutes)
        if (KioskPolicy.isDeviceOwner(c)) {
            val now = System.currentTimeMillis()
            val until = PlaySetupPlan.deadline(now, minutes)
            // Flag first, so apply() unhides apps before the Play lookup below.
            Prefs.startPlaySetup(c, PlaySetupPlan.State(until, boot(c)), houseAllowAll = true)
            KioskPolicy.apply(c)
            runCatching { DnsFilter.refresh("house play window") }
            schedule(c, until)
        }
        val intent = c.packageManager.getLaunchIntentForPackage(PlaySetupPlan.VENDING)
        if (intent == null) {
            if (KioskPolicy.isDeviceOwner(c)) close(c, bringKioskBack = false)
            return Result(false, "Google Play isn't installed on this tablet.")
        }
        val started = runCatching { c.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        if (!started) {
            close(c, bringKioskBack = false)
            return Result(false, "Could not open Google Play.")
        }
        emit(c)
        runCatching { DeviceSync.reportStatus(c) }
        return Result(true, "")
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
     * [KioskPolicy.apply] (the kiosk starting, the watchdog) finds it closed and locks. Returns the closed status.
     */
    fun close(ctx: Context, bringKioskBack: Boolean = true): JSONObject {
        val c = ctx.applicationContext
        val liftedDns = Prefs.housePlayAllowAll(c)
        Prefs.endPlaySetup(c)
        runCatching { cancel(c) }
        if (KioskPolicy.isDeviceOwner(c) && !Prefs.isMaintenance(c)) {
            runCatching { KioskPolicy.apply(c) }
            if (liftedDns) runCatching { DnsFilter.refresh("play window closed") }
            if (bringKioskBack && !MainActivity.inForeground) runCatching { DeviceSync.returnToKiosk(c, "Google Play setup ended") }
        }
        emit(c)
        runCatching { DeviceSync.reportStatus(c) }
        return statusJson(c)
    }

    private fun emit(ctx: Context) {
        val json = statusJson(ctx)
        listeners.toList().forEach { runCatching { it(json) } }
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
}

/** Fires at the window's deadline (the watchdog also checks once a minute). */
class PlaySetupAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = PlaySetup.enforce(context)
}
