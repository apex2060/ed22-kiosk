package org.ed22.kiosk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** openApp (round 7): RemoteCommands.decide, status.features, and the return to the kiosk when the time is up / [Done]. */
class RemoteCommandsTest {
    private val now = 1_793_000_000_000L
    private val store = "com.android.vending"
    private fun open(id: Any, pkg: String = store) = JSONObject().put("id", id).put("type", "openApp").put("package", pkg)
    private val allowStore: (String) -> Boolean = { it == store }

    @Test
    fun allowedPackageOpens() {
        val d = RemoteCommands.decide(open(now.toString()), null, now + 1_000, false, allowStore)
        assertTrue(d.run); assertTrue(d.handled)
    }

    @Test
    fun notAllowedIsIgnoredButHandled() {
        val d = RemoteCommands.decide(open(now.toString(), "com.other"), null, now, false, allowStore)
        assertFalse(d.run); assertTrue(d.handled)
        assertFalse(RemoteCommands.decide(open(now.toString(), ""), null, now, false) { true }.run)
    }

    @Test
    fun sameIdNeverTwice() {
        val cmd = open(now.toString())
        assertTrue(RemoteCommands.decide(cmd, null, now, false, allowStore).run)
        val again = RemoteCommands.decide(cmd, now.toString(), now, false, allowStore)
        assertFalse(again.run); assertFalse(again.handled)
        // Other types keep the same rule.
        val reload = JSONObject().put("id", "c1").put("type", "reload")
        assertTrue(RemoteCommands.decide(reload, null, now, true, allowStore).run)
        assertFalse(RemoteCommands.decide(reload, "c1", now, false, allowStore).run)
        assertFalse(RemoteCommands.decide(null, null, now, false, allowStore).run)
    }

    @Test
    fun oldOrNonNumericIdIsIgnoredButHandled() {
        val ok = RemoteCommands.decide(open((now - 119_000).toString()), null, now, false, allowStore)
        assertTrue(ok.run)
        val old = RemoteCommands.decide(open((now - 121_000).toString()), null, now, false, allowStore)
        assertFalse(old.run); assertTrue(old.handled)
        val text = RemoteCommands.decide(open("abc"), null, now, false, allowStore)
        assertFalse(text.run); assertTrue(text.handled)
        assertTrue(RemoteCommands.decide(open(now), null, now, false, allowStore).run) // a number id works too
    }

    @Test
    fun lockedIsIgnoredButHandled() {
        val d = RemoteCommands.decide(open(now.toString()), null, now, true, allowStore)
        assertFalse(d.run); assertTrue(d.handled)
    }

    private fun tool(id: Any) = JSONObject().put("id", id).put("type", "openTool")
        .put("studentId", "s1").put("toolId", "t1").put("title", "Typing")

    @Test
    fun openToolRunsOnceWhileFreshAndUnlocked() {
        val d = RemoteCommands.decide(tool(now.toString()), null, now + 1_000, false) { false } // no package check
        assertTrue(d.run); assertTrue(d.handled)
        val again = RemoteCommands.decide(tool(now.toString()), now.toString(), now, false) { true }
        assertFalse(again.run); assertFalse(again.handled)
        val old = RemoteCommands.decide(tool((now - 121_000).toString()), null, now, false) { true }
        assertFalse(old.run); assertTrue(old.handled)
        val locked = RemoteCommands.decide(tool(now.toString()), null, now, true) { true }
        assertFalse(locked.run); assertTrue(locked.handled)
        assertFalse(RemoteCommands.decide(tool("x"), null, now, false) { true }.run)
    }

