package org.ed22.kiosk

import org.json.JSONObject

/**
 * Installing another app from an https APK link (pure rules, JVM-tested; stored by [Prefs], run by [AppInstall]).
 *
 * Started by `policy.command` `{id: '<epoch ms>', type: 'installApp', url, sha256?, package?, versionCode?, certSha256?}` or by
 * `kiosk.install(url, {sha256?, package?, versionCode?, certSha256?})` from an ed22.org page. Approval and authentication
 * happen on the Ed22 side; the kiosk only checks what it is given (plus the protected apps and pinned certs). One at a time.
 * Phases: download -> verify -> install -> installed, or failed at any step. The installed app then appears in
 * `status.installedApps`; allowing it for children stays with /me (policy.allowedApps), the kiosk never writes policy.
 */
object AppInstallPlan {
    const val FEATURE = "installApp"
    const val TYPE = "installApp"
    const val MAX_APK_BYTES = 200L * 1024 * 1024

    /** A flow that has not finished after this long (process killed mid-download / no installer answer) is failed. */
    const val STALE_MS = 15 * 60_000L

    /** Never installed, updated or downgraded through this path (they have their own release channels). */
    val PROTECTED = setOf("com.apex2060.softphone", "org.ed22.kiosk")

    /**
     * Signing certificates pinned per package (SHA-256 of the DER cert, lowercase hex). For a listed package the APK must
     * be signed by one of these, whatever the request says. Other packages can pin with the request's `certSha256`.
     */
    val PINNED_CERTS: Map<String, Set<String>> = mapOf(
        // 22Web for Android (apex2060/ed22-22web-android release key)
        "org.ed22.web22" to setOf("a6062fd8ae6382738860ee5ebf87262131ed68f18a65efba12a6a5e00a49a93e"),
    ) + AppBridgePlan.pinnedCerts() // apps on the generic bridge, once their release cert is set

    // why codes (exact strings the web side may show / match on)
    const val WHY_BAD_URL = "The APK link must be https"
    const val WHY_BAD_SHA = "sha256 must be 64 hex characters"
    const val WHY_BAD_PACKAGE = "package is missing or not a valid package name"
    const val WHY_BAD_VERSION = "versionCode must be a positive number"
    const val WHY_BAD_CERT = "certSha256 must be 64 hex characters"
    const val WHY_PROTECTED = "This app can't be installed or changed this way"
    const val WHY_NOT_OWNER = "Silent install needs Little Explorer to be device owner"
    const val WHY_BUSY = "Another install is still running"
    const val WHY_DOWNLOAD = "Could not download the APK"
    const val WHY_TOO_LARGE = "The APK is larger than 200 MB"
    const val WHY_SHA_MISMATCH = "The download's SHA-256 did not match"
    const val WHY_NOT_APK = "The download is not a valid APK"
    const val WHY_PACKAGE_MISMATCH = "The APK is a different app than the package requested"
    const val WHY_VERSION_MISMATCH = "The APK's versionCode is not the one requested"
    const val WHY_DOWNGRADE = "A newer version is already installed"
    const val WHY_CERT_MISMATCH = "The APK is not signed by the expected certificate"
    const val WHY_NEEDS_CONFIRM = "Android asked for confirmation (not device owner?)"
    const val WHY_INSTALL_FAILED = "Android could not install the app"
    const val WHY_INTERRUPTED = "The install was interrupted; start it again"
    const val WHY_ALREADY = "Already installed"

    enum class Phase {
        DOWNLOAD, VERIFY, INSTALL, INSTALLED, FAILED;

        val wire: String get() = name.lowercase()

        companion object {
            fun fromWire(s: String?): Phase? = entries.firstOrNull { it.wire == s }
        }
    }

    val TERMINAL = setOf(Phase.INSTALLED, Phase.FAILED)

    /** [sha256] / [pkg] empty = not given (then not checked; the package comes from the APK). */
    data class Request(val url: String, val sha256: String, val pkg: String, val versionCode: Long?, val certSha256: String?)

    /** Stored flow and the helper / event / status payload. [versionCode] is the APK's once known (else the requested one). */
    data class State(
        val id: String,
        val at: Long,
        val phase: Phase,
        val ok: Boolean,
        val why: String,
        val pkg: String,
        val versionCode: Long?,
        val source: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("at", at).put("phase", phase.wire).put("ok", ok).put("why", why)
            .put("package", pkg).put("versionCode", versionCode ?: JSONObject.NULL).put("source", source)

        fun toMap(): Map<String, Any> = mapOf(
            "id" to id, "at" to at, "phase" to phase.wire, "ok" to ok, "why" to why,
            "package" to pkg, "versionCode" to (versionCode ?: 0L), "source" to source,
        )
    }

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val PKG = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

