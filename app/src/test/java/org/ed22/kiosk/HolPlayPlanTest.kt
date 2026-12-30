package org.ed22.kiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HolPlayPlanTest {
    private val play = PlaySetupPlan.VENDING
    private val facebook = "com.facebook.katana"
    private val own = "org.ed22.kiosk"

    @Test fun allowAllNeedsTheHouseCommandFlagAndAnOpenWindow() {
        assertTrue(HolPlayPlan.allowAll(houseCommand = true, playOpen = true))
        assertFalse(HolPlayPlan.allowAll(houseCommand = true, playOpen = false))
        assertFalse(HolPlayPlan.allowAll(houseCommand = false, playOpen = true))
        assertFalse(HolPlayPlan.allowAll(houseCommand = false, playOpen = false))
    }

    @Test fun houseCommandReleasesHidingAndABridgeWindowDoesNot() {
        assertTrue(HolPlayPlan.hidePaused(maintenance = false, houseAllowAll = true))
        assertFalse(HolPlayPlan.hidePaused(maintenance = false, houseAllowAll = false))
        assertTrue(HolPlayPlan.hidePaused(maintenance = true, houseAllowAll = false))
    }

    @Test fun closedHouseWindowHidesPlayAgain() {
        val keepClosed = AppHidePlan.keep(own, emptySet(), emptyList(), playOpen = false)
        val closed = AppHidePlan.decide(true, paused = false, candidates = setOf(play, facebook), keep = keepClosed, hiddenByUs = emptySet())
        assertTrue(play in closed.hide)
        val keepOpen = AppHidePlan.keep(own, emptySet(), emptyList(), playOpen = true)
        val bridgeOpen = AppHidePlan.decide(true, paused = false, candidates = setOf(play, facebook), keep = keepOpen, hiddenByUs = setOf(play, facebook))
        assertTrue(play in bridgeOpen.unhide)
        assertFalse(facebook in bridgeOpen.unhide)
        val houseOpen = AppHidePlan.decide(
            true,
            paused = HolPlayPlan.hidePaused(false, houseAllowAll = true),
            candidates = setOf(play, facebook),
            keep = keepOpen,
            hiddenByUs = setOf(play, facebook),
        )
        assertEquals(setOf(play, facebook), houseOpen.unhide)
        assertTrue(houseOpen.hide.isEmpty())
    }

    @Test fun houseLockTaskAddsHiddenLaunchersAndABridgeWindowDoesNot() {
        val base = listOf(own, play)
        val open = HolPlayPlan.lockTaskPackages(base, houseAllowAll = true, launchers = listOf(facebook), hidden = listOf(play))
        assertTrue(facebook in open)
        assertTrue(play in open)
        val closed = HolPlayPlan.lockTaskPackages(base, houseAllowAll = false, launchers = listOf(facebook), hidden = listOf(play))
        assertEquals(base, closed)
    }

    @Test fun onlyTheHouseCommandHoldsTheKioskReturn() {
        assertTrue(HolPlayPlan.holdKioskReturn(houseAllowAll = true))
        assertFalse(HolPlayPlan.holdKioskReturn(houseAllowAll = false))
    }

    @Test fun bridgeWindowStillClosesOtherApps() {
        assertTrue(EscapeGuard.shouldReclaim(facebook, own, emptySet(), false, true, playSetupOpen = true))
        assertFalse(EscapeGuard.shouldReclaim(facebook, own, emptySet(), false, true, playSetupOpen = true, houseAllowAll = true))
        assertFalse(EscapeGuard.shouldReclaim(play, own, emptySet(), false, true, playSetupOpen = true))
    }
}