    @Test
    fun openToolBringsTheKioskForwardOnlyWhenBehind() {
        assertTrue(RemoteCommands.bringToFront("openTool", kioskInFront = false))
        assertFalse(RemoteCommands.bringToFront("openTool", kioskInFront = true))
        assertFalse(RemoteCommands.bringToFront("openApp", kioskInFront = false))
        assertTrue(RemoteCommands.wakeForPage("switchChild", screenOn = false))
        assertTrue(RemoteCommands.wakeForPage("openTool", screenOn = false))
        assertFalse(RemoteCommands.wakeForPage("switchChild", screenOn = true))
        assertFalse(RemoteCommands.wakeForPage("openApp", screenOn = false))
        assertFalse(RemoteCommands.bringToFront("reload", kioskInFront = false))
        assertTrue("openToolFront" in RemoteCommands.FEATURES)
        assertTrue("deviceLog" in RemoteCommands.FEATURES)
    }

    @Test
    fun featuresIncludeOpenApp() {
        assertTrue("openApp" in RemoteCommands.FEATURES)
        assertTrue("playWindow" in RemoteCommands.FEATURES)
        assertTrue("brightness" in RemoteCommands.FEATURES)
        assertTrue("volume" in RemoteCommands.FEATURES)
        assertTrue("openUrl" in RemoteCommands.FEATURES)

        assertTrue(RemoteCommands.FEATURES.containsAll(listOf("rules", "ruleLimits", "strict", "localPolicy", "elsewhere", "appsUsageByChild", "appsEvent")))
    }

    @Test
    fun updateIsListedAndRunsOnceEvenWhileLocked() {
        assertTrue("update" in RemoteCommands.FEATURES)
        val cmd = JSONObject().put("id", "1").put("type", "update")
        assertTrue(RemoteCommands.decide(cmd, null, now, true) { true }.run)
        assertFalse(RemoteCommands.decide(cmd, "1", now, false) { true }.run)
    }

    private fun play(id: Any, minutes: Int? = 15, type: String = "playWindow") = JSONObject().put("id", id).put("type", type).apply {
        if (minutes != null) put("minutes", minutes)
    }

    @Test
    fun playWindowRunsOnceWhileFreshAndUnlocked() {
        val d = RemoteCommands.decide(play(now.toString()), null, now + 1_000, false) { false }
        assertTrue(d.run); assertTrue(d.handled)
        val again = RemoteCommands.decide(play(now.toString()), now.toString(), now, false) { true }
        assertFalse(again.run); assertFalse(again.handled)
        val old = RemoteCommands.decide(play((now - 121_000).toString()), null, now, false) { true }
        assertFalse(old.run); assertTrue(old.handled)
        val locked = RemoteCommands.decide(play(now.toString()), null, now, true) { true }
        assertFalse(locked.run); assertTrue(locked.handled)
        assertFalse(RemoteCommands.decide(play("x"), null, now, false) { true }.run)
        val close = RemoteCommands.decide(play(now.toString(), type = "playWindowClose"), null, now, false) { true }
        assertTrue(close.run); assertTrue(close.handled)
        val zero = RemoteCommands.decide(play(now.toString(), minutes = 0), null, now, false) { true }
        assertTrue(zero.run)
    }

    /** "Allow for a while" (until / extraUntil) ends -> not allowed, the alarm time is that end, and enforce() goes back. */
    @Test
    fun timeUpAndDoneReturnToKiosk() {
        val zone = ZoneId.of("America/Phoenix")
        val t0 = LocalDateTime.parse("2026-11-04T15:00").atZone(zone).toInstant().toEpochMilli()
        val end = t0 + 30 * 60_000
        val legacy = JSONObject().put("package", store).put("until", end)
        val tool = JSONObject("""{"package":"$store","rules":[{"studentIds":["ava"],"days":[6]}]}""").put("extraUntil", end)
        for (strict in listOf(false, true)) for (e in listOf(legacy, tool)) {
            val s = Rules.state(e, t0, zone, null, null, strict)
            assertTrue(s.allowed); assertEquals(end, s.until)                       // scheduleCheck arms the alarm at `end`
            assertFalse(Rules.state(e, end, zone, null, null, strict).allowed)      // at the alarm: no longer allowed
        }
        // enforce(): Play Store was open (AppUsage.openPkg set by launch()) and is gone -> back to the kiosk.
        assertEquals(setOf(store), RemoteCommands.noLongerAllowed(setOf(store, "epic"), setOf("epic"), store))
        // Allowed set already updated elsewhere, but the open app is not allowed -> still back.
        assertEquals(setOf(store), RemoteCommands.noLongerAllowed(setOf("epic"), setOf("epic"), store))
        // Still allowed -> stay.
        assertTrue(RemoteCommands.noLongerAllowed(setOf(store), setOf(store), store).isEmpty())
        assertTrue(RemoteCommands.noLongerAllowed(null, emptySet(), null).isEmpty())
    }

