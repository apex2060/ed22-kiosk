package org.ed22.kiosk

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import android.telecom.TelecomManager
import android.util.Log
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView

/**
 * Device-owner side of [AppHidePlan]: hides (or suspends) packages the active child is not allowed to
 * open, and puts them back when a parent pauses the kiosk, the Play window opens, or a package becomes
 * allowed. Safe to call repeatedly; every DevicePolicyManager step is guarded.
 */
object AppHide {
    private const val TAG = "AppHide"
    private const val FILE = "app_hide"
    private const val KEY_HIDDEN = "hiddenByUs"
    private const val KEY_SUSPENDED = "suspendedByUs"
    private const val SMS_FILE = "sms_role"
    private const val SMS_HIDDEN = "hiddenByUs"

    /** Packages this kiosk hid for allowed-apps enforcement (not including [SmsRole]'s stock SMS hides). */
    fun hiddenPackages(ctx: Context): Set<String> =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getStringSet(KEY_HIDDEN, emptySet()).orEmpty().toSet()

    /**
     * Extra lock-task packages so pickers, the Share sheet, permission prompts, cameras and the photo
     * picker still open after [KioskPolicy] blocks in-task starts of non-allowlisted activities.
     */
    fun lockTaskHelpers(ctx: Context): List<String> =
        (AppHidePlan.LOCK_TASK_SYSTEM + cameraPackages(ctx) + photoPackages(ctx)).distinct()

    /** Apply hide / unhide / suspend for the current policy. No-op when not device owner. */
    fun apply(ctx: Context) {
        val c = ctx.applicationContext
        if (!KioskPolicy.isDeviceOwner(c)) return
        runCatching { applyLocked(c) }.onFailure { Log.w(TAG, "apply failed", it) }
    }

    /** Parent pause or device-owner removal: show again every package we hid or suspended. */
    fun release(ctx: Context) {
        val c = ctx.applicationContext
        if (!KioskPolicy.isDeviceOwner(c)) return
        runCatching { applyLocked(c, forcePaused = true) }.onFailure { Log.w(TAG, "release failed", it) }
    }

    private fun applyLocked(ctx: Context, forcePaused: Boolean = false) {
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
        val admin = KioskPolicy.admin(ctx)
        val prefs = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val hiddenByUs = prefs.getStringSet(KEY_HIDDEN, emptySet()).orEmpty().toSet()
        val suspendedByUs = prefs.getStringSet(KEY_SUSPENDED, emptySet()).orEmpty().toSet()
        val smsHidden = ctx.getSharedPreferences(SMS_FILE, Context.MODE_PRIVATE)
            .getStringSet(SMS_HIDDEN, emptySet()).orEmpty().toSet()
        val paused = forcePaused || HolPlayPlan.hidePaused(Prefs.isMaintenance(ctx), HolDevice.on(ctx), PlaySetup.isOpen(ctx))
        val allowed = if (paused) emptySet() else DeviceSync.allowedPackages(ctx)
        val helpers = helpers(ctx)
        val keep = AppHidePlan.keep(ctx.packageName, allowed, helpers, PlaySetup.isOpen(ctx))
        val decision = AppHidePlan.decide(
            owner = true,
            paused = paused,
            candidates = candidates(ctx, hiddenByUs),
            keep = keep,
            hiddenByUs = hiddenByUs,
            smsHidden = smsHidden,
        )

        val hidden = HashSet(hiddenByUs)
        val hideFailed = HashSet<String>()
        for (pkg in decision.unhide) {
            val shown = runCatching { dpm.setApplicationHidden(admin, pkg, false) }.getOrDefault(false)
            if (shown || !installed(ctx, pkg)) hidden -= pkg
        }
        for (pkg in decision.hide) {
            val ok = runCatching { dpm.setApplicationHidden(admin, pkg, true) }.getOrDefault(false)
            if (ok) hidden += pkg else hideFailed += pkg
        }

        val suspended = HashSet(suspendedByUs)
        val toSuspend: Set<String>
        val toUnsuspend: Set<String>
        if (paused) {
            // Parent pause: lift every suspension we applied. Do not hide or suspend anything new.
            toSuspend = emptySet()
            toUnsuspend = suspended.toSet()
        } else {
            val wantHidden = (candidates(ctx, hidden) + hidden).filter { it !in keep && it !in AppHidePlan.NEVER_HIDE }.toSet()
            toSuspend = AppHidePlan.suspendFallback(hideFailed + (wantHidden - hidden), keep, suspended)
            toUnsuspend = AppHidePlan.unsuspend(suspended, wantHidden, hidden)
        }
        if (toSuspend.isNotEmpty()) {
            val failed = runCatching {
                dpm.setPackagesSuspended(admin, toSuspend.toTypedArray(), true)
            }.getOrDefault(toSuspend.toTypedArray())
            suspended += toSuspend - failed.toSet()
        }
        if (toUnsuspend.isNotEmpty()) {
            runCatching { dpm.setPackagesSuspended(admin, toUnsuspend.toTypedArray(), false) }
            suspended -= toUnsuspend
        }

        if (hidden != hiddenByUs) prefs.edit().putStringSet(KEY_HIDDEN, hidden).apply()
        if (suspended != suspendedByUs) prefs.edit().putStringSet(KEY_SUSPENDED, suspended).apply()
        if (decision.hide.isNotEmpty() || decision.unhide.isNotEmpty() || toSuspend.isNotEmpty() || toUnsuspend.isNotEmpty()) {
            Log.i(TAG, "hide ${decision.hide.size} unhide ${decision.unhide.size} suspend ${toSuspend.size} unsuspend ${toUnsuspend.size}")
        }
    }

