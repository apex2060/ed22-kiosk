package org.ed22.kiosk

/**
 * 22 Text as the phone's SMS app (Ryan t650s3055: "Kiosk makes 22 Text the default SMS app and disables the stock SMS app").
 * Pure rules (JVM-tested); [SmsRole] runs them with device-owner APIs.
 *
 * Order, every time it runs (kiosk policy apply, after an app install, and with each status report):
 *  1. Only on a device-owner device with telephony.
 *  2. Only when 22 Text is installed AND verified: package [PKG] signed with a cert pinned in [AppBridgePlan.TOOLS].
 *  3. If it doesn't hold the SMS role yet: DevicePolicyManager.setDefaultSmsApplication.
 *  4. Only once Android CONFIRMS 22 Text is the default SMS app: hide (setApplicationHidden) the installed stock SMS apps
 *     ([STOCK] plus whatever held the role before), never anything in [NEVER_HIDE].
 *  5. If 22 Text is missing, unverified or the role change failed: hide nothing, and show again every app the kiosk hid,
 *     so the phone can always text.
 */
object SmsRolePlan {
    const val PKG = "org.ed22.text22"

    /** Known stock / preinstalled SMS apps. Only hidden when installed and 22 Text holds the role. */
    val STOCK = setOf(
        "com.google.android.apps.messaging",   // Google Messages
        "com.samsung.android.messaging",        // Samsung Messages
        "com.android.mms",                      // AOSP / many OEMs
        "com.android.messaging",                // AOSP Messaging
        "com.oneplus.mms",
        "com.motorola.messaging",
        "com.sonyericsson.conversations",
        "com.lge.message",
        "com.htc.sense.mms",
        "com.asus.message",
        "com.verizon.messaging.vzmsgs",         // Verizon Message+
    )

    /** Never hidden, whatever held the role before. */
    val NEVER_HIDE = setOf(
        PKG, "org.ed22.kiosk", "com.apex2060.softphone",
        "com.android.phone", "com.android.providers.telephony", "com.android.server.telecom",
        "com.google.android.dialer", "com.samsung.android.dialer", "com.android.dialer",
        "com.android.cellbroadcastreceiver", "com.google.android.cellbroadcastreceiver",   // emergency alerts
        "com.android.settings", "com.android.systemui", "android",
    )

    // why codes (status.sms.why)
    const val WHY_OK = ""
    const val WHY_NOT_OWNER = "not_device_owner"
    const val WHY_NO_TELEPHONY = "no_telephony"
    const val WHY_NOT_INSTALLED = "22text_not_installed"
    const val WHY_UNVERIFIED = "22text_cert_mismatch"
    const val WHY_ROLE_FAILED = "default_sms_failed"

    /** Installed AND signed with a pinned cert. [certs] = SHA-256 of 22 Text's signing certs (empty = not installed). */
    fun verified(installed: Boolean, certs: Set<String>, pinned: Set<String> = AppBridgePlan.pinnedCerts()[PKG].orEmpty()): String = when {
        !installed -> WHY_NOT_INSTALLED
        pinned.isEmpty() || certs.none { it.lowercase() in pinned } -> WHY_UNVERIFIED
        else -> WHY_OK
    }

    /** Step 3: ask for the role only on a device-owner phone with telephony, a verified 22 Text that isn't the default yet. */
    fun shouldSetDefault(owner: Boolean, telephony: Boolean, verifyWhy: String, currentDefault: String?): Boolean =
        owner && telephony && verifyWhy == WHY_OK && currentDefault != PKG

    data class Decision(val hide: Set<String>, val unhide: Set<String>, val why: String) {
        val ok get() = why == WHY_OK
    }

    /**
     * Steps 4-5, with [defaultNow] read AFTER any role change. [installedStock] = installed packages from [STOCK];
     * [previousDefault] = the role holder before 22 Text (also hidden); [hiddenByUs] = what the kiosk hid earlier.
     */
    fun decide(owner: Boolean, telephony: Boolean, verifyWhy: String, defaultNow: String?, installedStock: Set<String>,
               previousDefault: String?, hiddenByUs: Set<String>): Decision {
        val why = when {
            !owner -> WHY_NOT_OWNER
            !telephony -> WHY_NO_TELEPHONY
            verifyWhy != WHY_OK -> verifyWhy
            defaultNow != PKG -> WHY_ROLE_FAILED
            else -> WHY_OK
        }
        // Not a device owner: can't change visibility at all, so touch nothing.
        if (!owner) return Decision(emptySet(), emptySet(), why)
        if (why != WHY_OK) return Decision(emptySet(), hiddenByUs, why)
        val hide = (installedStock + listOfNotNull(previousDefault)).filter { it.isNotBlank() && it !in NEVER_HIDE }.toSet()
        return Decision(hide - hiddenByUs, hiddenByUs - hide, why)
    }

    /** status.sms */
    fun status(d: Decision, defaultNow: String?, hiddenNow: Set<String>): Map<String, Any?> = linkedMapOf(
        "ok" to d.ok, "why" to d.why, "default" to (defaultNow ?: ""), "hidden" to hiddenNow.sorted(),
    )
}
