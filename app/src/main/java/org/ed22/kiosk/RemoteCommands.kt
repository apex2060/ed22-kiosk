package org.ed22.kiosk

import org.json.JSONObject

/** status.features and pure decisions for policy.command and the return to the kiosk (no Android calls, so they run in JVM tests). */
object RemoteCommands {
    /** openApp commands whose id (epoch ms) is older than this are ignored, so a tablet back online hours later doesn't open the app. */
    const val OPEN_APP_MAX_AGE_MS = 2 * 60_000L

    /** `status.features` (kept here so a JVM test can check it). /me sends openApp only when "openApp" is listed. */
    val FEATURES = listOf(
        // "Must finish first": rules[].requires gated by kiosk.policy.need (RequiresPlan).
        "requires",
        "rules", "ruleLimits", "strict", "localPolicy", "elsewhere", "appsUsageByChild", "appsEvent", "openApp",
        // kiosk.midi: USB / Bluetooth LE MIDI devices for pages (MidiBridge).
        "midi",
        // kiosk.ble + document-start navigator.bluetooth shim: generic Bluetooth LE GATT bridge (BleBridge).
        "ble",
        // openTool: the native app brings Little Explorer to the front; /mobile still opens the tool.
        "openToolFront",
        // status.log (recent device events) and status.lastExit {at, why}.
        "deviceLog",
        // policy.deviceTime: device-wide allowed hours + daily maximum per child (rest cover, 5-minute warning, status.deviceTime).
        "deviceTime",
        // Ring my device handled natively (policy.command ring / ringStop): /mobile skips its own web ring when this is listed.
        "ringNative",
        // policy.command clearScreenLock + status.screenLock {secure, tokenActive, lastChange, lastCleared}.
        "screenLock",
        // status.appUsageByChild entries carry lastMs (when the app was last used that day); launches under 15 s are left out of
        // the report (still counted for limits) (AppUsage).
        "usageLastUsed",
        // House of Learning device: visiting family's rules, kiosk.hol.end / setVisit / report, status.hol.
        "hol",
        // Web filter through Private DNS: policy.dns applied, status.dns reported (DnsPlan / DnsFilter).
        DnsPlan.FEATURE,
        // kiosk.play.open / policy.command playWindow: temporary Play sign-in window.
        "playWindow",
        // policy.command installApp / kiosk.apps.install: download an https APK, verify sha256 + package (+ pinned cert),
        // install silently as device owner; progress in status.appInstall (AppInstallPlan).
        AppInstallPlan.FEATURE,
        // kiosk.getQuickSettings + gated setters for /mobile's panel; the device doc's top-level quickSettings (QuickSettingsPlan).
        QuickSettingsPlan.FEATURE,
        // Remote setBrightness / setVolume / openUrl (same contract as the Linux agent and /me).
        RemoteControl.BRIGHTNESS, RemoteControl.VOLUME, RemoteControl.OPEN_URL,
        // policy.command update (/me "Check for update"): runs the self-updater check now (Updater), like the Linux agent.
        "update",
        // policy.command web22Snap: fetch one local 3-day WebP snapshot from 22 Web on demand into items/web22Snap.
        Web22Plan.SNAP_CMD,
        // policy.command web22Stream: start/stop 22 Web 1–2 fps viewport live stream over atfiliate-realtime.
        Web22Plan.STREAM_CMD,
        // policy.command web22Audit: stream one locally saved flagged audit image over atfiliate-realtime.
        Web22Plan.AUDIT_CMD,
    )

    /** Commands with an epoch-ms id that are only run while fresh and while the device is not locked. */
    val TIMED_TYPES = setOf("openApp", "openTool", "ring", "ringStop", "holLogout", "playWindow", "playWindowClose", AppInstallPlan.TYPE, "openUrl", Web22Plan.SNAP_CMD, Web22Plan.STREAM_CMD, Web22Plan.AUDIT_CMD)

    /** Timed commands that also run while the device is locked (a lost device must ring; the parent may want to see the lock screen;
     *  an install runs in the background and opens nothing). */
    val RING_TYPES = setOf("ring", "ringStop", "holLogout", AppInstallPlan.TYPE, Web22Plan.SNAP_CMD, Web22Plan.STREAM_CMD, Web22Plan.AUDIT_CMD)

    /** [run] = do it; [handled] = remember the id so it never runs again; [reason] for the log when not run. */
    data class Decision(val run: Boolean, val handled: Boolean, val reason: String)

    /** The command's id as a string, or null when there is none. */
    fun id(cmd: JSONObject?): String? = cmd?.opt("id")?.takeUnless { it == JSONObject.NULL }?.toString()

    /**
     * [lastId] = the id handled last (run-once-per-id). For openApp and openTool also: the id must be epoch ms no older than
     * [OPEN_APP_MAX_AGE_MS], the device not [locked], and (openApp only) the package allowed now ([isAllowed], the same check as launch()).
     */
    fun decide(cmd: JSONObject?, lastId: String?, nowMs: Long, locked: Boolean, isAllowed: (String) -> Boolean): Decision {
        val id = id(cmd) ?: return Decision(false, false, "no command")
        if (id == lastId) return Decision(false, false, "already handled")
        val type = cmd!!.optString("type")
        if (type !in TIMED_TYPES) return Decision(true, true, "")
        val sent = id.toLongOrNull() ?: return Decision(false, true, "id is not epoch ms")
        if (nowMs - sent > OPEN_APP_MAX_AGE_MS) return Decision(false, true, "too old (${(nowMs - sent) / 1000}s)")
        if (type in RING_TYPES) return Decision(true, true, "")
        if (locked) return Decision(false, true, "device is locked")
        // openTool: the page opens the tool (it dedupes by id); natively it only brings the kiosk to the front.
        // playWindow / playWindowClose: no package; dropped when locked or stale, same as openApp.
        if (type == "openTool" || type == "playWindow" || type == "playWindowClose") return Decision(true, true, "")
        if (type == "openUrl") {
            if (RemoteControl.openUrl(cmd) == null) return Decision(false, true, RemoteControl.WHY_URL)
            return Decision(true, true, "")
        }
        val pkg = cmd.optString("package")
        if (pkg.isBlank()) return Decision(false, true, "no package")
        if (!isAllowed(pkg)) return Decision(false, true, "$pkg is not allowed right now")
        return Decision(true, true, "")
    }

    /** openTool: bring the kiosk activity to the front only when it is not already there (the page does the rest). */
    fun bringToFront(type: String, kioskInFront: Boolean): Boolean = type == "openTool" && !kioskInFront

    /** switchChild / openTool run in the page (js.remote), which does not run while the screen sleeps (the screen-time cover sleeps it after 5 s): wake it first. */
    fun wakeForPage(type: String, screenOn: Boolean): Boolean = !screenOn && (type == "switchChild" || type == "openTool")

    /**
     * The packages that make enforce() send the tablet back to the kiosk: allowed before ([lastAllowed]) but not now,
     * plus the app in front ([openPkg], set by launch()) when it is no longer allowed. Empty = stay.
     */
    fun noLongerAllowed(lastAllowed: Set<String>?, allowed: Set<String>, openPkg: String?): Set<String> =
        lastAllowed?.minus(allowed).orEmpty() + listOfNotNull(openPkg?.takeIf { it !in allowed })
}
