package org.ed22.kiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HolPlayPlanTest {
    private val play = PlaySetupPlan.VENDING
    private val facebook = "com.facebook.katana"
    private val own = "org.ed22.kiosk"

    @Test fun houseWindowAllowsEverythingOnlyWhileOpen() {
        assertTrue(HolPlayPlan.allowAll(house = true, playOpen = true))
        assertFalse(HolPlayPlan.allowAll(house = true, playOpen = false))
        assertFalse(HolPlayPlan.allowAll(house = false, playOpen = true))
        assertFalse(HolPlayPlan.allowAll(house = false, playOpen = false))
    }

    @Test fun houseWindowReleasesHidingAndFamilyWindowDoesNot() {
        assertTrue(HolPlayPlan.hidePaused(maintenance = false, house = true, playOpen = true))
        assertFalse(HolPlayPlan.hidePaused(maintenance = false, house = false, playOpen = true))
        assertTrue(HolPlayPlan.hidePaused(maintenance = true, house = false, playOpen = false))
        assertFalse(HolPlayPlan.hidePaused(maintenance = false, house = true, playOpen = false))
    }

    @Test fun closedHouseWindowHidesPlayAgain() {
        val keepClosed = AppHidePlan.keep(own, emptySet(), emptyList(), playOpen = false)
        val closed = AppHidePlan.decide(true, paused = false, candidates = setOf(play, facebook), keep = keepClosed, hiddenByUs = emptySet())
        assertTrue(play in closed.hide)
        val keepOpen = AppHidePlan.keep(own, emptySet(), emptyList(), playOpen = true)
        val familyOpen = AppHidePlan.decide(true, paused = false, candidates = setOf(play, facebook), keep = keepOpen, hiddenByUs = setOf(play, facebook))
        assertTrue(play in familyOpen.unhide)
        assertFalse(facebook in familyOpen.unhide)
        val houseOpen = AppHidePlan.decide(
            true,
            paused = HolPlayPlan.hidePaused(false, house = true, playOpen = true),
            candidates = setOf(play, facebook),
            keep = keepOpen,
            hiddenByUs = setOf(play, facebook),
        )
        assertEquals(setOf(play, facebook), houseOpen.unhide)
        assertTrue(houseOpen.hide.isEmpty())
    }

    @Test fun houseLockTaskAddsHiddenLaunchersAndClosingDropsThem() {
        val base = listOf(own, play)
        val open = HolPlayPlan.lockTaskPackages(base, house = true, playOpen = true, launchers = listOf(facebook), hidden = listOf(play))
        assertTrue(facebook in open)
        assertTrue(play in open)
        val closed = HolPlayPlan.lockTaskPackages(base, house = true, playOpen = false, launchers = listOf(facebook), hidden = listOf(play))
        assertEquals(base, closed)
        val family = HolPlayPlan.lockTaskPackages(base, house = false, playOpen = true, launchers = listOf(facebook), hidden = emptyList())
        assertEquals(base, family)
    }

    @Test fun houseWindowDoesNotReclaimAndDoesNotPullTheKioskBack() {
        assertFalse(HolPlayPlan.reclaim(houseAllowAll = true, wouldReclaim = true))
        assertTrue(HolPlayPlan.reclaim(houseAllowAll = false, wouldReclaim = true))
        assertTrue(HolPlayPlan.holdKioskReturn(house = true, playOpen = true))
        assertFalse(HolPlayPlan.holdKioskReturn(house = true, playOpen = false))
        assertFalse(HolPlayPlan.holdKioskReturn(house = false, playOpen = true))
    }

    @Test fun familyReclaimStillClosesOtherAppsDuringItsWindow() {
        assertTrue(EscapeGuard.shouldReclaim(facebook, own, emptySet(), false, true, playSetupOpen = true))
        assertFalse(EscapeGuard.shouldReclaim(facebook, own, emptySet(), false, true, playSetupOpen = true, houseAllowAll = true))
        assertFalse(EscapeGuard.shouldReclaim(play, own, emptySet(), false, true, playSetupOpen = true))
    }
}
