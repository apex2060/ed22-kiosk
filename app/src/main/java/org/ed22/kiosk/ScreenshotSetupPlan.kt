package org.ed22.kiosk

import org.json.JSONObject

/**
 * Parent-PIN full-screen screenshot setup (pure rules, JVM-tested; stored by [Prefs], applied by [ScreenshotSetup]).
 *
 * start() / policy.command `setupScreenshots` opens [SETUP_URL] and waits behind the page's parent-PIN keypad.
 * After a correct PIN the page calls tryGrant(), which writes [Phase.STEPS] or [Phase.ON]. Timeouts and cancel
 * are owned here, not by the page.
 */
object ScreenshotSetupPlan {
    const val SETUP_URL = "https://us.ed22.org/mobile?headless=true&setup=screenshots"
    const val FEATURE = "setupScreenshots"
    const val PIN_MS = 5 * 60_000L
    const val STEPS_MS = ParentPause.SETTINGS_MAX_MS
    const val WAKE_MS = 3_000L

    const val WHY_NO_PIN = "No Service PIN is set"
    const val WHY_TIMEOUT = "Setup timed out; start it again from the device manager"
    const val WHY_BLOCKED = "Could not turn on full screen (the tablet may be blocking Accessibility for this app)"

    enum class Phase {
        PIN, STEPS, SETTINGS, ON, TIMEOUT, CANCEL, FAILED;

        val wire: String get() = name.lowercase()

        companion object {
            fun fromWire(s: String?): Phase? = entries.firstOrNull { it.wire == s }
        }
    }

    val TERMINAL = setOf(Phase.ON, Phase.TIMEOUT, Phase.CANCEL, Phase.FAILED)

    /** [pinAt] is when tryGrant first accepted the PIN; null until then. */
    data class State(
        val id: String,
        val at: Long,
        val phase: Phase,
        val ok: Boolean,
        val why: String,
        val pinAt: Long? = null,
    )

    /** Helper / event payload. [id] is also present so the page can correlate with the command. */
    data class Status(
        val id: String,
        val at: Long,
        val phase: String,
        val ok: Boolean,
        val why: String,
        val full: Boolean,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("at", at)
            .put("phase", phase)
            .put("ok", ok)
            .put("why", why)
            .put("full", full)

        fun toMap(): Map<String, Any> = mapOf(
            "id" to id, "at" to at, "phase" to phase, "ok" to ok, "why" to why, "full" to full,
        )
    }

    fun start(hasPin: Boolean, id: String, now: Long): State =
        if (!hasPin) State(id, now, Phase.FAILED, false, WHY_NO_PIN)
        else State(id, now, Phase.PIN, false, "")

    fun pinTimeoutDue(s: State?, now: Long): Boolean =
        s != null && s.phase == Phase.PIN && now - s.at >= PIN_MS

    fun stepsTimeoutDue(s: State?, now: Long): Boolean {
        if (s == null || s.phase != Phase.STEPS && s.phase != Phase.SETTINGS) return false
        val from = s.pinAt ?: s.at
        return now - from >= STEPS_MS
    }

    fun onTimeout(s: State): State = s.copy(phase = Phase.TIMEOUT, ok = false, why = WHY_TIMEOUT)

    /**
     * tryGrant after the page accepted the PIN: [Phase.ON] when [full] (ShotService already connected),
     * otherwise [Phase.STEPS]. Terminal states are left alone.
     */
    fun afterTryGrant(s: State, now: Long, full: Boolean): State {
        if (s.phase in TERMINAL) return s
        val pinAt = s.pinAt ?: now
        return if (full) s.copy(phase = Phase.ON, ok = true, why = "", pinAt = pinAt)
        else s.copy(phase = Phase.STEPS, ok = false, why = "", pinAt = pinAt)
    }

    /**
     * The page that called tryGrant is already on [SETUP_URL]. Reloading it would restart at the PIN keypad.
     * Home during steps still re-asks the PIN: onKioskInFront loads this URL only when it is not already showing.
     */
    fun loadSetupUrlAfterTryGrant(next: State): Boolean = false

    fun afterOpenSettings(s: State, now: Long): State {
        if (s.phase in TERMINAL) return s
        val pinAt = s.pinAt ?: now
        return s.copy(phase = Phase.SETTINGS, ok = false, why = "", pinAt = pinAt)
    }

    fun onConnected(s: State): State = s.copy(phase = Phase.ON, ok = true, why = "")

    /** Cancel from the PIN pad or the steps. Terminal states are left alone. */
    fun afterCancel(s: State): State? = when (s.phase) {
        in TERMINAL -> s
        else -> s.copy(phase = Phase.CANCEL, ok = false, why = "")
    }

    fun status(s: State?, full: Boolean): Status = if (s == null) {
        Status("", 0L, "", false, "", full)
    } else {
        Status(s.id, s.at, s.phase.wire, s.ok || (s.phase == Phase.ON && full), s.why, full || s.phase == Phase.ON)
    }

    /** True while the parent is in the flow: Back / Home should cancel() and go to the start page (never trap them here). */
    fun isOpen(s: State?): Boolean =
        s?.phase == Phase.PIN || s?.phase == Phase.STEPS || s?.phase == Phase.SETTINGS

    /** Kept so existing tests compile; always false — the setup view is leaveable. */
    fun blocksLeave(s: State?): Boolean = false

    /** Hide the device-locked / screen-time cover so the PIN and steps are visible. */
    fun hidesCover(s: State?): Boolean = s?.phase == Phase.PIN || s?.phase == Phase.STEPS

    /**
     * After cancel / timeout / Home, [updateLockOverlay] must show the lock cover again when the device
     * is actually locked. The cover stays hidden only while [hidesCover] is true.
     */
    fun showsLockCover(s: State?, locked: Boolean): Boolean = locked && !hidesCover(s)

    /**
     * onKioskInFront must not load [SETUP_URL] after the flow has ended (cancel / timeout).
     * Still loads it when the flow is in progress (or success, so the page can show Done) and the
     * current URL is not already the setup page.
     */
    fun loadSetupUrlOnKioskInFront(s: State?, currentUrl: String): Boolean {
        if (s == null || s.phase in TERMINAL && s.phase != Phase.ON) return false
        if (s.phase != Phase.PIN && s.phase != Phase.STEPS && s.phase != Phase.SETTINGS && s.phase != Phase.ON) return false
        return "setup=screenshots" !in currentUrl
    }

    fun alarmAt(s: State?): Long? = when (s?.phase) {
        Phase.PIN -> s.at + PIN_MS
        Phase.STEPS, Phase.SETTINGS -> (s.pinAt ?: s.at) + STEPS_MS
        else -> null
    }
}
