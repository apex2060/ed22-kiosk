package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** /mobile's quick settings (BRIDGE-SPEC.md): doc defaults and merge, the page gate, the /mobile URL check and reply shapes. */
class QuickSettingsTest {
    private val mobile = "https://us.ed22.org/mobile?headless=true"

    @Test
    fun missingOrBadKeysAreDefaults() {
        val d = QuickSettingsPlan.allowed(null)
        assertEquals(QuickSettingsPlan.Allowed(brightness = true, volume = true, switchAccounts = false, studentIds = emptyList()), d)
        assertEquals(d, QuickSettingsPlan.allowed(JSONObject()))
        assertEquals(d, QuickSettingsPlan.allowed(JSONObject().put("brightness", "no").put("volume", 0).put("studentIds", "abc")))
        assertEquals(d, QuickSettingsPlan.load(null))
        assertEquals(d, QuickSettingsPlan.load("not json"))
    }

    @Test
    fun docValuesWinAndWifiIsAlwaysOff() {
        val a = QuickSettingsPlan.allowed(
            JSONObject().put("brightness", false).put("wifi", true).put("switchAccounts", true)
                .put("studentIds", JSONArray().put("s1").put("").put(7).put("s2"))
        )
        assertFalse(a.brightness); assertTrue(a.volume); assertTrue(a.switchAccounts)
        assertEquals(listOf("s1", "s2"), a.studentIds)
        val j = a.toJson()
        assertFalse(j.getBoolean("wifi"))
        assertEquals(setOf("brightness", "volume", "wifi", "switchAccounts", "studentIds"), j.keySet())
        // The cached copy (prefs) reads back the same.
        assertEquals(a, QuickSettingsPlan.load(j.toString()))
        // Family parse ignores house-only keys, so a family doc that happens to carry them does not change allowed.
        val familyIgnores = QuickSettingsPlan.allowed(JSONObject().put("defaultView", "little").put("rotationLock", false))
        assertEquals(QuickSettingsPlan.Allowed(), familyIgnores)
        assertEquals(setOf("brightness", "volume", "wifi", "switchAccounts", "studentIds"), familyIgnores.toJson().keySet())
    }

    @Test
    fun houseDefaultViewAndRotationLockStayInsideAllowed() {
        val onlyHouse = QuickSettingsPlan.allowed(JSONObject().put("defaultView", "little").put("rotationLock", false), house = true)
        assertEquals("little", onlyHouse.defaultView); assertFalse(onlyHouse.rotationLock)
        assertTrue(onlyHouse.brightness); assertTrue(onlyHouse.volume)
        assertFalse(onlyHouse.switchAccounts); assertEquals(emptyList<String>(), onlyHouse.studentIds)
        val bad = QuickSettingsPlan.allowed(JSONObject().put("defaultView", "huge").put("rotationLock", "no"), house = true)
        assertEquals("auto", bad.defaultView); assertTrue(bad.rotationLock)
        val big = QuickSettingsPlan.allowed(JSONObject().put("defaultView", "big").put("brightness", false), house = true)
        assertEquals("big", big.defaultView); assertFalse(big.brightness); assertTrue(big.rotationLock)
        val j = onlyHouse.toJson(house = true)
        assertEquals(setOf("brightness", "volume", "wifi", "switchAccounts", "studentIds", "defaultView", "rotationLock"), j.keySet())
        assertEquals("little", j.getString("defaultView")); assertFalse(j.getBoolean("rotationLock"))
        assertEquals(onlyHouse, QuickSettingsPlan.load(j.toString(), house = true))
        // Family serialization of the same object still omits the house keys.
        assertEquals(setOf("brightness", "volume", "wifi", "switchAccounts", "studentIds"), onlyHouse.toJson().keySet())
    }

    @Test
    fun settersOnlyOnMobileTopFrame() {
        val all = QuickSettingsPlan.Allowed()
        for (m in listOf("setBrightness", "setVolume", "setMuted")) {
            assertNull(m, QuickSettingsPlan.gate(m, all, true, mobile))
            assertEquals(m, "not mobile", QuickSettingsPlan.gate(m, all, false, mobile))
            assertEquals(m, "not mobile", QuickSettingsPlan.gate(m, all, true, "https://us.ed22.org/study"))
            assertEquals(m, "not mobile", QuickSettingsPlan.gate(m, all, true, null))
        }
        // Getters and everything else stay open to every ed22.org page and frame.
        for (m in listOf("getQuickSettings", "getBrightness", "getVolume", "getWifi", "setActiveChild", "toast")) {
            assertNull(m, QuickSettingsPlan.gate(m, QuickSettingsPlan.Allowed(false, false), false, "https://us.ed22.org/study"))
        }
    }

    @Test
    fun settersFollowTheParentFlags() {
        val off = QuickSettingsPlan.Allowed(brightness = false, volume = false)
        assertEquals("not allowed", QuickSettingsPlan.gate("setBrightness", off, true, mobile))
        assertEquals("not allowed", QuickSettingsPlan.gate("setVolume", off, true, mobile))
        assertEquals("not allowed", QuickSettingsPlan.gate("setMuted", off, true, mobile))
        assertNull(QuickSettingsPlan.gate("setVolume", QuickSettingsPlan.Allowed(brightness = false), true, mobile))
        // Off /mobile the page learns only "not mobile", like the laptop.
        assertEquals("not mobile", QuickSettingsPlan.gate("setBrightness", off, true, "https://us.ed22.org/me"))
    }

    @Test
    fun mobileUrlCheck() {
        for (u in listOf(mobile, "https://ed22.org/mobile", "https://us.ed22.org/mobile/", "https://us.ed22.org/mobile#tool")) {
            assertTrue(u, QuickSettingsPlan.isMobile(u))
        }
        for (u in listOf(
            "http://us.ed22.org/mobile", "https://evil.com/mobile", "https://ed22.org.evil.com/mobile", "https://noted22.org/mobile",
            "https://us.ed22.org/mobile/x", "https://us.ed22.org/mobilex", "https://us.ed22.org/", "about:blank", "not a url",
        )) {
            assertFalse(u, QuickSettingsPlan.isMobile(u))
        }
    }

    @Test
    fun shapes() {
        assertEquals(0.05, QuickSettingsPlan.brightnessLevel(0.0), 1e-9)
        assertEquals(0.05, QuickSettingsPlan.brightnessLevel(0.01), 1e-9)
        assertEquals(0.55, QuickSettingsPlan.brightnessLevel(0.53), 1e-9)
        assertEquals(1.0, QuickSettingsPlan.brightnessLevel(3.0), 1e-9)
        val b = QuickSettingsPlan.brightness(0.4)
        assertEquals(setOf("supported", "level", "min", "step"), b.keySet())
        assertTrue(b.getBoolean("supported")); assertEquals(0.05, b.getDouble("min"), 1e-9); assertEquals(0.05, b.getDouble("step"), 1e-9)
        val v = QuickSettingsPlan.volume(5, 15, true)
        assertEquals(1.0 / 3, v.getDouble("level"), 1e-9); assertTrue(v.getBoolean("muted"))
        assertEquals(0.0, QuickSettingsPlan.volume(0, 0, false).getDouble("level"), 1e-9)
        assertEquals(0, QuickSettingsPlan.signal(-110)); assertEquals(60, QuickSettingsPlan.signal(-70)); assertEquals(100, QuickSettingsPlan.signal(-40))
    }

    @Test
    fun featureIsListed() {
        assertTrue(QuickSettingsPlan.FEATURE in RemoteCommands.FEATURES)
    }
}
