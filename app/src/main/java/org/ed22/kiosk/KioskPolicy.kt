package org.ed22.kiosk

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.UserManager
import android.provider.Settings
import android.util.Log

/** Device-owner lockdown: lock task mode, home screen, status bar, restrictions and permission grants. */
object KioskPolicy {
    private const val TAG = "KioskPolicy"

    internal val RESTRICTIONS = listOf(
        UserManager.DISALLOW_SAFE_BOOT,
        UserManager.DISALLOW_FACTORY_RESET,
        UserManager.DISALLOW_ADD_USER,
        UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA,
        // No autofill service: keyboards stop offering saved passwords, whose "Manage passwords" entry opened
        // Google Password Manager inside the kiosk's lock task (see EscapeGuard).
        UserManager.DISALLOW_AUTOFILL,
        // No installing/removing certificates or credential storage, and no adding/removing accounts, while the kiosk
        // owns the screen. Lifted with the others when a parent pauses the kiosk.
        UserManager.DISALLOW_CONFIG_CREDENTIALS,
        UserManager.DISALLOW_MODIFY_ACCOUNTS,
    )

    val AUTO_GRANT = buildList {
        add(Manifest.permission.CAMERA)
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= 29) add(Manifest.permission.ACTIVITY_RECOGNITION)
        // Lets the lock screen list networks without turning location on. Not used to derive location.
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
    }

    /** Apps the kiosk may hand off to without leaving lock task mode (the file picker for uploads). */
    private val LOCK_TASK_EXTRAS = listOf(
        "com.google.android.documentsui",
        "com.android.documentsui",
    )

    /**
     * Lock-task UI flags. Home + power menu always; on Android 11+ also refuse in-task starts of
     * packages that are not allowlisted (Share sheet → Facebook was such a start on 0.1.239).
     */
    fun lockTaskFeatures(sdk: Int = Build.VERSION.SDK_INT): Int {
        var flags = DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS or DevicePolicyManager.LOCK_TASK_FEATURE_HOME
        if (sdk >= 30) flags = flags or DevicePolicyManager.LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK
        return flags
    }

    fun admin(ctx: Context) = ComponentName(ctx, KioskAdminReceiver::class.java)

    private fun dpm(ctx: Context) = ctx.getSystemService(DevicePolicyManager::class.java)

    fun isDeviceOwner(ctx: Context) = dpm(ctx).isDeviceOwnerApp(ctx.packageName)

    fun isLockTaskActive(ctx: Context) =
        ctx.getSystemService(ActivityManager::class.java).lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE

    /** Applies every device-owner policy. Safe to call repeatedly. */
    fun apply(ctx: Context) {
        if (!isDeviceOwner(ctx)) return
        val dpm = dpm(ctx)
        val admin = admin(ctx)
        setLockTaskPackages(ctx, DeviceSync.allowedPackages(ctx))
        if (Build.VERSION.SDK_INT >= 28) {
            // Keep the power menu so the device can still be restarted or turned off, and show the
            // system Home button (it returns to the kiosk, which is the home app; in the kiosk it resets
            // to the start page). Back works in lock task mode without a feature flag.
            // BLOCK_ACTIVITY_START_IN_TASK (API 30+): an allowed app may not open Facebook etc. inside its task.
            safely("lock task features") {
                dpm.setLockTaskFeatures(admin, lockTaskFeatures())
            }
        }
        safely("home activity") {
            val home = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            dpm.addPersistentPreferredActivity(admin, home, ComponentName(ctx, MainActivity::class.java))
        }
        safely("keyguard") { dpm.setKeyguardDisabled(admin, true) }
        safely("status bar") { dpm.setStatusBarDisabled(admin, true) }
        // While a parent's "Set up Google Play" window is open ([PlaySetupPlan]) the account restrictions are cleared.
        val (add, clear) = PlaySetupPlan.restrictions(RESTRICTIONS, PlaySetup.isOpen(ctx))
        add.forEach { r -> safely(r) { dpm.addUserRestriction(admin, r) } }
        clear.forEach { r -> safely(r) { dpm.clearUserRestriction(admin, r) } }
        safely("stay on while plugged in") {
            dpm.setGlobalSetting(admin, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, stayOnWhilePluggedInValue())
        }
        // Automatic date, time and time zone, so the allowed-apps rules can't be dodged by changing the clock.
        if (Build.VERSION.SDK_INT >= 30) {
            safely("auto time") { dpm.setAutoTimeEnabled(admin, true) }
            safely("auto time zone") { dpm.setAutoTimeZoneEnabled(admin, true) }
        } else {
            @Suppress("DEPRECATION")
            safely("auto time") { dpm.setAutoTimeRequired(admin, true) }
        }
        AUTO_GRANT.forEach { grantPermission(ctx, it) }
        safely("call watcher") { PhoneCalls.start(ctx) } // READ_PHONE_STATE was just granted
        safely("screen lock token") { ScreenLock.ensureToken(ctx) }
        // 22 Text as the SMS app, stock SMS apps hidden only once it holds the role (SmsRolePlan).
        safely("sms role") { SmsRole.ensure(ctx) }
        // POST_NOTIFICATIONS for 22 Text only when it is installed and cert-verified (SDK 33+).
        // The status bar stays disabled; this grant matters when a parent pauses the kiosk.
        safely("messages notifications") { grantMessagesNotifications(ctx) }
        // Hide / suspend apps the active child is not allowed to open (Share sheet escape, 0.1.239).
        safely("hide disallowed apps") { AppHide.apply(ctx) }
    }

    /** Lock task allowlist: this app, [LOCK_TASK_EXTRAS] and the apps the device doc currently allows. */
    fun setLockTaskPackages(ctx: Context, allowed: Collection<String>) {
        if (!isDeviceOwner(ctx)) return
        safely("lock task packages") {
            // Settings and Play services never get lock task, even if a parent allowed one (EscapeGuard.ALWAYS_BLOCKED).
            val playOpen = PlaySetup.isOpen(ctx)
            val base = (listOf(ctx.packageName) + LOCK_TASK_EXTRAS + AppHide.lockTaskHelpers(ctx) +
                EscapeGuard.lockTaskSafe(allowed) +
                // Calls (PhonePlan): Telecom and the in-call UI, only while a phone app is allowed.
                runCatching { PhoneCalls.lockTaskExtras(ctx, allowed) }.getOrDefault(emptyList())).distinct()
            // Family window: only Play and Google services. House window: every launchable app, so Install More can use the tablet.
            val packages = HolPlayPlan.lockTaskPackages(
                PlaySetupPlan.lockTaskPackages(base, playOpen),
                HolDevice.on(ctx),
                playOpen,
                runCatching { AppHide.launcherPackages(ctx) }.getOrDefault(emptyList()),
                AppHide.hiddenPackages(ctx),
            )
            dpm(ctx).setLockTaskPackages(admin(ctx), packages.toTypedArray())
        }
    }

    fun startLockTask(activity: Activity) {
        if (!isDeviceOwner(activity) || Prefs.isMaintenance(activity) || isLockTaskActive(activity)) return
        safely("start lock task") { activity.startLockTask() }
    }

    /** Lets a parent out: stops lock task and undoes the lockdown until the kiosk is reopened or the device reboots. */
    fun release(activity: Activity, kind: ParentPause.Kind = ParentPause.Kind.EXIT) {
        Prefs.startPause(activity, kind)
        Prefs.endPlaySetup(activity) // everything is cleared below; a Play setup window must not outlive the pause
        if (isLockTaskActive(activity)) safely("stop lock task") { activity.stopLockTask() }
        if (!isDeviceOwner(activity)) return
        safely("show hidden apps") { AppHide.release(activity) }
        val dpm = dpm(activity)
        val admin = admin(activity)
        safely("home activity") { dpm.clearPackagePersistentPreferredActivities(admin, activity.packageName) }
        safely("status bar") { dpm.setStatusBarDisabled(admin, false) }
        safely("keyguard") { dpm.setKeyguardDisabled(admin, false) }
        RESTRICTIONS.forEach { r -> safely(r) { dpm.clearUserRestriction(admin, r) } }
    }

    /** Fully removes device-owner status so the app can be uninstalled normally. */
    fun removeDeviceOwner(activity: Activity) {
        release(activity)
        if (isDeviceOwner(activity)) {
            safely("clear device owner") { dpm(activity).clearDeviceOwnerApp(activity.packageName) }
        }
    }

    fun grantPermission(ctx: Context, permission: String): Boolean {
        if (!isDeviceOwner(ctx)) return false
        return try {
            dpm(ctx).setPermissionGrantState(
                admin(ctx), ctx.packageName, permission, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not grant $permission", e)
            false
        }
    }

    /**
     * Grant POST_NOTIFICATIONS to 22 Text ([MessagesNotifyPlan]) when it is installed and signed
     * with its pinned cert. Never granted to an unverified or missing package. Status bar stays off.
     */
    fun grantMessagesNotifications(ctx: Context): Boolean {
        if (!isDeviceOwner(ctx)) return false
        val installed = try {
            ctx.packageManager.getPackageInfo(MessagesNotifyPlan.PKG, 0)
            true
        } catch (e: Exception) {
            false
        }
        val certs = if (installed) Web22Provider.certs(ctx, MessagesNotifyPlan.PKG) else emptySet()
        val why = SmsRolePlan.verified(installed, certs)
        if (!MessagesNotifyPlan.shouldGrant(Build.VERSION.SDK_INT, why)) return false
        return try {
            dpm(ctx).setPermissionGrantState(
                admin(ctx), MessagesNotifyPlan.PKG, Manifest.permission.POST_NOTIFICATIONS,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not grant POST_NOTIFICATIONS to Messages", e)
            false
        }
    }


    fun reboot(ctx: Context): Boolean {
        if (!isDeviceOwner(ctx)) return false
        dpm(ctx).reboot(admin(ctx))
        return true
    }

    /** The value [apply] writes for [Settings.Global.STAY_ON_WHILE_PLUGGED_IN] (AC, USB, and wireless). */
    fun stayOnWhilePluggedInValue(): String {
        val all = BatteryManager.BATTERY_PLUGGED_AC or BatteryManager.BATTERY_PLUGGED_USB or
            BatteryManager.BATTERY_PLUGGED_WIRELESS
        return all.toString()
    }

    /**
     * Clears stay-on-while-plugged so [sleepScreen] is not woken again by the charger.
     * Returns the previous value for [restoreStayOnWhilePluggedIn], or null if nothing was changed.
     * The unlocked kiosk calls apply() / restore, so this is not left at 0.
     */
    fun suspendStayOnWhilePluggedIn(ctx: Context): String? {
        if (!isDeviceOwner(ctx)) return null
        val key = Settings.Global.STAY_ON_WHILE_PLUGGED_IN
        val previous = Settings.Global.getString(ctx.contentResolver, key)
        val restore = if (previous.isNullOrEmpty()) stayOnWhilePluggedInValue() else previous
        if (restore == "0") return null
        return try {
            dpm(ctx).setGlobalSetting(admin(ctx), key, "0")
            restore
        } catch (e: Exception) {
            Log.w(TAG, "Could not suspend stay-on-while-plugged", e)
            null
        }
    }

    fun restoreStayOnWhilePluggedIn(ctx: Context, value: String) {
        if (!isDeviceOwner(ctx) || value.isEmpty()) return
        try {
            dpm(ctx).setGlobalSetting(admin(ctx), Settings.Global.STAY_ON_WHILE_PLUGGED_IN, value)
        } catch (e: Exception) {
            Log.w(TAG, "Could not restore stay-on-while-plugged", e)
        }
    }

    /**
     * Turns the screen off. Device owner only; [android.app.admin.DeviceAdminReceiver] already
     * requests force-lock. No lock flags are passed, and the keyguard is not changed, so a wake
     * does not skip the kiosk lock cover or ask for a credential the kiosk disabled.
     * `PowerManager.goToSleep` is not used: that permission is not granted to a device-owner app.
     * Returns false when this process cannot sleep the screen (there is no fake black cover).
     */
    fun sleepScreen(ctx: Context): Boolean {
        if (!isDeviceOwner(ctx)) return false
        return try {
            dpm(ctx).lockNow()
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "lockNow was not allowed", e)
            false
        } catch (e: Exception) {
            Log.w(TAG, "lockNow failed", e)
            false
        }
    }

    private inline fun safely(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "Policy step failed: $what", e)
        }
    }
}
