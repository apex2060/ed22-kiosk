package org.ed22.kiosk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** installApp / kiosk.apps.install: request checks, APK checks, phases, staleness and the remote-command rules. */
class AppInstallPlanTest {
    private val now = 1_793_000_000_000L
    private val sha = "0878e9ecaa74dce4aaa1b5ab45759d50e29ee5aab3693986296c30b435c769ed"
    private val webCert = "a6062fd8ae6382738860ee5ebf87262131ed68f18a65efba12a6a5e00a49a93e"
    private val other = "b".repeat(64)
    private fun req(pkg: String = "org.ed22.web22", url: String = "https://example.org/a.apk", s: String = sha, vc: Any? = null, cert: String? = null) =
        JSONObject().put("url", url).put("sha256", s).put("package", pkg).apply { if (vc != null) put("versionCode", vc); if (cert != null) put("certSha256", cert) }

    @Test fun validRequestParses() {
        val (r, why) = AppInstallPlan.parse(req(vc = 3, s = sha.uppercase()))
        assertEquals("", why)
        assertEquals("org.ed22.web22", r!!.pkg); assertEquals(3L, r.versionCode); assertEquals(sha, r.sha256)
        assertEquals(3L, AppInstallPlan.parse(req(vc = "3")).first!!.versionCode)
        assertNull(AppInstallPlan.parse(req()).first!!.versionCode)
    }

    @Test fun badRequestsAreRefusedBeforeDownload() {
        assertEquals(AppInstallPlan.WHY_BAD_URL, AppInstallPlan.parse(req(url = "http://example.org/a.apk")).second)
        assertEquals(AppInstallPlan.WHY_BAD_URL, AppInstallPlan.parse(req(url = "file:///sdcard/a.apk")).second)
        assertEquals(AppInstallPlan.WHY_BAD_SHA, AppInstallPlan.parse(req(s = "abc")).second)
        assertEquals(AppInstallPlan.WHY_BAD_PACKAGE, AppInstallPlan.parse(req(pkg = "nodots")).second)
        assertEquals(AppInstallPlan.WHY_BAD_PACKAGE, AppInstallPlan.parse(null).second)
        assertEquals(AppInstallPlan.WHY_BAD_VERSION, AppInstallPlan.parse(req(vc = 0)).second)
        assertEquals(AppInstallPlan.WHY_BAD_VERSION, AppInstallPlan.parse(req(vc = 1.5)).second)
        assertEquals(AppInstallPlan.WHY_BAD_CERT, AppInstallPlan.parse(req(cert = "zz")).second)
    }

    @Test fun softphoneAndKioskAreProtected() {
        assertEquals(AppInstallPlan.WHY_PROTECTED, AppInstallPlan.parse(req(pkg = "com.apex2060.softphone")).second)
        assertEquals(AppInstallPlan.WHY_PROTECTED, AppInstallPlan.parse(req(pkg = "org.ed22.kiosk")).second)
        // Even if a request named another package, an APK that turns out to be a protected app is refused.
        val r = AppInstallPlan.parse(req(pkg = "com.example.app")).first!!
        assertEquals(AppInstallPlan.WHY_PACKAGE_MISMATCH, AppInstallPlan.checkApk(r, sha, "org.ed22.kiosk", 999, emptySet(), 1))
    }

    @Test fun apkChecks() {
        val r = AppInstallPlan.parse(req(vc = 3)).first!!
        assertEquals("", AppInstallPlan.checkApk(r, sha, "org.ed22.web22", 3, setOf(webCert), null))
        assertEquals(AppInstallPlan.WHY_SHA_MISMATCH, AppInstallPlan.checkApk(r, other, "org.ed22.web22", 3, setOf(webCert), null))
        assertEquals(AppInstallPlan.WHY_NOT_APK, AppInstallPlan.checkApk(r, sha, null, 0, emptySet(), null))
        assertEquals(AppInstallPlan.WHY_PACKAGE_MISMATCH, AppInstallPlan.checkApk(r, sha, "com.evil", 3, setOf(webCert), null))
        assertEquals(AppInstallPlan.WHY_VERSION_MISMATCH, AppInstallPlan.checkApk(r, sha, "org.ed22.web22", 2, setOf(webCert), null))
        // pinned cert for org.ed22.web22 always applies
        assertEquals(AppInstallPlan.WHY_CERT_MISMATCH, AppInstallPlan.checkApk(r, sha, "org.ed22.web22", 3, setOf(other), null))
        assertEquals(AppInstallPlan.WHY_CERT_MISMATCH, AppInstallPlan.checkApk(r, sha, "org.ed22.web22", 3, emptySet(), null))
        // downgrade refused; same version = already installed
        assertEquals(AppInstallPlan.WHY_DOWNGRADE, AppInstallPlan.checkApk(AppInstallPlan.parse(req()).first!!, sha, "org.ed22.web22", 2, setOf(webCert), 3))
        assertTrue(AppInstallPlan.alreadyInstalled(3, 3)); assertFalse(AppInstallPlan.alreadyInstalled(3, 2)); assertFalse(AppInstallPlan.alreadyInstalled(3, null))
    }

