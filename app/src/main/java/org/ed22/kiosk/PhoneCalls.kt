package org.ed22.kiosk

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log

/**
 * Device-owner side of [PhonePlan]: finds the dialer / in-call UI packages for the lock task allowlist and brings the in-call
 * screen to the front when a call rings or is placed (the status bar is off, so Android's own full-screen incoming-call
 * notification never shows).
 */
object PhoneCalls {
    private const val TAG = "PhoneCalls"
    private var started = false
    private var callback: Any? = null
    private val main = Handler(Looper.getMainLooper())

    fun hasTelephony(ctx: Context) = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)

    private fun defaultDialer(ctx: Context): String? =
        runCatching { ctx.getSystemService(TelecomManager::class.java)?.defaultDialerPackage }.getOrNull()

    /** Apps with an InCallService that provides the in-call screen (meta-data android.telecom.IN_CALL_SERVICE_UI), not Bluetooth's. */
    private fun inCallServices(ctx: Context): List<String> = runCatching {
        ctx.packageManager.queryIntentServices(Intent("android.telecom.InCallService"), PackageManager.GET_META_DATA)
            .mapNotNull { it.serviceInfo }
            .filter { it.metaData?.getBoolean("android.telecom.IN_CALL_SERVICE_UI", false) == true }
            .map { it.packageName }
    }.getOrDefault(emptyList())

    /** Extra lock task packages for calls (empty unless a phone app is allowed), see [PhonePlan.lockTaskExtras]. */
    fun lockTaskExtras(ctx: Context, allowed: Collection<String>): List<String> =
        PhonePlan.lockTaskExtras(hasTelephony(ctx), allowed, defaultDialer(ctx), inCallServices(ctx))

    private fun phoneAllowed(ctx: Context): Boolean =
        PhonePlan.phoneAllowed(hasTelephony(ctx), DeviceSync.allowedPackages(ctx), PhonePlan.dialers(defaultDialer(ctx), inCallServices(ctx)))

    /** Starts watching the call state (once). Needs READ_PHONE_STATE, which [KioskPolicy.AUTO_GRANT] grants to a device owner. */
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (started || !hasTelephony(app)) return
        if (app.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return
        val tm = app.getSystemService(TelephonyManager::class.java) ?: return
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) = onState(app, state)
                }
                tm.registerTelephonyCallback(app.mainExecutor, cb)
                callback = cb
            } else {
                @Suppress("DEPRECATION")
                val l = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) = onState(app, state)
                }
                @Suppress("DEPRECATION")
                tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
                callback = l
            }
            started = true
        } catch (e: Exception) {
            Log.w(TAG, "Could not watch call state", e)
        }
    }

    private fun onState(ctx: Context, state: Int) {
        if (!KioskPolicy.isDeviceOwner(ctx)) return
        val allowed = runCatching { phoneAllowed(ctx) }.getOrDefault(false)
        if (!PhonePlan.shouldShowInCall(state, allowed)) return
        // Lock task first (the in-call package must be allowed before it is started), then the in-call screen.
        runCatching { KioskPolicy.setLockTaskPackages(ctx, DeviceSync.allowedPackages(ctx)) }
        main.postDelayed({
            try {
                ctx.getSystemService(TelecomManager::class.java)?.showInCallScreen(false)
            } catch (e: Exception) {
                Log.w(TAG, "showInCallScreen failed", e)
            }
        }, 300)
    }
}
