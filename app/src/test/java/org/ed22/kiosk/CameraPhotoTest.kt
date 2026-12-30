package org.ed22.kiosk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** House cameraPhoto: stale / URL / visit / features / remote shape. Capture itself is Android-only. */
class CameraPhotoTest {
    private val now = 1_793_000_000_000L
    private val sid = "S98UaXvYQPw0YXalK7MD"
    private val file = "${now}-0123456789abcdef01234567.jpg"
    private val put = "https://storage.googleapis.com/homeschool-express-tvphotos/holSnap/$sid/$file" +
        "?X-Goog-Algorithm=GOOG4-RSA-SHA256&X-Goog-Signature=abc"

    private fun cmd(
        id: Any = now.toString(),
        camera: String = "front",
        put: String = this.put,
        exp: Long = now + 120_000,
    ) = JSONObject().put("id", id).put("type", CameraPhotoPlan.TYPE)
        .put("camera", camera).put("put", put).put("putExpiresAt", exp)

    @Test
    fun onlyHouseTopLevelCommandIsAccepted() {
        assertTrue(CameraPhotoPlan.accepts(holOn = true, fromTopLevel = true, CameraPhotoPlan.TYPE))
        assertFalse(CameraPhotoPlan.accepts(holOn = false, fromTopLevel = true, CameraPhotoPlan.TYPE))
        assertFalse(CameraPhotoPlan.accepts(holOn = true, fromTopLevel = false, CameraPhotoPlan.TYPE))
        assertFalse(CameraPhotoPlan.accepts(holOn = true, fromTopLevel = true, "ring"))
        assertFalse("cameraPhoto" in RemoteCommands.FEATURES)
    }

    @Test
    fun parseRequiresCameraPutAndExpiry() {
        val p = CameraPhotoPlan.parse(cmd())!!
        assertEquals(now.toString(), p.id)
        assertEquals("front", p.camera)
        assertEquals(put, p.put)
        assertEquals(now + 120_000, p.putExpiresAt)
        assertNull(CameraPhotoPlan.parse(JSONObject().put("id", now).put("type", "ring")))
        assertNull(CameraPhotoPlan.parse(cmd().apply { remove("putExpiresAt") }))
        assertEquals("back", CameraPhotoPlan.cameraFacing("back"))
        assertNull(CameraPhotoPlan.cameraFacing("side"))
    }

    @Test
    fun staleIdOrExpiredPutIsRefused() {
        assertFalse(CameraPhotoPlan.stale(now.toString(), now + 1, now))
        assertTrue(CameraPhotoPlan.stale("abc", now + 1, now))
        assertTrue(CameraPhotoPlan.stale((now - 60_001).toString(), now + 1, now))
        assertFalse(CameraPhotoPlan.stale((now - 60_000).toString(), now + 1, now))
        assertTrue(CameraPhotoPlan.stale((now + 60_001).toString(), now + 120_000, now))
        assertTrue(CameraPhotoPlan.stale(now.toString(), now, now))
        assertTrue(CameraPhotoPlan.stale(now.toString(), null, now))
        assertEquals(60_000L, CameraPhotoPlan.MAX_AGE_MS)
    }

    @Test
    fun putUrlAllowsOnlyThisTabletHolSnapJpeg() {
        assertEquals(put, CameraPhotoPlan.putUrl(put, sid))
        assertNull(CameraPhotoPlan.putUrl(put.replace("https://", "http://"), sid))
        assertNull(CameraPhotoPlan.putUrl(put.replace("storage.googleapis.com", "evil.example"), sid))
        assertNull(CameraPhotoPlan.putUrl(put.replace("storage.googleapis.com", "storage.googleapis.com:443"), sid))
        assertNull(CameraPhotoPlan.putUrl(put.replace("https://", "https://user@"), sid))
        assertNull(CameraPhotoPlan.putUrl(put.replace(sid, "OtherServiceId12"), sid))
        assertNull(CameraPhotoPlan.putUrl(put.substringBefore("?"), sid))
        assertNull(CameraPhotoPlan.putUrl(put.replace(".jpg", ".png"), sid))
        assertNull(CameraPhotoPlan.putUrl(put.replace("/holSnap/", "/other/"), sid))
        assertNull(CameraPhotoPlan.putUrl(put.replace("homeschool-express-tvphotos", "other-bucket"), sid))
        assertNull(CameraPhotoPlan.putUrl("$put#frag", sid))
        assertNull(CameraPhotoPlan.putUrl(put, "short"))
        assertNull(CameraPhotoPlan.putUrl(null, sid))
    }

