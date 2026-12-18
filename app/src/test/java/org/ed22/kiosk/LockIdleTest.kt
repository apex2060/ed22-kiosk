package org.ed22.kiosk

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The lock-cover idle timer, without a device. Times are milliseconds on an injected clock.
 * 10_000 is the idle limit. Nothing here turns the screen off unless the cover is up,
 * the screen is on, and no parent UI is in front.
 */
class LockIdleTest {
    @Test
    fun idleIsTenSeconds() {
        assertEquals(10_000L, LockIdle.IDLE_MS)
    }

    @Test
    fun coverCountsDownThenRequestsARealSleep() {
        val idle = LockIdle()
        val shown = idle.coverShown(0)
        assertEquals(10_000L, shown.nextDelayMs)
        assertFalse(shown.turnScreenOff)
        assertEquals(10_000L, idle.deadline())

        val early = idle.alarm(9_999)
        assertFalse(early.turnScreenOff)
        assertEquals(1L, early.nextDelayMs)

        val due = idle.alarm(10_000)
        assertTrue(due.turnScreenOff)
        assertTrue(idle.sleepPending)
        assertTrue(idle.stayOnSuspended)
        assertFalse(idle.windowShouldStayOn(wanted = true))

        assertFalse(idle.alarm(10_000).turnScreenOff)

        val slept = idle.sleepResult(ok = true)
        assertFalse(slept.turnScreenOff)
        assertFalse(slept.restorePluggedStayOn)
        assertTrue(idle.asleep)
        assertTrue(idle.coverVisible)
        assertFalse(idle.sleepPending)
        assertFalse(idle.windowShouldStayOn(wanted = true))
        assertFalse(idle.alarm(50_000).turnScreenOff)
    }

    @Test
    fun touchResetsTheDeadlineAndDoesNotDismissTheCover() {
        val idle = LockIdle()
        idle.coverShown(0)
        val touch = idle.touch(4_000)
        assertFalse(touch.turnScreenOff)
        assertTrue(idle.coverVisible)
        assertEquals(14_000L, idle.deadline())
        assertEquals(10_000L, touch.nextDelayMs)

        assertFalse(idle.alarm(5_000).turnScreenOff)
        assertEquals(9_000L, idle.alarm(5_000).nextDelayMs)
        val justBefore = idle.alarm(13_999)
        assertFalse(justBefore.turnScreenOff)
        assertEquals(1L, justBefore.nextDelayMs)
        assertTrue(idle.alarm(14_000).turnScreenOff)
    }

    @Test
    fun showingTheCoverAgainDoesNotResetTheClock() {
        val idle = LockIdle()
        idle.coverShown(0)
        val again = idle.coverShown(2_000)
        assertEquals(8_000L, again.nextDelayMs)
        assertEquals(10_000L, idle.deadline())
        assertFalse(again.turnScreenOff)
        assertFalse(idle.alarm(9_999).turnScreenOff)
        assertTrue(idle.alarm(10_000).turnScreenOff)
    }

    @Test
    fun unlockedScreenNeverSleepsOrChangesStayOn() {
        val idle = LockIdle()
        assertTrue(idle.windowShouldStayOn(wanted = true))
        assertFalse(idle.windowShouldStayOn(wanted = false))
        listOf(
            idle.touch(1_000),
            idle.alarm(5_000),
            idle.screenOff(),
            idle.screenOn(30_000),
            idle.dialogOpened(),
            idle.dialogClosed(30_000),
            idle.paused(),
            idle.resumed(30_000),
            idle.coverHidden(),
            idle.destroy(),
        ).forEach { effect ->
            assertFalse(effect.turnScreenOff)
            assertFalse(effect.restorePluggedStayOn)
        }
        assertFalse(idle.stayOnSuspended)
        assertNull(idle.deadline())
    }

