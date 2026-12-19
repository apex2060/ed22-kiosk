package org.ed22.kiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Remote policy.locked: no native cover, WebView kept on /mobile, native enforcement unchanged. */
class RemoteLockTest {
    private val mobile = "https://us.ed22.org/mobile?headless=true"
    private val study = "https://us.ed22.org/study?headless=true"
    private val offline = "file:///android_asset/offline.html#https%3A%2F%2Fus.ed22.org%2Fmobile"

    @Test
    fun nativeCoverIsNotDrawnWhenRemotelyLocked() {
        assertFalse(RemoteLock.SHOW_NATIVE_COVER)
        assertFalse(RemoteLock.showNativeCover(true))
        assertFalse(RemoteLock.showNativeCover(false))
        // The old navy fill is unused for this handoff; /mobile draws the black Locked screen.
        assertEquals(0xFF1F2A44.toInt(), LockScreen.backgroundColor)
    }

    @Test
    fun lockedWebViewIsRoutedToMobileWhenAway() {
        assertTrue(RemoteLock.needsMobile(true, study))
        assertTrue(RemoteLock.needsMobile(true, "https://us.ed22.org/me"))
        assertTrue(RemoteLock.needsMobile(true, null))
        assertFalse(RemoteLock.needsMobile(true, mobile))
        assertFalse(RemoteLock.needsMobile(true, "https://us.ed22.org/mobile/"))
        assertFalse(RemoteLock.needsMobile(true, offline))
        // Unlocked: stay where the child was.
        assertFalse(RemoteLock.needsMobile(false, study))
        assertFalse(RemoteLock.needsMobile(false, mobile))
    }

    @Test
    fun lockedWebViewIsKeptOnMobile() {
        assertTrue(RemoteLock.blocksNavigation(true, study))
        assertTrue(RemoteLock.blocksNavigation(true, "https://us.ed22.org/"))
        assertFalse(RemoteLock.blocksNavigation(true, mobile))
        assertFalse(RemoteLock.blocksNavigation(true, offline))
        assertFalse(RemoteLock.blocksNavigation(false, study))
        assertTrue(RemoteLock.onMobile(mobile))
        assertTrue(RemoteLock.allowedWhileLocked(offline))
    }

    @Test
    fun lockedStillTakesAppsAwayAndDropsOpenCommands() {
        val states = mapOf("com.example.game" to Rules.State(true, "rule"))
        val locked = Reclaim.lockedStates(true, states)
        assertTrue(locked.values.all { !it.allowed && it.why == "locked" })
        val inApp = Reclaim.Check(
            ownsScreen = true, screenOn = true, kioskInFront = false, busyOwnScreen = false,
            coverUp = true, openPkg = "com.example.game", openAllowed = false,
        )
        assertTrue(Reclaim.reason(inApp)!!.contains("locked"))
        val now = 1_793_000_000_000L
        val openApp = org.json.JSONObject().put("id", now.toString()).put("type", "openApp").put("package", "com.example.game")
        val dropped = RemoteCommands.decide(openApp, null, now, locked = true) { true }
        assertFalse(dropped.run)
        assertTrue(dropped.handled)
        assertEquals("device is locked", dropped.reason)
    }
}