    @Test fun requestCertPinForOtherPackages() {
        val keytoolStyle = other.chunked(2).joinToString(":").uppercase()
        val r = AppInstallPlan.parse(req(pkg = "com.example.app", cert = keytoolStyle)).first!!
        assertEquals(other, r.certSha256)
        assertEquals("", AppInstallPlan.checkApk(r, sha, "com.example.app", 1, setOf(other), null))
        assertEquals(AppInstallPlan.WHY_CERT_MISMATCH, AppInstallPlan.checkApk(r, sha, "com.example.app", 1, setOf(webCert), null))
        // no pin at all for an unlisted package without certSha256
        val open = AppInstallPlan.parse(req(pkg = "com.example.app")).first!!
        assertEquals("", AppInstallPlan.checkApk(open, sha, "com.example.app", 1, setOf(webCert), null))
    }

    @Test fun urlOnlyRequestChecksOnlyWhatIsGiven() {
        val (r, why) = AppInstallPlan.parse(JSONObject().put("url", "https://example.org/a.apk"))
        assertEquals("", why)
        assertEquals("", r!!.sha256); assertEquals("", r.pkg)
        // any sha256 / package passes; pinned certs and protected apps still apply
        assertEquals("", AppInstallPlan.checkApk(r, other, "com.example.app", 1, emptySet(), null))
        assertEquals(AppInstallPlan.WHY_PROTECTED, AppInstallPlan.checkApk(r, other, "com.apex2060.softphone", 1, emptySet(), null))
        assertEquals(AppInstallPlan.WHY_PROTECTED, AppInstallPlan.checkApk(r, other, "org.ed22.kiosk", 999, emptySet(), null))
        assertEquals(AppInstallPlan.WHY_CERT_MISMATCH, AppInstallPlan.checkApk(r, other, "org.ed22.web22", 3, setOf(other), null))
        assertEquals("", AppInstallPlan.checkApk(r, other, "org.ed22.web22", 3, setOf(webCert), null))
        assertEquals(AppInstallPlan.WHY_DOWNGRADE, AppInstallPlan.checkApk(r, other, "org.ed22.web22", 2, setOf(webCert), 3))
        assertEquals(AppInstallPlan.WHY_NOT_APK, AppInstallPlan.checkApk(r, other, null, 0, emptySet(), null))
        // only sha256 given
        val shaOnly = AppInstallPlan.parse(JSONObject().put("url", "https://example.org/a.apk").put("sha256", sha)).first!!
        assertEquals(AppInstallPlan.WHY_SHA_MISMATCH, AppInstallPlan.checkApk(shaOnly, other, "com.example.app", 1, emptySet(), null))
    }

    @Test fun phasesBusyAndStale() {
        val r = AppInstallPlan.parse(req()).first!!
        val s = AppInstallPlan.start(r, "42", now, "remote")
        assertEquals("download", s.toJson().getString("phase"))
        assertTrue(AppInstallPlan.busy(s, now + 1000))
        assertFalse(AppInstallPlan.busy(s.copy(phase = AppInstallPlan.Phase.INSTALLED), now))
        assertFalse(AppInstallPlan.busy(s, now + AppInstallPlan.STALE_MS))
        val e = AppInstallPlan.expire(s, now + AppInstallPlan.STALE_MS)!!
        assertEquals(AppInstallPlan.Phase.FAILED, e.phase); assertEquals(AppInstallPlan.WHY_INTERRUPTED, e.why)
        assertEquals(s, AppInstallPlan.expire(s, now + 1))
        val j = s.toJson()
        for (k in listOf("id", "at", "phase", "ok", "why", "package", "versionCode", "source")) assertTrue(k, j.has(k))
        assertEquals(setOf("id", "at", "phase", "ok", "why", "package", "versionCode", "source"), s.toMap().keys)
        assertNotNull(AppInstallPlan.Phase.fromWire("verify"))
    }

    @Test fun remoteCommandIsTimedRunsWhileLockedAndIsListed() {
        val cmd = JSONObject().put("id", now.toString()).put("type", "installApp")
        assertTrue(RemoteCommands.decide(cmd, null, now + 1000, locked = true) { false }.run)
        val stale = RemoteCommands.decide(cmd, null, now + RemoteCommands.OPEN_APP_MAX_AGE_MS + 1, false) { true }
        assertFalse(stale.run); assertTrue(stale.handled)
        val noEpoch = RemoteCommands.decide(JSONObject().put("id", "abc").put("type", "installApp"), null, now, false) { true }
        assertFalse(noEpoch.run)
        assertFalse(RemoteCommands.decide(cmd, now.toString(), now, false) { true }.run)
        assertTrue("installApp" in RemoteCommands.FEATURES)
        assertTrue("installApp" in RemoteCommands.features(fullScreen = false, sdk = 26))
    }
}