    private fun str(o: JSONObject, k: String): String = o.opt(k)?.takeUnless { it == JSONObject.NULL }?.toString()?.trim().orEmpty()

    /** Normalises a cert digest: lowercase, colons/spaces removed ("A6:06:…" from keytool works too). */
    fun normCert(s: String): String = s.lowercase().replace(":", "").replace(" ", "")

    /** The request, or the why it is refused (checked before anything is downloaded). */
    fun parse(o: JSONObject?): Pair<Request?, String> {
        if (o == null) return null to WHY_BAD_PACKAGE
        val pkg = str(o, "package")
        if (pkg.isNotEmpty() && (!PKG.matches(pkg) || pkg.length > 200)) return null to WHY_BAD_PACKAGE
        if (pkg in PROTECTED) return null to WHY_PROTECTED
        val url = str(o, "url")
        val u = runCatching { java.net.URI(url) }.getOrNull()
        if (u == null || !u.scheme.equals("https", true) || u.host.isNullOrBlank()) return null to WHY_BAD_URL
        val sha = str(o, "sha256").lowercase()
        if (sha.isNotEmpty() && !HEX64.matches(sha)) return null to WHY_BAD_SHA
        val vcRaw = o.opt("versionCode")?.takeUnless { it == JSONObject.NULL }
        val vc: Long? = when (vcRaw) {
            null -> null
            is Number -> vcRaw.toDouble().let { d -> if (d >= 1 && d == Math.floor(d)) d.toLong() else return null to WHY_BAD_VERSION }
            is String -> vcRaw.trim().toLongOrNull()?.takeIf { it >= 1 } ?: if (vcRaw.isBlank()) null else return null to WHY_BAD_VERSION
            else -> return null to WHY_BAD_VERSION
        }
        val cert = str(o, "certSha256").takeIf { it.isNotEmpty() }?.let(::normCert)
        if (cert != null && !HEX64.matches(cert)) return null to WHY_BAD_CERT
        return Request(url, sha, pkg, vc, cert) to ""
    }

    /** True while a flow is running and not yet stale. */
    fun busy(s: State?, now: Long): Boolean = s != null && s.phase !in TERMINAL && now - s.at < STALE_MS

    /** A running flow older than [STALE_MS] becomes failed (interrupted); anything else is returned unchanged. */
    fun expire(s: State?, now: Long): State? =
        if (s != null && s.phase !in TERMINAL && now - s.at >= STALE_MS) s.copy(phase = Phase.FAILED, ok = false, why = WHY_INTERRUPTED) else s

    fun start(r: Request, id: String, now: Long, source: String): State = State(id, now, Phase.DOWNLOAD, false, "", r.pkg, r.versionCode, source)

    fun fail(id: String, now: Long, why: String, pkg: String, versionCode: Long?, source: String): State =
        State(id, now, Phase.FAILED, false, why, pkg, versionCode, source)

    /** What the downloaded APK must satisfy. [apkPackage] null = not a parsable APK. Returns the why, or "" when it may install. */
    fun checkApk(
        r: Request,
        actualSha256: String,
        apkPackage: String?,
        apkVersionCode: Long,
        apkCerts: Set<String>,
        installedVersionCode: Long?,
    ): String {
        if (r.sha256.isNotEmpty() && actualSha256.lowercase() != r.sha256) return WHY_SHA_MISMATCH
        if (apkPackage == null) return WHY_NOT_APK
        if (r.pkg.isNotEmpty() && apkPackage != r.pkg) return WHY_PACKAGE_MISMATCH
        if (apkPackage in PROTECTED) return WHY_PROTECTED
        if (r.versionCode != null && apkVersionCode != r.versionCode) return WHY_VERSION_MISMATCH
        val certs = apkCerts.map(::normCert).toSet()
        PINNED_CERTS[apkPackage]?.let { pins -> if (certs.none { it in pins }) return WHY_CERT_MISMATCH }
        if (r.certSha256 != null && r.certSha256 !in certs) return WHY_CERT_MISMATCH
        if (installedVersionCode != null && apkVersionCode < installedVersionCode) return WHY_DOWNGRADE
        return ""
    }

    /** Same versionCode already installed: nothing to do, reported as installed with [WHY_ALREADY]. */
    fun alreadyInstalled(apkVersionCode: Long, installedVersionCode: Long?): Boolean = installedVersionCode == apkVersionCode
}
