package org.ed22.kiosk

import android.os.UserManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaySetupTest {
    private val now = 1_000_000_000_000L
    private val boot = 7
    private fun opened(at: Long = now, b: Int = boot) = PlaySetupPlan.State(PlaySetupPlan.deadline(at), b)

    @Test fun nothingStoredIsClosed() {
        assertFalse(PlaySetupPlan.open(null, now, boot))
        assertFalse(PlaySetupPlan.stale(null, now, boot))
    }

    @Test fun openUntilTheDeadline() {
        val s = opened()
        assertTrue(PlaySetupPlan.open(s, now, boot))
        assertTrue(PlaySetupPlan.open(s, now + PlaySetupPlan.WINDOW_MS - 1, boot))
        assertFalse(PlaySetupPlan.stale(s, now + 1_000, boot))
    }

    @Test fun windowIsFifteenMinutes() = assertEquals(15 * 60_000L, PlaySetupPlan.WINDOW_MS)

    @Test fun expiresAtTheDeadline() {
        val s = opened()
        assertFalse(PlaySetupPlan.open(s, now + PlaySetupPlan.WINDOW_MS, boot))
        assertFalse(PlaySetupPlan.open(s, now + PlaySetupPlan.WINDOW_MS + 60_000, boot))
        assertTrue(PlaySetupPlan.stale(s, now + PlaySetupPlan.WINDOW_MS, boot))
    }

    @Test fun aClockSetBackDoesNotKeepItOpen() {
        // Opened, then the clock moved back a day: the deadline is far more than a window ahead, so it reads closed.
        val s = opened()
        assertFalse(PlaySetupPlan.open(s, now - 24 * 3_600_000L, boot))
        assertTrue(PlaySetupPlan.stale(s, now - 24 * 3_600_000L, boot))
    }

    @Test fun aRebootClosesIt() {
        val s = opened()
        assertFalse(PlaySetupPlan.open(s, now + 1_000, boot + 1))
        assertTrue(PlaySetupPlan.stale(s, now + 1_000, boot + 1))
    }

    @Test fun anUnknownBootCountStillExpiresByTime() {
        val s = opened(b = -1)
        assertTrue(PlaySetupPlan.open(s, now + 1_000, -1))
        assertFalse(PlaySetupPlan.open(s, now + PlaySetupPlan.WINDOW_MS, -1))
    }

    @Test fun lockTaskListWithoutTheWindowHasNoPlayPackages() {
        val base = listOf("org.ed22.kiosk", "com.example.game")
        assertEquals(base, PlaySetupPlan.lockTaskPackages(base, open = false))
        PlaySetupPlan.PACKAGES.forEach { assertFalse(it in PlaySetupPlan.lockTaskPackages(base, open = false)) }
    }

    @Test fun lockTaskListWithTheWindowAddsExactlyThePlayPackages() {
        val base = listOf("org.ed22.kiosk", "com.example.game")
        val list = PlaySetupPlan.lockTaskPackages(base, open = true)
        assertEquals(base + listOf("com.google.android.gms", "com.google.android.gsf", "com.android.vending"), list)
        assertEquals(list.distinct(), list)
        assertEquals(list, PlaySetupPlan.lockTaskPackages(list, open = true))
    }

    @Test fun settingsIsNeverAddedByTheWindow() {
        val list = PlaySetupPlan.lockTaskPackages(listOf("org.ed22.kiosk"), open = true)
        assertFalse("com.android.settings" in list)
        assertEquals(3, PlaySetupPlan.PACKAGES.size)
    }

    @Test fun closedWindowKeepsEveryRestriction() {
        val (add, clear) = PlaySetupPlan.restrictions(KioskPolicy.RESTRICTIONS, open = false)
        assertEquals(KioskPolicy.RESTRICTIONS, add)
        assertTrue(clear.isEmpty())
        assertTrue(UserManager.DISALLOW_MODIFY_ACCOUNTS in add && UserManager.DISALLOW_CONFIG_CREDENTIALS in add)
    }

    @Test fun openWindowClearsOnlyTheTwoAccountRestrictions() {
        val (add, clear) = PlaySetupPlan.restrictions(KioskPolicy.RESTRICTIONS, open = true)
        assertEquals(listOf(UserManager.DISALLOW_MODIFY_ACCOUNTS, UserManager.DISALLOW_CONFIG_CREDENTIALS).sorted(), clear.sorted())
        assertEquals(KioskPolicy.RESTRICTIONS.size - 2, add.size)
        assertTrue(add.none { it in clear })
        assertTrue(UserManager.DISALLOW_FACTORY_RESET in add && UserManager.DISALLOW_SAFE_BOOT in add)
    }

    @Test fun relaxedRestrictionsAreRealOnes() {
        assertTrue(KioskPolicy.RESTRICTIONS.containsAll(PlaySetupPlan.RELAXED))
        assertEquals(2, PlaySetupPlan.RELAXED.size)
    }

    @Test fun reclaimLeavesOnlyPlayPackagesWhileOpen() {
        fun reclaim(top: String, open: Boolean) = EscapeGuard.shouldReclaim(top, "org.ed22.kiosk", emptySet(), false, true, playSetupOpen = open)
        PlaySetupPlan.PACKAGES.forEach {
            assertFalse("$it open", reclaim(it, true))
            assertTrue("$it closed", reclaim(it, false))
        }
        assertTrue(reclaim("com.android.settings", true))
        assertTrue(reclaim("com.android.chrome", true))
    }

    @Test fun reclaimDefaultsToLocked() {
        assertTrue(EscapeGuard.shouldReclaim("com.google.android.gms", "org.ed22.kiosk", emptySet(), false, true))
    }

    @Test fun reclaimExemptNeedsAnOpenWindowAndAPackage() {
        assertFalse(PlaySetupPlan.reclaimExempt(null, true))
        assertFalse(PlaySetupPlan.reclaimExempt("com.android.vending", false))
        assertTrue(PlaySetupPlan.reclaimExempt("com.android.vending", true))
    }

    @Test fun minutesDefaultAndClamp() {
        assertEquals(15, PlaySetupPlan.DEFAULT_MINUTES)
        assertEquals(60, PlaySetupPlan.MAX_MINUTES)
        assertEquals(15, PlaySetupPlan.openMinutes(null))
        assertEquals(1, PlaySetupPlan.openMinutes(0))
        assertEquals(1, PlaySetupPlan.openMinutes(-5))
        assertEquals(1, PlaySetupPlan.openMinutes(1))
        assertEquals(45, PlaySetupPlan.openMinutes(45))
        assertEquals(60, PlaySetupPlan.openMinutes(60))
        assertEquals(60, PlaySetupPlan.openMinutes(90))
    }

    @Test fun aSixtyMinuteWindowStaysOpen() {
        val s = PlaySetupPlan.State(PlaySetupPlan.deadline(now, 60), boot)
        assertTrue(PlaySetupPlan.open(s, now + 59 * 60_000L, boot))
        assertFalse(PlaySetupPlan.open(s, now + 60 * 60_000L, boot))
        val st = PlaySetupPlan.status(s, now + 10 * 60_000L, boot)
        assertTrue(st.open)
        assertEquals(s.until, st.deadline)
        assertEquals(50 * 60_000L, st.remainingMs)
    }

    @Test fun statusWhenClosed() {
        val st = PlaySetupPlan.status(null, now, boot)
        assertFalse(st.open)
        assertNull(st.deadline)
        assertNull(st.remainingMs)
    }

    @Test fun playWindowCommandOpensClosesAndIgnoresOtherTypes() {
        assertEquals(PlaySetupPlan.Command.Open(15), PlaySetupPlan.command("playWindow", null))
        assertEquals(PlaySetupPlan.Command.Open(30), PlaySetupPlan.command("playWindow", 30))
        assertEquals(PlaySetupPlan.Command.Open(60), PlaySetupPlan.command("playWindow", 99))
        assertEquals(PlaySetupPlan.Command.Close, PlaySetupPlan.command("playWindow", 0))
        assertEquals(PlaySetupPlan.Command.Close, PlaySetupPlan.command("playWindowClose", 15))
        assertEquals(PlaySetupPlan.Command.Close, PlaySetupPlan.command("playWindowClose", null))
        assertEquals(null, PlaySetupPlan.command("openApp", 15))
        assertEquals(null, PlaySetupPlan.command("reload", null))
    }
}