    private fun installed(ctx: Context, pkg: String) = runCatching {
        ctx.packageManager.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
        true
    }.getOrDefault(false)

    /** Launchable packages, plus ones we hid (hidden apps drop out of the launcher query). */
    fun launcherPackages(ctx: Context): List<String> {
        val pm = ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = runCatching { pm.queryIntentActivities(launcher, 0) }.getOrDefault(emptyList())
            .map { it.activityInfo.packageName }
        return (found + hiddenPackages(ctx)).filter { it.isNotBlank() && it != ctx.packageName }.distinct()
    }

    /** Launchable apps, Share-sheet targets, and packages we already hid. */
    private fun candidates(ctx: Context, hiddenByUs: Set<String>): Set<String> {
        val pm = ctx.packageManager
        val out = HashSet<String>()
        fun collect(intent: Intent) {
            runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
                .forEach { out += it.activityInfo.packageName }
        }
        collect(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
        for (mime in listOf("*/*", "image/*", "text/plain", "video/*")) {
            collect(Intent(Intent.ACTION_SEND).setType(mime))
            collect(Intent(Intent.ACTION_SEND_MULTIPLE).setType(mime))
        }
        out += hiddenByUs
        out -= ctx.packageName
        return out
    }

    /** Keyboards, WebView, cameras, pickers, dialers: kept visible so allowed apps keep working. */
    private fun helpers(ctx: Context): Set<String> = buildSet {
        addAll(cameraPackages(ctx))
        addAll(photoPackages(ctx))
        addAll(imePackages(ctx))
        webViewPackage(ctx)?.let { add(it) }
        defaultDialer(ctx)?.let { add(it) }
        addAll(AppHidePlan.LOCK_TASK_SYSTEM)
    }

    private fun cameraPackages(ctx: Context): Set<String> {
        val pm = ctx.packageManager
        val actions = listOf(
            MediaStore.ACTION_IMAGE_CAPTURE,
            MediaStore.ACTION_VIDEO_CAPTURE,
            "android.media.action.IMAGE_CAPTURE_SECURE",
        )
        return actions.flatMap { action ->
            runCatching { pm.queryIntentActivities(Intent(action), 0) }.getOrDefault(emptyList())
        }.map { it.activityInfo.packageName }.toSet()
    }

    private fun photoPackages(ctx: Context): Set<String> {
        val pm = ctx.packageManager
        val intents = listOf(
            Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE),
            Intent(MediaStore.ACTION_PICK_IMAGES),
            Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE),
        )
        // Only the system / DocumentsUI / photo-picker packages, not every gallery a child could browse.
        val systemish = AppHidePlan.LOCK_TASK_SYSTEM.toSet() + setOf(
            "com.google.android.documentsui", "com.android.documentsui",
        )
        return intents.flatMap { intent ->
            runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
        }.map { it.activityInfo.packageName }.filter { it in systemish || it.contains("photopicker") || it.contains("documentsui") }
            .toSet()
    }

    private fun imePackages(ctx: Context): Set<String> = runCatching {
        ctx.getSystemService(InputMethodManager::class.java).inputMethodList.map { it.packageName }.toSet()
    }.getOrDefault(emptySet())

    private fun webViewPackage(ctx: Context): String? =
        if (Build.VERSION.SDK_INT >= 26) runCatching { WebView.getCurrentWebViewPackage()?.packageName }.getOrNull()
        else null

    private fun defaultDialer(ctx: Context): String? =
        runCatching { ctx.getSystemService(TelecomManager::class.java)?.defaultDialerPackage }.getOrNull()
}
