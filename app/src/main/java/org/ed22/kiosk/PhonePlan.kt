package org.ed22.kiosk

/**
 * Phone calls inside lock task mode (AE-25, Ryan t811u: with the phone app allowed, calls could not be made or received).
 *
 * Why calls failed (reproduced on an Android 14 emulator with telephony, kiosk as device owner, the dialer allowed):
 *  - Outgoing: the dialer starts ACTION_CALL, which resolves to Telecom's `com.android.server.telecom/.components.UserCallActivity`.
 *    That package is not in the lock task allowlist, so Android refuses it ("Attempted Lock Task Mode violation") and no call is placed.
 *  - Incoming: Telecom shows the in-call screen through a full-screen-intent notification. The kiosk keeps the status bar disabled
 *    (so notification alerts, including full-screen intents, are off) and lock task has no LOCK_TASK_FEATURE_NOTIFICATIONS, so the
 *    phone rings but nothing appears that can answer it.
 *
 * Fix: while a phone app is allowed, the call system packages and the in-call UI packages join the lock task allowlist, and
 * [PhoneCalls] brings the in-call screen forward when a call rings or is placed. Pure (no Android) so it can be unit tested.
 */
object PhonePlan {
    /**
     * Telecom only (the ACTION_CALL trampoline UserCallActivity). `com.android.phone` is deliberately NOT here: it holds the exported
     * RadioInfo / BandMode, SIM PIN, FDN, call-forwarding and voicemail settings screens, which would open inside lock task if the
     * package were allowed (tested on the emulator). Calls do not need it: its ConnectionService is a service, not an activity.
     */
    val CALL_SYSTEM: List<String> = listOf("com.android.server.telecom")

    /** Dialers whose launcher entry a parent may allow, when the system cannot be asked (see [dialers]). */
    val KNOWN_DIALERS: Set<String> = setOf(
        "com.google.android.dialer", "com.android.dialer", "com.samsung.android.dialer",
        "com.samsung.android.incallui", "com.android.incallui",
    )

    /** Never added for calls (also `com.android.phone`, see [CALL_SYSTEM]), even if they register an InCallService (Bluetooth's, the "android" system package, SystemUI) or are blocked. */
    val NEVER: Set<String> = EscapeGuard.ALWAYS_BLOCKED + setOf("android", "com.android.systemui", "com.android.bluetooth", "com.android.phone")

    /** Every package that is a dialer or in-call UI: the default dialer, InCallService apps, and [KNOWN_DIALERS]. */
    fun dialers(defaultDialer: String?, inCallServices: Collection<String>): Set<String> =
        (KNOWN_DIALERS + inCallServices + listOfNotNull(defaultDialer?.takeIf { it.isNotBlank() }))
            .filter { it !in NEVER }.toSet()

    /** A phone app is allowed right now: telephony is present and an allowed package is a dialer / in-call UI. */
    fun phoneAllowed(hasTelephony: Boolean, allowed: Collection<String>, dialers: Set<String>): Boolean =
        hasTelephony && allowed.any { it in dialers }

    /**
     * Packages added to the lock task allowlist for calls: none unless [phoneAllowed]; then Telecom, the default
     * dialer and every InCallService app (the in-call screen may live in a different package than the launcher entry, e.g. Samsung).
     */
    fun lockTaskExtras(hasTelephony: Boolean, allowed: Collection<String>, defaultDialer: String?, inCallServices: Collection<String>): List<String> {
        val dialers = dialers(defaultDialer, inCallServices)
        if (!phoneAllowed(hasTelephony, allowed, dialers)) return emptyList()
        val inCall = (inCallServices + listOfNotNull(defaultDialer?.takeIf { it.isNotBlank() })).filter { it !in NEVER }
        return (CALL_SYSTEM + inCall).distinct()
    }

    /** Android call states (TelephonyManager.CALL_STATE_*): 0 idle, 1 ringing, 2 off hook (dialing or in a call). */
    fun shouldShowInCall(callState: Int, phoneAllowed: Boolean): Boolean = phoneAllowed && (callState == 1 || callState == 2)
}
