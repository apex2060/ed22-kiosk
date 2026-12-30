package org.ed22.kiosk

/**
 * House-tablet Install More (pure rules, JVM-tested).
 *
 * A house `playWindow` lifts the kiosk first, then looks for Google Play. Family tablets keep the
 * older window, which only unhides Play and the two account restrictions after the lookup.
 *
 * [allowAll] is true only while a house tablet's stored window is open, so a policy re-apply or a
 * visit start/end mid-window keeps the lift, and closing the window (deadline, close command,
 * return to the kiosk, reboot, or a missing Play Store) puts every restriction back.
 */
object HolPlayPlan {
    /** House tablet and the Play window is open: unhide every app, allow them in lock task, pause the web filter. */
    fun allowAll(house: Boolean, playOpen: Boolean): Boolean = house && playOpen

    /** App hiding is released for a parent pause, or for a house Play window. */
    fun hidePaused(maintenance: Boolean, house: Boolean, playOpen: Boolean): Boolean =
        maintenance || allowAll(house, playOpen)

    /**
     * Lock-task list while a house window is open: [base] plus every launchable package, including
     * ones the kiosk had hidden (those are absent from a normal launcher query until unhidden).
     */
    fun lockTaskPackages(base: List<String>, house: Boolean, playOpen: Boolean, launchers: Collection<String>, hidden: Collection<String>): List<String> {
        if (!allowAll(house, playOpen)) return base
        return (base + launchers + hidden).filter { it.isNotBlank() }.distinct()
    }

    /** While a house window is open, a foreign screen is left alone. Family windows still exempt only Play packages. */
    fun reclaim(houseAllowAll: Boolean, wouldReclaim: Boolean): Boolean = wouldReclaim && !houseAllowAll

    /** A house Play window must not be interrupted by bringing the kiosk back (visit end, policy, backstop). */
    fun holdKioskReturn(house: Boolean, playOpen: Boolean): Boolean = allowAll(house, playOpen)
}
