package org.ed22.kiosk

import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * House-tablet remote still photo (`cameraPhoto`): pure decisions, JVM-tested.
 * Capture, the on-screen notice and the upload live in [CameraPhoto].
 *
 * Only a House of Learning tablet runs this, and only from the explorer doc's top-level `command`.
 * Family devices ignore the type. There is no page-bridge entry point.
 */
object CameraPhotoPlan {
    const val TYPE = "cameraPhoto"
    const val FEATURE = "cameraPhoto"

    const val MAX_AGE_MS = 60_000L
    /** Ids this far ahead of the tablet clock are treated as stale (clock skew). */
    const val MAX_FUTURE_MS = 60_000L
    const val NOTICE_MS = 3_000L
    const val MAX_SIDE_PX = 1600
    const val JPEG_QUALITY = 80
    const val MIN_BYTES = 1024
    const val MAX_BYTES = 5 * 1024 * 1024
    const val RATE_MAX = 6
    const val RATE_WINDOW_MS = 10 * 60_000L
    const val HOST = "storage.googleapis.com"
    const val BUCKET = "homeschool-express-tvphotos"

    const val WHY_STALE = "stale"
    const val WHY_VISITING = "visiting"
    const val WHY_CHILD = "child"
    const val WHY_BUSY = "busy"
    const val WHY_CANCELLED = "cancelled"
    const val WHY_NO_CAMERA = "no camera"
    const val WHY_PERMISSION = "permission"
    const val WHY_UPLOAD = "upload"
    const val WHY_URL = "url"
    const val WHY_NOTICE = "notice"
    const val WHY_RATE = "rate"
    const val WHY_CAMERA = "camera"

    const val PHASE_NOTICE = "notice"
    const val PHASE_UPLOADING = "uploading"
    const val PHASE_DONE = "done"

    private val FILE = Regex("""^(\d{10,16})-([0-9a-f]{24})\.jpg$""")
    private val SERVICE = Regex("""^[A-Za-z0-9]{6,40}$""")

    data class Command(
        val id: String,
        val camera: String,
        val put: String,
        val putExpiresAt: Long,
    )

    /** House explorer top-level command only. Family tablets and `policy.command` never run this. */
    fun accepts(holOn: Boolean, fromTopLevel: Boolean, type: String?): Boolean =
        holOn && fromTopLevel && type == TYPE

    fun parse(cmd: JSONObject?): Command? {
        if (cmd == null || cmd.optString("type") != TYPE) return null
        val id = RemoteCommands.id(cmd) ?: return null
        val camera = cmd.optString("camera")
        val put = cmd.optString("put")
        val exp = (cmd.opt("putExpiresAt") as? Number)?.toLong() ?: return null
        if (camera.isBlank() || put.isBlank()) return null
        return Command(id, camera, put, exp)
    }

    fun cameraFacing(camera: String?): String? = when (camera) {
        "front", "back" -> camera
        else -> null
    }

    /**
     * [id] must be epoch ms, no older than [MAX_AGE_MS], and not far in the future.
     * [putExpiresAt] must still be in the future.
     */
    fun stale(id: String?, putExpiresAt: Long?, nowMs: Long): Boolean {
        val sent = id?.toLongOrNull() ?: return true
        if (nowMs - sent > MAX_AGE_MS) return true
        if (sent - nowMs > MAX_FUTURE_MS) return true
        if (putExpiresAt == null || nowMs >= putExpiresAt) return true
        return false
    }

    /**
     * Signed PUT URL: https://storage.googleapis.com/homeschool-express-tvphotos/holSnap/{serviceId}/<epoch ms>-<24 hex>.jpg
     * with a query string. No other host, port, userinfo, or path.
     */
    fun putUrl(raw: String?, serviceId: String?): String? {
        val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val sid = serviceId?.takeIf { SERVICE.matches(it) } ?: return null
        val uri = runCatching { URI(s) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase(Locale.US) != "https") return null
        if (uri.host?.lowercase(Locale.US) != HOST) return null
        if (uri.port != -1) return null
        if (!uri.userInfo.isNullOrEmpty()) return null
        if (uri.rawQuery.isNullOrBlank()) return null
        if (uri.fragment != null) return null
        val path = uri.path ?: return null
        val prefix = "/$BUCKET/holSnap/$sid/"
        if (!path.startsWith(prefix)) return null
        val file = path.removePrefix(prefix)
        if (file.contains('/') || !FILE.matches(file)) return null
        return s
    }

