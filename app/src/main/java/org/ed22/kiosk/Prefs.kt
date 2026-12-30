package org.ed22.kiosk

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings

object Prefs {
    private const val FILE = "kiosk"
    private const val KEY_MAINTENANCE = "maintenance"
    private const val KEY_STUDENT = "studentId"
    private const val KEY_DOC_STUDENT = "docStudentId"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private const val KEY_PAUSE_KIND = "pauseKind"
    private const val KEY_PAUSE_AT = "pauseAt"

    /**
     * A parent's pause from the PIN menu is in force ([ParentPause.active]): every reclaim / return path checks this.
     * Ended when the parent comes back ([ParentPause.onEntry]), by a reboot, or (Settings pauses) after 15 minutes.
     */
    fun isMaintenance(ctx: Context) = ParentPause.active(pause(ctx), System.currentTimeMillis())

    /** The stored pause, or null. A pause saved by a build before the kinds existed counts as Exit. */
    fun pause(ctx: Context): ParentPause.State? {
        val p = prefs(ctx)
        if (!p.getBoolean(KEY_MAINTENANCE, false)) return null
        val kind = runCatching { ParentPause.Kind.valueOf(p.getString(KEY_PAUSE_KIND, null) ?: "EXIT") }.getOrDefault(ParentPause.Kind.EXIT)
        return ParentPause.State(kind, p.getLong(KEY_PAUSE_AT, 0L))
    }

    /** Starts a pause (synchronously saved, so a process restart right after still sees it). */
    fun startPause(ctx: Context, kind: ParentPause.Kind) {
        prefs(ctx).edit().putBoolean(KEY_MAINTENANCE, true).putString(KEY_PAUSE_KIND, kind.name)
            .putLong(KEY_PAUSE_AT, System.currentTimeMillis()).commit()
    }

    fun endPause(ctx: Context) {
        prefs(ctx).edit().putBoolean(KEY_MAINTENANCE, false).remove(KEY_PAUSE_KIND).remove(KEY_PAUSE_AT).commit()
    }

    private const val KEY_PLAY_UNTIL = "playSetupUntil"
    private const val KEY_PLAY_BOOT = "playSetupBoot"
    private const val KEY_PLAY_HOUSE_ALL = "playSetupHouseAll"

    /** The stored "Set up Google Play" window ([PlaySetupPlan]), or null. */
    fun playSetup(ctx: Context): PlaySetupPlan.State? {
        val p = prefs(ctx)
        val until = p.getLong(KEY_PLAY_UNTIL, 0L)
        return if (until > 0L) PlaySetupPlan.State(until, p.getInt(KEY_PLAY_BOOT, -1)) else null
    }

    /** Synchronously saved, so a process restart right after still sees it. [houseAllowAll] is set only by the house explorer `playWindow` command. */
    fun startPlaySetup(ctx: Context, s: PlaySetupPlan.State, houseAllowAll: Boolean = false) {
        val e = prefs(ctx).edit().putLong(KEY_PLAY_UNTIL, s.until).putInt(KEY_PLAY_BOOT, s.boot)
        if (houseAllowAll) e.putBoolean(KEY_PLAY_HOUSE_ALL, true) else e.remove(KEY_PLAY_HOUSE_ALL)
        e.commit()
    }

    /** True only while the current window was opened by the house explorer `playWindow` command. */
    fun housePlayAllowAll(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_PLAY_HOUSE_ALL, false)

    fun endPlaySetup(ctx: Context) {
        prefs(ctx).edit().remove(KEY_PLAY_UNTIL).remove(KEY_PLAY_BOOT).remove(KEY_PLAY_HOUSE_ALL).commit()
    }

    private const val KEY_APP_INSTALL = "appInstall"

    /** The last app install flow ([AppInstallPlan]), or null if none has been started. */
    fun appInstall(ctx: Context): AppInstallPlan.State? = runCatching {
        val o = org.json.JSONObject(prefs(ctx).getString(KEY_APP_INSTALL, null) ?: return null)
        AppInstallPlan.State(
            id = o.getString("id"), at = o.getLong("at"),
            phase = AppInstallPlan.Phase.fromWire(o.optString("phase")) ?: return null,
            ok = o.optBoolean("ok"), why = o.optString("why"), pkg = o.optString("package"),
            versionCode = if (o.isNull("versionCode")) null else o.optLong("versionCode"), source = o.optString("source"),
        )
    }.getOrNull()

    fun setAppInstall(ctx: Context, s: AppInstallPlan.State) {
        prefs(ctx).edit().putString(KEY_APP_INSTALL, s.toJson().toString()).commit()
    }

    private const val KEY_NEED = "requiresNeed"

    /** kiosk.policy.need: the unmet "must finish first" keys for a child today (RequiresPlan), replaced each time; per tablet. */
    fun need(ctx: Context): RequiresPlan.Need? = RequiresPlan.load(prefs(ctx).getString(KEY_NEED, null))

    fun setNeed(ctx: Context, n: RequiresPlan.Need) {
        prefs(ctx).edit().putString(KEY_NEED, n.toJson().toString()).commit()
    }

    /** The child using the tablet (null = parent mode), from kiosk.setActiveChild or the doc's activeStudentId. */
    fun activeStudentId(ctx: Context): String? = prefs(ctx).getString(KEY_STUDENT, null)

    fun setActiveStudentId(ctx: Context, studentId: String?) {
        prefs(ctx).edit().putString(KEY_STUDENT, studentId).commit()
    }

    /** The doc's activeStudentId last seen ("" = none, null = never seen), so only a change in the doc applies. */
    fun docStudentId(ctx: Context): String? = prefs(ctx).getString(KEY_DOC_STUDENT, null)

    fun setDocStudentId(ctx: Context, studentId: String?) {
        prefs(ctx).edit().putString(KEY_DOC_STUDENT, studentId ?: "").apply()
    }

    @SuppressLint("HardwareIds")
    fun deviceId(ctx: Context): String =
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
}
