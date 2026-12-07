package org.ed22.kiosk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotSetupTest {
    private val now = 1_800_000_000_000L
    private val id = now.toString()

    @Test fun featuresOnlyOnAndroid11() {
        assertFalse("setupScreenshots" in RemoteCommands.FEATURES)
        assertFalse("setupScreenshots" in RemoteCommands.features(false, sdk = 29))
        assertFalse("setupScreenshots" in RemoteCommands.features(true, sdk = 26))
        assertTrue("setupScreenshots" in RemoteCommands.features(false, sdk = 30))
        assertTrue("setupScreenshots" in RemoteCommands.features(false, sdk = 34))
        assertEquals(RemoteCommands.FEATURES, RemoteCommands.features(false, sdk = 29))
        assertTrue(RemoteCommands.features(true, sdk = 30).containsAll(RemoteCommands.FEATURES))
        assertTrue("screenshotFull" in RemoteCommands.features(true, sdk = 29))
        assertFalse("screenshotFull" in RemoteCommands.features(false, sdk = 34))
    }

    @Test fun decideIsTimedAndRunsWhileLocked() {
        fun cmd(id: Any) = JSONObject().put("id", id).put("type", "setupScreenshots")
        assertTrue("setupScreenshots" in RemoteCommands.TIMED_TYPES)
        assertTrue("setupScreenshots" in RemoteCommands.RING_TYPES)
        val d = RemoteCommands.decide(cmd(now.toString()), null, now + 1_000, locked = false) { false }
        assertTrue(d.run); assertTrue(d.handled)
        val locked = RemoteCommands.decide(cmd(now.toString()), null, now + 1_000, locked = true) { false }
        assertTrue(locked.run); assertTrue(locked.handled)
        val again = RemoteCommands.decide(cmd(now.toString()), now.toString(), now, false) { true }
        assertFalse(again.run); assertFalse(again.handled)
        val old = RemoteCommands.decide(cmd((now - 121_000).toString()), null, now, true) { true }
        assertFalse(old.run); assertTrue(old.handled)
        val text = RemoteCommands.decide(cmd("abc"), null, now, true) { true }
        assertFalse(text.run); assertTrue(text.handled)
        assertTrue(RemoteCommands.decide(cmd((now - 119_000).toString()), null, now, true) { true }.run)
    }

    @Test fun startWritesPinOrFailedWhenNoPin() {
        val pin = ScreenshotSetupPlan.start(hasPin = true, id = id, now = now)
        assertEquals(ScreenshotSetupPlan.Phase.PIN, pin.phase)
        assertFalse(pin.ok)
        assertEquals("", pin.why)
        assertEquals(id, pin.id)
        assertEquals(now, pin.at)
        assertNull(pin.pinAt)
        val st = ScreenshotSetupPlan.status(pin, full = false)
        assertEquals("pin", st.phase)
        assertFalse(st.ok)
        assertFalse(st.full)
        assertEquals("", st.why)
        assertEquals(now, st.at)
        assertEquals(id, st.id)

        val fail = ScreenshotSetupPlan.start(hasPin = false, id = id, now = now)
        assertEquals(ScreenshotSetupPlan.Phase.FAILED, fail.phase)
        assertFalse(fail.ok)
        assertEquals(ScreenshotSetupPlan.WHY_NO_PIN, fail.why)
        assertEquals("No Service PIN is set", fail.why)
        assertFalse(ScreenshotSetupPlan.blocksLeave(fail))
        assertFalse(ScreenshotSetupPlan.pinTimeoutDue(fail, now + ScreenshotSetupPlan.PIN_MS))
    }

    @Test fun pinTimeoutAfterFiveMinutesGoesHome() {
        val s = ScreenshotSetupPlan.start(true, id, now)
        assertEquals(5 * 60_000L, ScreenshotSetupPlan.PIN_MS)
        assertFalse(ScreenshotSetupPlan.pinTimeoutDue(s, now))
        assertFalse(ScreenshotSetupPlan.pinTimeoutDue(s, now + ScreenshotSetupPlan.PIN_MS - 1))
        assertFalse(ScreenshotSetupPlan.blocksLeave(s))
        assertTrue(ScreenshotSetupPlan.isOpen(s))
        assertTrue(ScreenshotSetupPlan.hidesCover(s))
        assertFalse(ScreenshotSetupPlan.pinTimeoutDue(s, now + ScreenshotSetupPlan.PIN_MS - 1))
        assertTrue(ScreenshotSetupPlan.pinTimeoutDue(s, now + ScreenshotSetupPlan.PIN_MS))
        val t = ScreenshotSetupPlan.onTimeout(s)
        assertEquals(ScreenshotSetupPlan.Phase.TIMEOUT, t.phase)
        assertFalse(t.ok)
        assertEquals(ScreenshotSetupPlan.WHY_TIMEOUT, t.why)
        assertEquals("Setup timed out; start it again from the device manager", t.why)
        assertEquals(id, t.id)
        assertFalse(ScreenshotSetupPlan.blocksLeave(t))
        assertFalse(ScreenshotSetupPlan.isOpen(t))
        assertFalse(ScreenshotSetupPlan.hidesCover(t))
        assertTrue(ScreenshotSetupPlan.showsLockCover(t, locked = true))
        assertFalse(ScreenshotSetupPlan.pinTimeoutDue(t, now + 10 * 60_000L))
        assertEquals(now + ScreenshotSetupPlan.PIN_MS, ScreenshotSetupPlan.alarmAt(s))
        assertNull(ScreenshotSetupPlan.alarmAt(t))
    }

    @Test fun tryGrantWritesStepsWhenNotFullAndOnWhenFull() {
        val s = ScreenshotSetupPlan.start(true, id, now)
        val steps = ScreenshotSetupPlan.afterTryGrant(s, now + 1_000, full = false)
        assertEquals(ScreenshotSetupPlan.Phase.STEPS, steps.phase)
        assertFalse(steps.ok)
        assertEquals("", steps.why)
        assertEquals(now + 1_000, steps.pinAt)
        // Reloading SETUP_URL here would restart the page at the PIN keypad (build 176 bug on Rachel's Tablet).
        assertFalse(ScreenshotSetupPlan.loadSetupUrlAfterTryGrant(steps))
        val st = ScreenshotSetupPlan.status(steps, full = false)
        assertEquals("steps", st.phase)
        assertFalse(st.full)
        assertTrue(ScreenshotSetupPlan.hidesCover(steps))
        assertFalse(ScreenshotSetupPlan.blocksLeave(steps))

        val on = ScreenshotSetupPlan.afterTryGrant(s, now + 1_000, full = true)
        assertEquals(ScreenshotSetupPlan.Phase.ON, on.phase)
        assertTrue(on.ok)
        assertEquals("", on.why)
        assertFalse(ScreenshotSetupPlan.loadSetupUrlAfterTryGrant(on))
        assertTrue(ScreenshotSetupPlan.status(on, full = true).full)
        assertEquals("on", ScreenshotSetupPlan.status(on, full = true).phase)

        // A second tryGrant while already on does not move it.
        assertEquals(ScreenshotSetupPlan.Phase.ON, ScreenshotSetupPlan.afterTryGrant(on, now + 2_000, full = false).phase)
    }

    @Test fun stepsTimeoutIsFifteenMinutesAfterPin() {
        val s = ScreenshotSetupPlan.afterTryGrant(ScreenshotSetupPlan.start(true, id, now), now + 2_000, false)
        assertEquals(ParentPause.SETTINGS_MAX_MS, ScreenshotSetupPlan.STEPS_MS)
        assertFalse(ScreenshotSetupPlan.stepsTimeoutDue(s, now + 2_000))
        assertFalse(ScreenshotSetupPlan.stepsTimeoutDue(s, now + 2_000 + ScreenshotSetupPlan.STEPS_MS - 1))
        assertTrue(ScreenshotSetupPlan.stepsTimeoutDue(s, now + 2_000 + ScreenshotSetupPlan.STEPS_MS))
        // The PIN timer no longer applies.
        assertFalse(ScreenshotSetupPlan.pinTimeoutDue(s, now + ScreenshotSetupPlan.PIN_MS))
    }

    @Test fun cancelFromPinOrStepsEndsTheFlow() {
        val pin = ScreenshotSetupPlan.start(true, id, now)
        val cancelled = ScreenshotSetupPlan.afterCancel(pin)!!
        assertEquals(ScreenshotSetupPlan.Phase.CANCEL, cancelled.phase)
        assertFalse(cancelled.ok)
        assertEquals("", cancelled.why)
        assertFalse(ScreenshotSetupPlan.isOpen(cancelled))
        assertFalse(ScreenshotSetupPlan.blocksLeave(pin))
        // goHome / Back during pin cancel the flow and load START_URL, not the setup URL.
        assertTrue(ScreenshotSetupPlan.isOpen(pin))
        assertEquals("https://us.ed22.org/mobile?headless=true", KioskConfig.START_URL)
        assertFalse("setup=screenshots" in KioskConfig.START_URL)
        val steps = ScreenshotSetupPlan.afterTryGrant(pin, now + 1_000, full = false)
        assertTrue(ScreenshotSetupPlan.isOpen(steps))
        assertEquals(ScreenshotSetupPlan.Phase.CANCEL, ScreenshotSetupPlan.afterCancel(steps)!!.phase)
        // Already ended: leave as-is.
        assertEquals(ScreenshotSetupPlan.Phase.TIMEOUT, ScreenshotSetupPlan.afterCancel(ScreenshotSetupPlan.onTimeout(pin))!!.phase)
    }

    @Test fun cancelOrTimeoutRestoresTheLockCoverWhenLocked() {
        val pin = ScreenshotSetupPlan.start(true, id, now)
        assertTrue(ScreenshotSetupPlan.hidesCover(pin))
        assertFalse(ScreenshotSetupPlan.showsLockCover(pin, locked = true))
        assertFalse(ScreenshotSetupPlan.showsLockCover(pin, locked = false))
        val cancelled = ScreenshotSetupPlan.afterCancel(pin)!!
        assertFalse(ScreenshotSetupPlan.hidesCover(cancelled))
        assertTrue(ScreenshotSetupPlan.showsLockCover(cancelled, locked = true))
        assertFalse(ScreenshotSetupPlan.showsLockCover(cancelled, locked = false))
        val timed = ScreenshotSetupPlan.onTimeout(pin)
        assertFalse(ScreenshotSetupPlan.hidesCover(timed))
        assertTrue(ScreenshotSetupPlan.showsLockCover(timed, locked = true))
        // After cancel, onKioskInFront must not load the setup URL (no bounce back after Home).
        assertFalse(ScreenshotSetupPlan.loadSetupUrlOnKioskInFront(cancelled, KioskConfig.START_URL))
        assertFalse(ScreenshotSetupPlan.loadSetupUrlOnKioskInFront(cancelled, ScreenshotSetupPlan.SETUP_URL))
        assertFalse(ScreenshotSetupPlan.loadSetupUrlOnKioskInFront(timed, KioskConfig.START_URL))
        // Still in the flow, and not already on the setup page: load it (e.g. returning from Settings).
        val steps = ScreenshotSetupPlan.afterTryGrant(pin, now + 1_000, full = false)
        assertTrue(ScreenshotSetupPlan.loadSetupUrlOnKioskInFront(steps, KioskConfig.START_URL))
        assertFalse(ScreenshotSetupPlan.loadSetupUrlOnKioskInFront(steps, ScreenshotSetupPlan.SETUP_URL))
    }

    @Test fun settingsAndConnected() {
        val steps = ScreenshotSetupPlan.afterTryGrant(ScreenshotSetupPlan.start(true, id, now), now + 10, false)
        val set = ScreenshotSetupPlan.afterOpenSettings(steps, now + 20)
        assertEquals(ScreenshotSetupPlan.Phase.SETTINGS, set.phase)
        assertEquals(steps.pinAt, set.pinAt)
        assertTrue(ScreenshotSetupPlan.isOpen(set))
        assertFalse(ScreenshotSetupPlan.blocksLeave(set))
        val on = ScreenshotSetupPlan.onConnected(set)
        assertEquals(ScreenshotSetupPlan.Phase.ON, on.phase)
        assertTrue(on.ok)
        assertEquals("", on.why)
    }

    @Test fun emptyStatusWhenNothingStored() {
        val st = ScreenshotSetupPlan.status(null, full = false)
        assertEquals("", st.phase)
        assertEquals("", st.id)
        assertEquals(0L, st.at)
        assertFalse(st.ok)
        assertFalse(st.full)
        val full = ScreenshotSetupPlan.status(null, full = true)
        assertTrue(full.full)
    }

    @Test fun statusJsonShape() {
        val s = ScreenshotSetupPlan.start(true, id, now)
        val j = ScreenshotSetupPlan.status(s, false).toJson()
        assertEquals(id, j.getString("id"))
        assertEquals(now, j.getLong("at"))
        assertEquals("pin", j.getString("phase"))
        assertFalse(j.getBoolean("ok"))
        assertEquals("", j.getString("why"))
        assertFalse(j.getBoolean("full"))
    }

    @Test fun whyCodes() {
        assertEquals("No Service PIN is set", ScreenshotSetupPlan.WHY_NO_PIN)
        assertEquals("Setup timed out; start it again from the device manager", ScreenshotSetupPlan.WHY_TIMEOUT)
        assertEquals("Could not turn on full screen (the tablet may be blocking Accessibility for this app)", ScreenshotSetupPlan.WHY_BLOCKED)
    }
}