    @Test
    fun visitingOrChildOrBusyRefusesBeforeCapture() {
        assertEquals("visiting", CameraPhotoPlan.refuseStart(true, false, false, true, true, true))
        assertEquals("child", CameraPhotoPlan.refuseStart(false, true, false, true, true, true))
        assertEquals("busy", CameraPhotoPlan.refuseStart(false, false, true, true, true, true))
        assertEquals("rate", CameraPhotoPlan.refuseStart(false, false, false, false, true, true))
        assertEquals("permission", CameraPhotoPlan.refuseStart(false, false, false, true, false, true))
        assertEquals("no camera", CameraPhotoPlan.refuseStart(false, false, false, true, true, false))
        assertNull(CameraPhotoPlan.refuseStart(false, false, false, true, true, true))
        assertTrue(CameraPhotoPlan.childSignedIn("ava", null, null))
        assertTrue(CameraPhotoPlan.childSignedIn(null, "ava", null))
        assertTrue(CameraPhotoPlan.childSignedIn(null, null, "ava"))
        assertFalse(CameraPhotoPlan.childSignedIn(null, "", null))
        assertTrue(CameraPhotoPlan.busy(true, false, false))
        assertTrue(CameraPhotoPlan.busy(false, true, false))
        assertTrue(CameraPhotoPlan.busy(false, false, true))
        assertEquals("cancelled", CameraPhotoPlan.cancelWhy(true, false))
        assertEquals("cancelled", CameraPhotoPlan.cancelWhy(false, true))
        assertNull(CameraPhotoPlan.cancelWhy(false, false))
    }

    @Test
    fun rateLimitIsSixPerTenMinutes() {
        val recent = (0 until 6).map { now - it * 1_000L }
        assertFalse(CameraPhotoPlan.rateOk(recent, now))
        assertTrue(CameraPhotoPlan.rateOk(recent.drop(1), now))
        assertTrue(CameraPhotoPlan.rateOk(listOf(now - CameraPhotoPlan.RATE_WINDOW_MS), now))
        assertEquals(6, CameraPhotoPlan.RATE_MAX)
    }

    @Test
    fun jpegBoundsAndScale() {
        assertFalse(CameraPhotoPlan.jpegOk(1023))
        assertTrue(CameraPhotoPlan.jpegOk(1024))
        assertTrue(CameraPhotoPlan.jpegOk(5 * 1024 * 1024))
        assertFalse(CameraPhotoPlan.jpegOk(5 * 1024 * 1024 + 1))
        assertEquals(1600 to 900, CameraPhotoPlan.scale(3200, 1800))
        assertEquals(800 to 600, CameraPhotoPlan.scale(800, 600))
        assertEquals(80, CameraPhotoPlan.JPEG_QUALITY)
        assertEquals(3_000L, CameraPhotoPlan.NOTICE_MS)
        assertTrue(CameraPhotoPlan.noticeText("front").contains("front camera"))
        assertTrue(CameraPhotoPlan.noticeText("back").contains("back camera"))
    }

    @Test
    fun featuresDropCameraPhotoWhenPermissionIsLost() {
        val with = CameraPhotoPlan.explorerFeatures(listOf("dns", "playWindow", "cameraPhoto"), cameraGranted = true)
        assertTrue("cameraPhoto" in with)
        assertTrue("dns" in with)
        assertTrue("playWindow" in with)
        val lost = CameraPhotoPlan.explorerFeatures(with, cameraGranted = false)
        assertFalse("cameraPhoto" in lost)
        assertTrue("dns" in lost)
        assertTrue("playWindow" in lost)
        val first = CameraPhotoPlan.explorerFeatures(null, cameraGranted = true)
        assertEquals(listOf("dns", "cameraPhoto"), first)
    }

    @Test
    fun signedPutIsStrippedFromThePagePolicy() {
        val policy = JSONObject().put("locked", false).put("command", cmd())
        val stripped = CameraPhotoPlan.stripPutFromPolicy(policy)
        assertFalse(stripped.getJSONObject("command").has("put"))
        assertEquals("front", stripped.getJSONObject("command").getString("camera"))
        assertTrue(policy.getJSONObject("command").has("put"))
        val other = JSONObject().put("command", JSONObject().put("type", "ring").put("id", "1"))
        assertEquals(other.toString(), CameraPhotoPlan.stripPutFromPolicy(other).toString())
    }

    @Test
    fun remoteShapeAndProgressCannotReplaceFinal() {
        val notice = CameraPhotoPlan.progress("1", "front", "notice", 5L)
        assertEquals(setOf("id", "ok", "why", "at", "camera", "phase"), notice.keys)
        assertEquals(true, notice["ok"]); assertEquals("notice", notice["phase"]); assertEquals("", notice["why"])
        val done = CameraPhotoPlan.done("1", "front", 6L)
        assertEquals(true, done["ok"]); assertEquals("done", done["phase"]); assertEquals("", done["why"])
        val fail = CameraPhotoPlan.fail("1", "back", "stale", 7L)
        assertEquals(false, fail["ok"]); assertEquals("stale", fail["why"]); assertEquals("back", fail["camera"])
        assertTrue(CameraPhotoPlan.keepFinal(false, "notice"))
        assertFalse(CameraPhotoPlan.keepFinal(true, "uploading"))
        assertTrue(CameraPhotoPlan.keepFinal(true, "done"))
        val ring = RingPlan.remote("1", true, "", 5L)
        assertEquals(setOf("id", "ok", "why", "at"), ring.keys)
    }

    @Test
    fun cameraPhotoIsUnknownToFamilyDecideAndRunsOncePerId() {
        val d = RemoteCommands.decide(cmd(), null, now, locked = true) { false }
        assertTrue(d.run); assertTrue(d.handled)
        val again = RemoteCommands.decide(cmd(), now.toString(), now, false) { true }
        assertFalse(again.run); assertFalse(again.handled)
    }
}
