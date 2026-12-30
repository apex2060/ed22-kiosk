package org.ed22.kiosk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** House rotation: only an explicit house rotationLock overrides the page. */
class HolRotationPlanTest {
    @Test
    fun familyAndUnsetHouseLeaveThePageInCharge() {
        assertNull(HolRotationPlan.nativeMode(house = false, JSONObject().put("rotationLock", false)))
        assertNull(HolRotationPlan.nativeMode(house = true, null))
        assertNull(HolRotationPlan.nativeMode(house = true, JSONObject()))
        assertNull(HolRotationPlan.nativeMode(house = true, JSONObject().put("rotationLock", "no")))
        assertEquals("portrait", HolRotationPlan.pageRequest(true, JSONObject(), "portrait"))
        assertEquals("portrait", HolRotationPlan.pageRequest(false, JSONObject().put("rotationLock", false), "portrait"))
    }

    @Test
    fun unlockedHouseIgnoresPortraitAndLockedHouseStillAllowsAddonAuto() {
        val unlocked = JSONObject().put("rotationLock", false)
        assertEquals(HolRotationPlan.AUTO, HolRotationPlan.nativeMode(true, unlocked))
        assertEquals("auto", HolRotationPlan.pageRequest(true, unlocked, "portrait"))
        assertEquals("auto", HolRotationPlan.pageRequest(true, unlocked, "landscape"))
        val locked = JSONObject().put("rotationLock", true)
        assertEquals(HolRotationPlan.PORTRAIT, HolRotationPlan.nativeMode(true, locked))
        assertEquals("portrait", HolRotationPlan.pageRequest(true, locked, "portrait"))
        assertEquals("auto", HolRotationPlan.pageRequest(true, locked, "auto"))
    }
}
