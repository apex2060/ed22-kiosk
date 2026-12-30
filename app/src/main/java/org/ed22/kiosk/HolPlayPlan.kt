package org.ed22.kiosk

/**
 * House-tablet Install More (pure rules, JVM-tested).
 *
 * Allow-all applies only while a window opened by the house explorer `playWindow` command is open.
 * A page-bridge `kiosk.play.open` window stays on the narrow Play setup behavior.
 */
object HolPlayPlan {
    /** The stored house-command flag and the window still open. */
    fun allowAll(houseCommand: Boolean, playOpen: Boolean): Boolean = houseCommand && playOpen

    /** App hiding is released for a parent pause, or for a house Install More window. */
    fun hidePaused(maintenance: Boolean, houseAllowAll: Boolean): Boolean = maintenance || houseAllowAll

    /**
     * Lock-task list while a house Install More window is open: [base] plus every launchable package,
     * including ones the kiosk had hidden (those are absent from a normal launcher query until unhidden).
     */
    fun lockTaskPackages(base: List<String>, houseAllowAll: Boolean, launchers: Collection<String>, hidden: Collection<String>): List<String> {
        if (!houseAllowAll) return base
        return (base + launchers + hidden).filter { it.isNotBlank() }.distinct()
    }

    /** A house Install More window must not be interrupted by bringing the kiosk back. */
    fun holdKioskReturn(houseAllowAll: Boolean): Boolean = houseAllowAll
}
