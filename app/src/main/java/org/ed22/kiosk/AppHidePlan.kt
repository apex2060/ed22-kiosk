package org.ed22.kiosk

/**
 * Hide (or suspend) apps the active child is not allowed to use (pure rules, JVM-tested; [AppHide] applies them).
 *
 * Why lock task alone is not enough (Ethan / SM-G781U1, 0.1.239): Android's lock task mode blocks a
 * non-allowlisted package from starting a *new* task, but an allowlisted app may still start another
 * package's activity *inside its own task*. The system Share sheet is such an activity; tapping Facebook
 * then opened `com.facebook.katana` even though it was not in `policy.allowedApps`. EscapeGuard only
 * watches Little Explorer's own task, and the backstop only watches the app the kiosk itself launched,
 * so Facebook stayed in front and could offer saved passwords.
 *
 * Defense:
 *  - hide every launchable / share-target package that is not allowed right now and is not an essential
 *    helper (keyboard, WebView, camera, picker, chooser, dialer, Play services, …), so it cannot appear
 *    on a Share sheet or be started;
 *  - if hiding is refused (some preinstalled packages), suspend it instead;
 *  - on Android 11+ also set LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK so a leftover in-task start
 *    of a non-allowlisted activity is refused.
 *
 * Parent pause, device-owner removal, and a Play setup window unhide / unsuspend what this hid, except
 * stock SMS apps [SmsRole] is still keeping hidden. Hidden packages stay listed in `status.installedApps`.
 */
object AppHidePlan {
    /** Documented DevicePolicyManager lock-task feature bits (JVM tests cannot load the Android stubs' values). */
    const val FEATURE_HOME = 4
    const val FEATURE_GLOBAL_ACTIONS = 16
    const val FEATURE_BLOCK_IN_TASK = 64

    /** Same flags [KioskPolicy.lockTaskFeatures] writes: Home + power menu, and in-task blocking on API 30+. */
    fun lockTaskFeatures(sdk: Int): Int {
        var flags = FEATURE_GLOBAL_ACTIONS or FEATURE_HOME
        if (sdk >= 30) flags = flags or FEATURE_BLOCK_IN_TASK
        return flags
    }

    /**
     * System screens lock task must still be able to show once in-task starts of other packages are blocked:
     * the resolver / Share sheet, file picker, permission prompts, package installer, photo picker.
     */
    val LOCK_TASK_SYSTEM: List<String> = (
        EscapeGuard.IN_TASK_SYSTEM + listOf(
            "com.android.intentresolver",
            "com.google.android.intentresolver",
            "com.android.providers.media.module",
            "com.google.android.providers.media.module",
            "com.android.photopicker",
            "com.google.android.photopicker",
        )
    ).distinct()

    /**
     * Never hidden or suspended, even when a child is using the tablet: the kiosk, core OS, keyboards /
     * WebView hosts, telephony / emergency, Play services (hiding GMS bricks the device), Settings (a
     * parent pause opens Wi-Fi settings), Bluetooth / NFC, and the Ed22 packages [SmsRolePlan.NEVER_HIDE]
     * already protects. Camera, IME, picker and dialer packages discovered at runtime join [keep].
     */
    val NEVER_HIDE: Set<String> = SmsRolePlan.NEVER_HIDE + EscapeGuard.ALWAYS_BLOCKED + EscapeGuard.IN_TASK_SYSTEM +
        LOCK_TASK_SYSTEM + setOf(
            "com.android.systemui",
            "com.android.bluetooth",
            "com.android.nfc",
            "com.android.providers.settings",
            "com.android.providers.media",
            "com.android.webview",
            "com.google.android.webview",
            "com.android.inputmethod.latin",
            "com.google.android.inputmethod.latin",
            "com.samsung.android.honeyboard",
            "com.android.mms.service",
            "com.android.stk",
            "com.android.emergency",
            "com.google.android.networkstack",
            "com.android.networkstack",
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.google.android.packageinstaller",
            "com.android.packageinstaller",
            "com.android.captiveportallogin",
            "com.google.android.captiveportallogin",
            "com.android.shell",
            "com.android.externalstorage",
            "com.android.providers.downloads",
            "com.android.providers.downloads.ui",
            "com.android.vpndialogs",
            "com.android.keychain",
            "com.android.certinstaller",
            "com.google.android.gsf",
            "com.google.android.gsf.login",
            "com.google.android.partnersetup",
            "com.google.android.ext.services",
            "com.google.android.ext.shared",
            "com.android.hotspot2.osulogin",
            "org.ed22.web22",
        )

    data class Decision(val hide: Set<String>, val unhide: Set<String>)

    /**
     * Packages that must stay visible / launchable while the kiosk owns the screen.
     * [allowed] = apps allowed for the active child right now; [helpers] = cameras, IMEs, WebView,
     * dialers and other runtime discoveries; [playOpen] keeps the Play setup packages visible.
     */
    fun keep(
        ownPackage: String,
        allowed: Collection<String>,
        helpers: Collection<String>,
        playOpen: Boolean,
    ): Set<String> = buildSet {
        add(ownPackage)
        addAll(NEVER_HIDE)
        addAll(EscapeGuard.lockTaskSafe(allowed))
        addAll(helpers.filter { it.isNotBlank() })
        if (playOpen) addAll(PlaySetupPlan.PACKAGES)
    }

    /**
     * [owner] device owner; [paused] parent pause (Exit / Settings) — then every package we hid is shown
     * again except [smsHidden] (stock SMS apps [SmsRole] still wants hidden). [candidates] are launchable
     * or share-target packages plus anything we hid earlier. [keep] from [keep].
     */
    fun decide(
        owner: Boolean,
        paused: Boolean,
        candidates: Set<String>,
        keep: Set<String>,
        hiddenByUs: Set<String>,
        smsHidden: Set<String> = emptySet(),
    ): Decision {
        if (!owner) return Decision(emptySet(), emptySet())
        if (paused) return Decision(emptySet(), hiddenByUs - smsHidden)
        val visible = candidates + hiddenByUs
        val wantHidden = visible.filter { it.isNotBlank() && it !in keep && it !in NEVER_HIDE }.toSet()
        return Decision(hide = wantHidden - hiddenByUs, unhide = hiddenByUs - wantHidden)
    }

    /** Packages that should be suspended because hiding them failed, minus anything now kept or already suspended. */
    fun suspendFallback(hideFailed: Set<String>, keep: Set<String>, suspendedByUs: Set<String>): Set<String> =
        hideFailed.filter { it.isNotBlank() && it !in keep && it !in NEVER_HIDE }.toSet() - suspendedByUs

    /** Suspended packages to release: no longer wanted hidden, or hiding later succeeded. */
    fun unsuspend(suspendedByUs: Set<String>, stillHiddenWanted: Set<String>, hiddenNow: Set<String>): Set<String> =
        suspendedByUs.filter { it !in stillHiddenWanted || it in hiddenNow }.toSet()
}