    @Test
    fun wakeStartsAFreshCountdownAndRefreshesTheClock() {
        val idle = sleeping()
        assertTrue(idle.coverVisible)

        val off = idle.screenOff()
        assertFalse(off.turnScreenOff)
        assertFalse(off.restorePluggedStayOn)
        assertTrue(idle.stayOnSuspended)
        assertTrue(idle.coverVisible)
        assertTrue(idle.asleep)

        val on = idle.screenOn(30_000)
        assertFalse(on.turnScreenOff)
        assertTrue(on.restorePluggedStayOn)
        assertTrue(on.refreshClock)
        assertEquals(10_000L, on.nextDelayMs)
        assertEquals(40_000L, idle.deadline())
        assertFalse(idle.asleep)
        assertTrue(idle.windowShouldStayOn(wanted = false))

        val again = idle.screenOn(32_000)
        assertFalse(again.turnScreenOff)
        assertFalse(again.restorePluggedStayOn)
        assertFalse(again.refreshClock)
        assertEquals(40_000L, idle.deadline())
        val early = idle.alarm(39_999)
        assertFalse(early.turnScreenOff)
        assertEquals(1L, early.nextDelayMs)
    }

    @Test
    fun powerButtonWhileAwakeDoesNotSleepAgainUntilTheNextWake() {
        val idle = LockIdle()
        idle.coverShown(0)
        idle.screenOff()
        assertFalse(idle.alarm(5_000).turnScreenOff)
        assertNull(idle.deadline())
        val on = idle.screenOn(40_000)
        assertEquals(10_000L, on.nextDelayMs)
        assertEquals(50_000L, idle.deadline())
        assertTrue(on.refreshClock)
        assertFalse(on.turnScreenOff)
        assertFalse(idle.alarm(49_999).turnScreenOff)
        assertTrue(idle.alarm(50_000).turnScreenOff)
    }

    @Test
    fun startingWhileTheScreenIsAlreadyOffDoesNotSleepImmediately() {
        val idle = LockIdle()
        idle.noteScreen(interactive = false)
        val shown = idle.coverShown(0)
        assertFalse(shown.turnScreenOff)
        assertNull(shown.nextDelayMs)
        assertTrue(idle.coverVisible)
        val on = idle.screenOn(1_000)
        assertFalse(on.turnScreenOff)
        assertTrue(on.refreshClock)
        assertEquals(10_000L, on.nextDelayMs)
        assertEquals(11_000L, idle.deadline())
        assertFalse(idle.alarm(10_999).turnScreenOff)
        assertTrue(idle.alarm(11_000).turnScreenOff)
    }

    @Test
    fun parentDialogBlocksSleepAndClosingItStartsANewCountdown() {
        val idle = LockIdle()
        idle.coverShown(0)
        val opened = idle.dialogOpened()
        assertFalse(opened.turnScreenOff)
        assertNull(idle.deadline())
        assertFalse(idle.alarm(5_000).turnScreenOff)
        assertFalse(idle.touch(4_000).turnScreenOff)
        assertNull(idle.deadline())

        val closed = idle.dialogClosed(8_000)
        assertEquals(10_000L, closed.nextDelayMs)
        assertEquals(18_000L, idle.deadline())
        val early = idle.alarm(17_999)
        assertFalse(early.turnScreenOff)
        assertEquals(1L, early.nextDelayMs)
        assertTrue(idle.alarm(18_000).turnScreenOff)
    }

    @Test
    fun dialogCancelsAPendingSleepAndRestoresStayOn() {
        val idle = LockIdle()
        idle.coverShown(0)
        assertTrue(idle.alarm(10_000).turnScreenOff)
        val opened = idle.dialogOpened()
        assertFalse(idle.sleepPending)
        assertTrue(opened.restorePluggedStayOn)
        assertFalse(opened.turnScreenOff)
        assertFalse(idle.stayOnSuspended)
        assertFalse(idle.sleepResult(ok = true).turnScreenOff)
        assertFalse(idle.asleep)
    }

    @Test
    fun touchCancelsAPendingSleepWithoutLeavingTheCover() {
        val idle = LockIdle()
        idle.coverShown(0)
        idle.alarm(10_000)
        val touch = idle.touch(10_100)
        assertFalse(idle.sleepPending)
        assertTrue(touch.restorePluggedStayOn)
        assertFalse(touch.turnScreenOff)
        assertTrue(idle.coverVisible)
        assertEquals(20_100L, idle.deadline())
        assertTrue(idle.windowShouldStayOn(wanted = true))
        assertFalse(idle.alarm(20_099).turnScreenOff)
        assertTrue(idle.alarm(20_100).turnScreenOff)
    }

