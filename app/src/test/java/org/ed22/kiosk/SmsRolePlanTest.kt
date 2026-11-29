package org.ed22.kiosk

import org.junit.Assert.*
import org.junit.Test

class SmsRolePlanTest {
    private val pin = AppBridgePlan.pinnedCerts()[SmsRolePlan.PKG].orEmpty()
    private val good = pin.first()

    @Test fun pinnedCertIsTheReleaseKey() {
        assertEquals(setOf("1f2cdf9bd14d4e3a0c72521f13d9b4d2d64e7e09aced682987f43b1381474cda"), pin)
        assertTrue(good in AppInstallPlan.PINNED_CERTS[SmsRolePlan.PKG].orEmpty())
    }

    @Test fun verifyNeedsInstallAndPinnedCert() {
        assertEquals(SmsRolePlan.WHY_NOT_INSTALLED, SmsRolePlan.verified(false, emptySet()))
        assertEquals(SmsRolePlan.WHY_UNVERIFIED, SmsRolePlan.verified(true, setOf("ab".repeat(32))))
        assertEquals(SmsRolePlan.WHY_UNVERIFIED, SmsRolePlan.verified(true, setOf(good), pinned = emptySet()))
        assertEquals(SmsRolePlan.WHY_OK, SmsRolePlan.verified(true, setOf(good.uppercase())))
    }

    @Test fun setDefaultOnlyWhenAllowedAndNeeded() {
        assertTrue(SmsRolePlan.shouldSetDefault(true, true, "", "com.google.android.apps.messaging"))
        assertTrue(SmsRolePlan.shouldSetDefault(true, true, "", null))
        assertFalse(SmsRolePlan.shouldSetDefault(true, true, "", SmsRolePlan.PKG))
        assertFalse(SmsRolePlan.shouldSetDefault(false, true, "", null))
        assertFalse(SmsRolePlan.shouldSetDefault(true, false, "", null))
        assertFalse(SmsRolePlan.shouldSetDefault(true, true, SmsRolePlan.WHY_UNVERIFIED, null))
    }

    @Test fun hidesStockOnlyAfterRoleConfirmed() {
        val stock = setOf("com.google.android.apps.messaging", "com.samsung.android.messaging")
        val d = SmsRolePlan.decide(true, true, "", SmsRolePlan.PKG, stock, "com.example.othersms", emptySet())
        assertTrue(d.ok)
        assertEquals(stock + "com.example.othersms", d.hide)
        assertTrue(d.unhide.isEmpty())
        // Role change didn't take: hide nothing.
        val f = SmsRolePlan.decide(true, true, "", "com.google.android.apps.messaging", stock, null, emptySet())
        assertEquals(SmsRolePlan.WHY_ROLE_FAILED, f.why); assertTrue(f.hide.isEmpty())
    }

    @Test fun neverHidesProtectedApps() {
        val d = SmsRolePlan.decide(true, true, "", SmsRolePlan.PKG, setOf("com.android.mms"), "com.android.phone", emptySet())
        assertEquals(setOf("com.android.mms"), d.hide)
        val e = SmsRolePlan.decide(true, true, "", SmsRolePlan.PKG, emptySet(), SmsRolePlan.PKG, emptySet())
        assertTrue(e.hide.isEmpty())
    }

    @Test fun restoresStockWhen22TextGoesAway() {
        val was = setOf("com.google.android.apps.messaging")
        val d = SmsRolePlan.decide(true, true, SmsRolePlan.WHY_NOT_INSTALLED, "com.google.android.apps.messaging", was, null, was)
        assertEquals(was, d.unhide); assertTrue(d.hide.isEmpty())
        val u = SmsRolePlan.decide(true, true, SmsRolePlan.WHY_UNVERIFIED, SmsRolePlan.PKG, was, null, was)
        assertEquals(was, u.unhide)
    }

    @Test fun idempotentWhenAlreadyApplied() {
        val was = setOf("com.google.android.apps.messaging")
        val d = SmsRolePlan.decide(true, true, "", SmsRolePlan.PKG, was, null, was)
        assertTrue(d.hide.isEmpty()); assertTrue(d.unhide.isEmpty()); assertTrue(d.ok)
    }

    @Test fun notOwnerTouchesNothing() {
        val d = SmsRolePlan.decide(false, true, "", SmsRolePlan.PKG, setOf("com.android.mms"), null, setOf("com.android.mms"))
        assertEquals(SmsRolePlan.WHY_NOT_OWNER, d.why); assertTrue(d.hide.isEmpty() && d.unhide.isEmpty())
    }

    @Test fun statusShape() {
        val d = SmsRolePlan.Decision(emptySet(), emptySet(), "")
        assertEquals(mapOf("ok" to true, "why" to "", "default" to SmsRolePlan.PKG, "hidden" to listOf("a", "b")),
            SmsRolePlan.status(d, SmsRolePlan.PKG, setOf("b", "a")))
    }
}