    fun childSignedIn(visitStudentId: String?, activeStudentId: String?, explorerStudentId: String?): Boolean =
        !visitStudentId.isNullOrBlank() || !activeStudentId.isNullOrBlank() || !explorerStudentId.isNullOrBlank()

    fun busy(inProgress: Boolean, playOpen: Boolean, parentPause: Boolean): Boolean =
        inProgress || playOpen || parentPause

    /** Why a capture must not start, or null when it may. URL is checked before the notice. */
    fun refuseStart(
        visiting: Boolean,
        child: Boolean,
        busy: Boolean,
        rateOk: Boolean,
        permission: Boolean,
        hasCamera: Boolean,
    ): String? = when {
        visiting -> WHY_VISITING
        child -> WHY_CHILD
        busy -> WHY_BUSY
        !rateOk -> WHY_RATE
        !permission -> WHY_PERMISSION
        !hasCamera -> WHY_NO_CAMERA
        else -> null
    }

    /** A visit or child sign-in that begins after the notice started cancels the capture. */
    fun cancelWhy(visiting: Boolean, child: Boolean): String? = when {
        visiting || child -> WHY_CANCELLED
        else -> null
    }

    fun rateOk(recentMs: List<Long>, nowMs: Long): Boolean =
        recentMs.count { nowMs - it in 0 until RATE_WINDOW_MS } < RATE_MAX

    fun trimRate(recentMs: List<Long>, nowMs: Long): List<Long> =
        recentMs.filter { nowMs - it in 0 until RATE_WINDOW_MS }

    fun jpegOk(bytes: Int): Boolean = bytes in MIN_BYTES..MAX_BYTES

    fun scale(width: Int, height: Int, maxSide: Int = MAX_SIDE_PX): Pair<Int, Int> {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val longest = maxOf(w, h)
        if (longest <= maxSide) return w to h
        val scale = maxSide.toDouble() / longest
        return (w * scale).toInt().coerceAtLeast(1) to (h * scale).toInt().coerceAtLeast(1)
    }

    fun noticeText(camera: String): String {
        val which = if (camera == "back") "back" else "front"
        return "The house is taking a picture with the $which camera"
    }

    /**
     * House explorer `features`: keep every other entry, keep `dns`, and list [FEATURE] only when
     * CAMERA is granted. A full list (not arrayUnion) so a lost permission cannot linger.
     */
    fun explorerFeatures(current: Collection<String>?, cameraGranted: Boolean): List<String> {
        val out = LinkedHashSet<String>()
        current?.forEach { if (it.isNotBlank() && it != FEATURE) out += it }
        out += DnsPlan.FEATURE
        if (cameraGranted) out += FEATURE
        return out.toList()
    }

    /** Drop the signed URL before the command is cached or sent to the page. */
    fun stripPut(cmd: JSONObject?): JSONObject? {
        if (cmd == null) return null
        if (!cmd.has("put")) return cmd
        return JSONObject(cmd.toString()).apply { remove("put") }
    }

    fun stripPutFromPolicy(policy: JSONObject): JSONObject {
        val cmd = policy.optJSONObject("command") ?: return policy
        val stripped = stripPut(cmd) ?: return policy
        if (stripped === cmd) return policy
        return JSONObject(policy.toString()).put("command", stripped)
    }

    fun remote(id: String, ok: Boolean, why: String, at: Long, camera: String, phase: String): Map<String, Any> =
        mapOf("id" to id, "ok" to ok, "why" to why, "at" to at, "camera" to camera, "phase" to phase)

    fun progress(id: String, camera: String, phase: String, at: Long): Map<String, Any> =
        remote(id, true, "", at, camera, phase)

    fun done(id: String, camera: String, at: Long): Map<String, Any> =
        remote(id, true, "", at, camera, PHASE_DONE)

    fun fail(id: String, camera: String, why: String, at: Long): Map<String, Any> =
        remote(id, false, why, at, camera, PHASE_DONE)

    /** A later progress write must not replace a final result for the same id. */
    fun keepFinal(finalWritten: Boolean, phase: String): Boolean =
        !finalWritten || phase == PHASE_DONE
}