    @Test
    fun parentActivityHoldsTheTimerUntilWeAreInFrontAgain() {
        val idle = LockIdle()
        idle.coverShown(0)
        val paused = idle.paused()
        assertFalse(paused.turnScreenOff)
        assertTrue(idle.held)
        assertNull(idle.deadline())
        assertFalse(idle.alarm(5_000).turnScreenOff)

        idle.screenOff()
        val on = idle.screenOn(30_000)
        assertFalse(on.turnScreenOff)
        assertNull(on.nextDelayMs)
        assertTrue(idle.held)

        val resumed = idle.resumed(31_000)
        assertFalse(resumed.turnScreenOff)
        assertTrue(resumed.refreshClock)
        assertEquals(10_000L, resumed.nextDelayMs)
        assertEquals(41_000L, idle.deadline())
        assertFalse(idle.held)
    }

    @Test
    fun resumeWhileAlreadyCountingDoesNotResetTheDeadline() {
        val idle = LockIdle()
        idle.coverShown(0)
        val resumed = idle.resumed(2_000)
        assertEquals(8_000L, resumed.nextDelayMs)
        assertEquals(10_000L, idle.deadline())
        assertTrue(resumed.refreshClock)
        assertFalse(resumed.turnScreenOff)
        assertFalse(idle.alarm(9_999).turnScreenOff)
        assertTrue(idle.alarm(10_000).turnScreenOff)
    }

    @Test
    fun pauseCancelsAPendingSleep() {
        val idle = LockIdle()
        idle.coverShown(0)
        idle.alarm(10_000)
        val paused = idle.paused()
        assertFalse(idle.sleepPending)
        assertTrue(idle.held)
        assertTrue(paused.restorePluggedStayOn)
        assertFalse(idle.alarm(5_000).turnScreenOff)
        val resumed = idle.resumed(11_000)
        assertFalse(resumed.turnScreenOff)
        assertEquals(10_000L, resumed.nextDelayMs)
        assertEquals(21_000L, idle.deadline())
    }

    @Test
    fun unlockAndDestroyRestoreStayOnOnlyIfThisSleepChangedIt() {
        val counting = LockIdle()
        counting.coverShown(0)
        val hidden = counting.coverHidden()
        assertFalse(hidden.restorePluggedStayOn)
        assertFalse(hidden.turnScreenOff)
        assertFalse(counting.coverVisible)
        assertFalse(counting.alarm(5_000).turnScreenOff)

        val sleeping = LockIdle()
        sleeping.coverShown(0)
        sleeping.alarm(10_000)
        val destroyed = sleeping.destroy()
        assertTrue(destroyed.restorePluggedStayOn)
        assertFalse(sleeping.sleepPending)
        assertFalse(sleeping.stayOnSuspended)
        assertEquals(0, sleeping.parentDialogs)
        assertFalse(sleeping.alarm(90_000).turnScreenOff)
        assertTrue(sleeping.windowShouldStayOn(wanted = true))
        assertFalse(sleeping.windowShouldStayOn(wanted = false))
    }

    @Test
    fun failedSleepDoesNotLoopOrPretendTheScreenIsOff() {
        val idle = LockIdle()
        idle.coverShown(0)
        idle.alarm(10_000)
        val failed = idle.sleepResult(ok = false)
        assertTrue(failed.restorePluggedStayOn)
        assertFalse(failed.turnScreenOff)
        assertFalse(idle.asleep)
        assertFalse(idle.sleepPending)
        assertTrue(idle.coverVisible)
        assertTrue(idle.windowShouldStayOn(wanted = false))
        assertFalse(idle.alarm(50_000).turnScreenOff)
        assertFalse(idle.touch(50_000).turnScreenOff)

        idle.coverHidden()
        idle.coverShown(60_000)
        assertFalse(idle.alarm(69_999).turnScreenOff)
        assertTrue(idle.alarm(70_000).turnScreenOff)
    }

    @Test
    fun screenOnWhileADialogIsOpenDoesNotStartTheTimer() {
        val idle = sleeping()
        idle.dialogOpened()
        val on = idle.screenOn(10_000)
        assertFalse(on.turnScreenOff)
        assertNull(on.nextDelayMs)
        assertTrue(on.refreshClock)
        assertEquals(1, idle.parentDialogs)
    }

    @Test
    fun extraDialogCloseDoesNotGoNegativeOrSleepWhenUnlocked() {
        val idle = LockIdle()
        val closed = idle.dialogClosed(0)
        assertEquals(0, idle.parentDialogs)
        assertFalse(closed.turnScreenOff)
        assertNull(closed.nextDelayMs)
    }

