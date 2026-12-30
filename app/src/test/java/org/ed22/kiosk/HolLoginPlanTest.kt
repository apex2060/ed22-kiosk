package org.ed22.kiosk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HolLoginPlanTest {
    private val now = 1_793_000_000_000L

    @Test fun onlyHouseTopLevelLoginIsAccepted() {
        assertTrue(HolLoginPlan.accepts(true, true, "holLogin"))
        assertFalse(HolLoginPlan.accepts(false, true, "holLogin"))
        assertFalse(HolLoginPlan.accepts(true, false, "holLogin"))
        assertFalse("holLogin" in RemoteCommands.FEATURES)
    }

    @Test fun staleAfterTwoMinutesOrFarFuture() {
        assertFalse(HolLoginPlan.stale(now.toString(), now))
        assertTrue(HolLoginPlan.stale((now - 120_001).toString(), now))
        assertFalse(HolLoginPlan.stale((now - 120_000).toString(), now))
        assertTrue(HolLoginPlan.stale((now + 60_001).toString(), now))
        assertTrue(HolLoginPlan.stale("nope", now))
    }

    @Test fun busyAndUnknownVisitRefuseBeforeClaim() {
        assertEquals("busy", HolLoginPlan.refuseStart(false, null, cameraBusy = true, playOpen = false, paused = false, loginBusy = false))
        assertEquals("busy", HolLoginPlan.refuseStart(false, null, false, playOpen = true, paused = false, loginBusy = false))
        assertEquals("visiting", HolLoginPlan.refuseStart(true, null, false, false, false, false))
        assertNull(HolLoginPlan.refuseStart(true, "res1", false, false, false, false))
        assertNull(HolLoginPlan.refuseStart(false, null, false, false, false, false))
    }

    @Test fun claimMustMatchHouseAndStillBeOpen() {
        assertNull(HolLoginPlan.refuseClaim("house1", "house1", now + 1, now))
        assertEquals("wrong house", HolLoginPlan.refuseClaim("other", "house1", now + 1, now))
        assertEquals("visit", HolLoginPlan.refuseClaim("house1", "house1", now, now))
        assertEquals("visiting", HolLoginPlan.refuseVisit(true, "res1", "res2"))
        assertNull(HolLoginPlan.refuseVisit(true, "res1", "res1"))
        assertNull(HolLoginPlan.refuseVisit(false, null, "res2"))
    }

    @Test fun scopedLogoutIgnoresOnlyWhenBothIdsDiffer() {
        assertEquals(HolLoginPlan.Logout.END, HolLoginPlan.logout(null, true, "res1", null))
        assertEquals(HolLoginPlan.Logout.END, HolLoginPlan.logout("res1", true, "res1", null))
        assertEquals(HolLoginPlan.Logout.IGNORE, HolLoginPlan.logout("res2", true, "res1", null))
        assertEquals(HolLoginPlan.Logout.END, HolLoginPlan.logout("res1", true, null, null))
        assertEquals(HolLoginPlan.Logout.CANCEL_LOGIN, HolLoginPlan.logout("res1", false, null, "res1"))
        assertEquals(HolLoginPlan.Logout.IGNORE, HolLoginPlan.logout("res2", false, null, "res1"))
        assertEquals(HolLoginPlan.Logout.IGNORE, HolLoginPlan.logout("res2", false, null, null))
        val ignored = JSONObject().put("type", "holLogout").put("reserveId", "res2")
        assertTrue(HolLoginPlan.hideLogoutFromPage(ignored, true, "res1", null))
        val legacy = JSONObject().put("type", "holLogout")
        assertFalse(HolLoginPlan.hideLogoutFromPage(legacy, true, "res1", null))
    }

    @Test fun pageHoldAndClaimCode() {
        assertTrue(HolLoginPlan.holdPageOnEnd(true, true, "res1", "res1"))
        assertFalse(HolLoginPlan.holdPageOnEnd(false, true, "res1", "res1"))
        assertFalse(HolLoginPlan.holdPageOnEnd(true, true, "res1", "res2"))
        assertFalse(HolLoginPlan.holdPageOnEnd(true, true, null, "res1"))
        assertEquals("expired", HolLoginPlan.claimWhy(JSONObject().put("code", "expired").put("error", "Login expired")))
        assertEquals("Login expired", HolLoginPlan.claimWhy(JSONObject().put("error", "Login expired")))
        assertEquals("claim", HolLoginPlan.claimWhy(null))
        assertEquals(30_000L, HolLoginPlan.TOKEN_TTL_MS)
    }

    @Test fun sessionClearKeepsAnInFlightOrNewerSession() {
        assertFalse(HolLoginPlan.clearSession(true, "old", "res1", "new", "res1"))
        assertTrue(HolLoginPlan.clearSession(false, "loginA", "res1", "loginA", "res1"))
        assertFalse(HolLoginPlan.clearSession(false, "loginA", "res1", "loginB", "res1"))
        assertTrue(HolLoginPlan.clearSession(false, null, "res1", "loginB", "res1"))
        assertFalse(HolLoginPlan.clearSession(false, null, "res1", "loginB", "res2"))
    }

    @Test fun bridgeAndFeaturesAndClaimParse() {
        assertTrue(HolLoginPlan.bridgeAllowed(true, "https://us.ed22.org/mobile?headless=true"))
        assertFalse(HolLoginPlan.bridgeAllowed(false, "https://us.ed22.org/mobile"))
        assertFalse(HolLoginPlan.bridgeAllowed(true, "https://us.ed22.org/me"))
        assertTrue("holLogin" in HolLoginPlan.features(listOf("dns")))
        val body = JSONObject().put("ok", true).put("customToken", "tok").put("studentId", "s1")
            .put("reserveId", "r1").put("serviceId", "house1").put("endsAtMs", now + 1000)
        val claim = HolLoginPlan.parseClaim(body, "loginloginlogin1", "cmd1")!!
        assertEquals("tok", claim.pageJson().getString("customToken"))
        assertEquals("loginloginlogin1", HolLoginPlan.loginId("loginloginlogin1"))
        assertNull(HolLoginPlan.loginId("short"))
        assertTrue(HolLoginPlan.tokenExpired(now, now + HolLoginPlan.TOKEN_TTL_MS))
    }
}
