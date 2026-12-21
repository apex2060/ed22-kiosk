package org.ed22.kiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Share-sheet / cross-app escape: hide disallowed apps, keep essentials, restore on pause / Play / policy change. */
class AppHidePlanTest {
    private val own = "org.ed22.kiosk"
    private val facebook = "com.facebook.katana"
    private val chrome = "com.android.chrome"
    private val youtube = "com.google.android.youtube"
    private val messages = "com.google.android.apps.messaging"
    private val duolingo = "com.duolingo"
    private val camera = "com.sec.android.app.camera"
    private val ime = "com.samsung.android.honeyboard"
    private val play = PlaySetupPlan.VENDING

    private fun keep(
        allowed: Collection<String> = emptySet(),
        helpers: Collection<String> = listOf(camera, ime),
        playOpen: Boolean = false,
    ) = AppHidePlan.keep(own, allowed, helpers, playOpen)

    private fun decide(
        candidates: Set<String>,
        allowed: Collection<String> = emptySet(),
        hidden: Set<String> = emptySet(),
        paused: Boolean = false,
        owner: Boolean = true,
        playOpen: Boolean = false,
        smsHidden: Set<String> = emptySet(),
        helpers: Collection<String> = listOf(camera, ime),
    ) = AppHidePlan.decide(owner, paused, candidates, keep(allowed, helpers, playOpen), hidden, smsHidden)

    @Test
    fun facebookChromeYoutubeAndMessagesAreHiddenWhenNotAllowed() {
        val candidates = setOf(facebook, chrome, youtube, messages, duolingo, camera, ime, own)
        val d = decide(candidates, allowed = setOf(duolingo))
        assertEquals(setOf(facebook, chrome, youtube, messages), d.hide)
        assertTrue(d.unhide.isEmpty())
        assertFalse(duolingo in d.hide)
        assertFalse(camera in d.hide)
        assertFalse(ime in d.hide)
        assertFalse(own in d.hide)
    }

    @Test
    fun essentialsAndPlayServicesAreNeverHidden() {
        for (p in listOf(
            own, "android", "com.android.systemui", "com.android.settings", "com.google.android.gms",
            "com.android.phone", "com.android.intentresolver", "com.google.android.documentsui",
            "com.google.android.permissioncontroller", camera, ime,
        )) {
            assertTrue(p, p in keep() || p in AppHidePlan.NEVER_HIDE)
        }
        val d = decide(AppHidePlan.NEVER_HIDE + camera + ime)
        assertTrue(d.hide.isEmpty())
    }

    @Test
    fun policyUpdateAndChildSwitchHideAndUnhide() {
        val candidates = setOf(facebook, duolingo, "org.khanacademy.android")
        // Child A may use Duolingo: hide Facebook and Khan.
        val a = decide(candidates, allowed = setOf(duolingo))
        assertEquals(setOf(facebook, "org.khanacademy.android"), a.hide)
        // Switch to child B who may use Khan: show Khan, hide Duolingo.
        val hiddenAfterA = a.hide
        val b = decide(candidates, allowed = setOf("org.khanacademy.android"), hidden = hiddenAfterA)
        assertEquals(setOf(duolingo), b.hide)
        assertEquals(setOf("org.khanacademy.android"), b.unhide)
        // Parent allows Facebook for a while: show it.
        val extra = decide(candidates, allowed = setOf(duolingo, facebook), hidden = setOf(facebook, "org.khanacademy.android"))
        assertTrue(facebook in extra.unhide)
        assertFalse(facebook in extra.hide)
    }

    @Test
    fun lockedOrScreenTimeUpHidesPreviouslyAllowedApps() {
        // allowedPackages is empty while locked or device time is up.
        val d = decide(setOf(duolingo, facebook), allowed = emptySet(), hidden = emptySet())
        assertTrue(duolingo in d.hide)
        assertTrue(facebook in d.hide)
    }

    @Test
    fun parentPauseUnhidesExceptStockSmsStillHeldBySmsRole() {
        val hidden = setOf(facebook, chrome, messages)
        val d = decide(hidden, paused = true, hidden = hidden, smsHidden = setOf(messages))
        assertTrue(d.hide.isEmpty())
        assertEquals(setOf(facebook, chrome), d.unhide)
        assertFalse(messages in d.unhide)
    }

    @Test
    fun playWindowKeepsPlayVisibleAndClosingHidesItAgain() {
        val candidates = setOf(play, facebook)
        val closed = decide(candidates, playOpen = false)
        assertTrue(play in closed.hide)
        val open = decide(candidates, playOpen = true, hidden = setOf(play, facebook))
        assertTrue(play in open.unhide)
        assertFalse(play in open.hide)
        assertFalse(facebook in open.unhide)
        val closedAgain = decide(candidates, playOpen = false, hidden = setOf(facebook))
        assertTrue(play in closedAgain.hide)
    }

    @Test
    fun notDeviceOwnerTouchesNothing() {
        val d = decide(setOf(facebook), owner = false, hidden = setOf(facebook))
        assertTrue(d.hide.isEmpty())
        assertTrue(d.unhide.isEmpty())
    }

    @Test
    fun suspendWhenHideFailsAndReleaseWhenHiddenOrAllowed() {
        val failed = setOf(facebook, "com.android.settings")
        val suspend = AppHidePlan.suspendFallback(failed, keep(allowed = setOf(duolingo)), emptySet())
        assertEquals(setOf(facebook), suspend)
        assertTrue(AppHidePlan.unsuspend(setOf(facebook), stillHiddenWanted = emptySet(), hiddenNow = emptySet()).contains(facebook))
        assertTrue(AppHidePlan.unsuspend(setOf(facebook), stillHiddenWanted = setOf(facebook), hiddenNow = setOf(facebook)).contains(facebook))
        assertTrue(AppHidePlan.unsuspend(setOf(facebook), stillHiddenWanted = setOf(facebook), hiddenNow = emptySet()).isEmpty())
        // Parent pause must not keep a fallback suspension in place.
        val paused = decide(setOf(facebook), paused = true, hidden = setOf(facebook))
        assertTrue(paused.hide.isEmpty())
        assertTrue(facebook in paused.unhide)
    }

    @Test
    fun lockTaskSystemHelpersCoverShareSheetPickersAndPermissions() {
        for (p in listOf(
            "android", "com.android.intentresolver", "com.google.android.documentsui",
            "com.google.android.permissioncontroller", "com.android.photopicker",
        )) {
            assertTrue(p, p in AppHidePlan.LOCK_TASK_SYSTEM)
        }
        assertFalse("com.google.android.gms" in AppHidePlan.LOCK_TASK_SYSTEM)
        assertFalse(facebook in AppHidePlan.LOCK_TASK_SYSTEM)
    }

    @Test
    fun lockTaskFeaturesBlockInTaskStartsOnAndroid11Plus() {
        val base = AppHidePlan.FEATURE_GLOBAL_ACTIONS or AppHidePlan.FEATURE_HOME
        assertEquals(base, AppHidePlan.lockTaskFeatures(28))
        assertEquals(base, AppHidePlan.lockTaskFeatures(29))
        assertEquals(base or AppHidePlan.FEATURE_BLOCK_IN_TASK, AppHidePlan.lockTaskFeatures(30))
        assertEquals(base or AppHidePlan.FEATURE_BLOCK_IN_TASK, AppHidePlan.lockTaskFeatures(34))
        assertEquals(64, AppHidePlan.FEATURE_BLOCK_IN_TASK)
    }
}