    @Test
    fun recreatedInstanceStartsUnregistered() {
        val first = LockIdle()
        first.coverShown(0)
        first.alarm(10_000)
        first.sleepResult(ok = true)
        val second = LockIdle()
        assertFalse(second.coverVisible)
        assertFalse(second.asleep)
        assertFalse(second.sleepPending)
        val shown = second.coverShown(100_000)
        assertEquals(10_000L, shown.nextDelayMs)
        assertEquals(110_000L, second.deadline())
        assertFalse(shown.turnScreenOff)
        first.destroy()
        assertFalse(first.alarm(200_000).turnScreenOff)
    }

    @Test
    fun screenBroadcastsMatchThePlatformAndStayWithTheCover() {
        assertEquals(Intent.ACTION_SCREEN_OFF, LockIdle.ACTION_SCREEN_OFF)
        assertEquals(Intent.ACTION_SCREEN_ON, LockIdle.ACTION_SCREEN_ON)
        assertEquals(
            LockScreen.broadcastActions() + listOf(LockIdle.ACTION_SCREEN_OFF, LockIdle.ACTION_SCREEN_ON),
            LockIdle.coverBroadcastActions(),
        )
        assertTrue(LockIdle.isScreenOff(LockIdle.ACTION_SCREEN_OFF))
        assertTrue(LockIdle.isScreenOn(LockIdle.ACTION_SCREEN_ON))
        assertFalse(LockIdle.isScreenOff(LockIdle.ACTION_SCREEN_ON))
        assertFalse(LockIdle.isScreenOn(null))
    }

    @Test
    fun pageScreenOffKeepsStayOnSuspendedUntilWakeEvenWhenPolicyRefreshes() {
        val idle = LockIdle()
        idle.pageScreenOff()
        assertTrue(idle.pageSleeping)
        assertTrue(idle.stayOnSuspended)
        assertFalse(idle.windowShouldStayOn(wanted = true))

        // Unlocked policy updates take the (absent) cover down; that must not undo the page sleep.
        val hidden = idle.coverHidden()
        assertFalse(hidden.restorePluggedStayOn)
        assertTrue(idle.stayOnSuspended)
        assertFalse(idle.windowShouldStayOn(wanted = true))

        val on = idle.screenOn(30_000)
        assertTrue(on.restorePluggedStayOn)
        assertFalse(on.turnScreenOff)
        assertNull(on.nextDelayMs)
        assertFalse(idle.pageSleeping)
        assertFalse(idle.stayOnSuspended)
        assertTrue(idle.windowShouldStayOn(wanted = true))
        assertFalse(idle.windowShouldStayOn(wanted = false))
    }

    @Test
    fun parentLockAppliedAfterPageScreenOffRestoresOnWakeOrUnlock() {
        val asleep = LockIdle()
        asleep.pageScreenOff()
        asleep.noteScreen(interactive = false)
        asleep.coverShown(0)
        assertFalse(asleep.windowShouldStayOn(wanted = true))
        val wake = asleep.screenOn(20_000)
        assertTrue(wake.restorePluggedStayOn)
        assertEquals(10_000L, wake.nextDelayMs)
        assertFalse(asleep.pageSleeping)

        val unlocked = LockIdle()
        unlocked.pageScreenOff()
        unlocked.noteScreen(interactive = false)
        unlocked.coverShown(0)
        assertTrue(unlocked.coverHidden().restorePluggedStayOn)

        val torn = LockIdle()
        torn.pageScreenOff()
        assertTrue(torn.destroyed().restorePluggedStayOn)
        assertFalse(torn.stayOnSuspended)
    }

    @Test
    fun failedPageScreenOffRestoresStayOnAndTheWindowFlag() {
        val idle = LockIdle()
        idle.pageScreenOff()
        val failed = idle.pageSleepFailed()
        assertTrue(failed.restorePluggedStayOn)
        assertFalse(idle.pageSleeping)
        assertFalse(idle.stayOnSuspended)
        assertTrue(idle.windowShouldStayOn(wanted = true))
    }

    private fun sleeping(): LockIdle {
        val idle = LockIdle()
        idle.coverShown(0)
        assertTrue(idle.alarm(10_000).turnScreenOff)
        assertFalse(idle.sleepResult(ok = true).restorePluggedStayOn)
        return idle
    }
}
