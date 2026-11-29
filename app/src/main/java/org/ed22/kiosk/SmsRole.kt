package org.ed22.kiosk

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import android.util.Log

/** Runs [SmsRolePlan] with device-owner APIs. Safe to call repeatedly; every step is guarded. */
object SmsRole {
    private const val TAG = "SmsRole"
    private const val FILE = "sms_role"
    private const val KEY_HIDDEN = "hiddenByUs"
    private const val KEY_PREVIOUS = "previousDefault"

    @Volatile private var last: Map<String, Any?> = emptyMap()

    /** The last outcome for status.sms (empty until it ran). */
    fun status(): Map<String, Any?> = last

    private fun installed(pm: PackageManager, pkg: String) = runCatching {
        pm.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES); true
    }.getOrDefault(false)

    fun ensure(ctx: Context) {
        try {
            val c = ctx.applicationContext
            val pm = c.packageManager
            val dpm = c.getSystemService(DevicePolicyManager::class.java)
            val admin = KioskPolicy.admin(c)
            val owner = KioskPolicy.isDeviceOwner(c)
            val telephony = pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
            val p = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            val hiddenByUs = p.getStringSet(KEY_HIDDEN, emptySet()).orEmpty().toSet()
            val text = installed(pm, SmsRolePlan.PKG)
            val verify = SmsRolePlan.verified(text, if (text) Web22Provider.certs(c, SmsRolePlan.PKG) else emptySet())
            val before = runCatching { Telephony.Sms.getDefaultSmsPackage(c) }.getOrNull()
            if (before != null && before != SmsRolePlan.PKG && p.getString(KEY_PREVIOUS, null) == null)
                p.edit().putString(KEY_PREVIOUS, before).apply()
            if (SmsRolePlan.shouldSetDefault(owner, telephony, verify, before)) {
                runCatching { dpm.setDefaultSmsApplication(admin, SmsRolePlan.PKG) }.onFailure { Log.w(TAG, "setDefaultSmsApplication failed", it) }
            }
            val now = runCatching { Telephony.Sms.getDefaultSmsPackage(c) }.getOrNull()
            val stock = SmsRolePlan.STOCK.filter { installed(pm, it) }.toSet()
            val d = SmsRolePlan.decide(owner, telephony, verify, now, stock, p.getString(KEY_PREVIOUS, null), hiddenByUs)
            val hidden = HashSet(hiddenByUs)
            for (pkg in d.unhide) if (runCatching { dpm.setApplicationHidden(admin, pkg, false) }.getOrDefault(false) || !installed(pm, pkg)) hidden -= pkg
            for (pkg in d.hide) if (runCatching { dpm.setApplicationHidden(admin, pkg, true) }.getOrDefault(false)) hidden += pkg
            if (hidden != hiddenByUs) p.edit().putStringSet(KEY_HIDDEN, hidden).apply()
            last = SmsRolePlan.status(d, now, hidden)
        } catch (e: Exception) {
            Log.w(TAG, "SMS role step failed", e)
        }
    }
}