    @Test
    fun web22SnapRunsWhileLockedAndRequiresFreshId() {
        assertTrue(Web22Plan.SNAP_CMD in RemoteCommands.FEATURES)
        assertTrue(Web22Plan.SNAP_CMD in RemoteCommands.TIMED_TYPES)
        assertTrue(Web22Plan.SNAP_CMD in RemoteCommands.RING_TYPES)
        val cmd = JSONObject().put("id", now.toString()).put("type", Web22Plan.SNAP_CMD).put("snapId", "0123456789abcdef")
        val lockedRun = RemoteCommands.decide(cmd, null, now + 1_000, locked = true, isAllowed = allowStore)
        assertTrue(lockedRun.run); assertTrue(lockedRun.handled)
        val dup = RemoteCommands.decide(cmd, now.toString(), now + 1_000, locked = true, isAllowed = allowStore)
        assertFalse(dup.run); assertFalse(dup.handled)
        val stale = RemoteCommands.decide(
            JSONObject().put("id", (now - 121_000).toString()).put("type", Web22Plan.SNAP_CMD).put("snapId", "0123456789abcdef"),
            null, now, locked = false, isAllowed = allowStore,
        )
        assertFalse(stale.run); assertTrue(stale.handled)
    }

    @Test
    fun web22StreamRunsWhileLockedRequiresFreshIdAndValidatesAction() {
        assertTrue(Web22Plan.STREAM_CMD in RemoteCommands.FEATURES)
        assertTrue(Web22Plan.STREAM_CMD in RemoteCommands.TIMED_TYPES)
        assertTrue(Web22Plan.STREAM_CMD in RemoteCommands.RING_TYPES)
        val cmd = JSONObject().put("id", now.toString()).put("type", Web22Plan.STREAM_CMD).put("action", "start")
        val lockedRun = RemoteCommands.decide(cmd, null, now + 1_000, locked = true, isAllowed = allowStore)
        assertTrue(lockedRun.run); assertTrue(lockedRun.handled)
        val dup = RemoteCommands.decide(cmd, now.toString(), now + 1_000, locked = true, isAllowed = allowStore)
        assertFalse(dup.run); assertFalse(dup.handled)
        val stale = RemoteCommands.decide(
            JSONObject().put("id", (now - 121_000).toString()).put("type", Web22Plan.STREAM_CMD).put("action", "start"),
            null, now, locked = false, isAllowed = allowStore,
        )
        assertFalse(stale.run); assertTrue(stale.handled)
        assertEquals("start", Web22Plan.streamAction(cmd))
        assertEquals("stop", Web22Plan.streamAction(JSONObject().put("action", "stop")))
        assertNull(Web22Plan.streamAction(JSONObject().put("action", "other")))
        assertNull(Web22Plan.streamAction(JSONObject()))
    }

    @Test fun web22AuditRunsWhileLockedAndDropsWhenStale() {
        assertTrue(Web22Plan.AUDIT_CMD in RemoteCommands.FEATURES)
        val fresh = JSONObject().put("id", "100000").put("type", Web22Plan.AUDIT_CMD).put("auditId", "0123456789abcdef")
        val d1 = RemoteCommands.decide(fresh, null, 105_000L, locked = true) { false }
        assertTrue(d1.run)
        assertTrue(d1.handled)
        val d2 = RemoteCommands.decide(fresh, null, 100_000L + RemoteCommands.OPEN_APP_MAX_AGE_MS + 1_000L, locked = false) { true }
        assertFalse(d2.run)
        assertTrue(d2.handled)
    }
}
