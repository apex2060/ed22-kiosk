package org.ed22.kiosk

import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * Pure parsing for remote `setBrightness`, `setVolume` and `openUrl` (the /me device manager and Linux
 * agent contract). Android apply / status live in [DeviceControls] and [DeviceSync].
 */
object RemoteControl {
    const val BRIGHTNESS = "brightness"
    const val VOLUME = "volume"
    const val OPEN_URL = "openUrl"

    const val WHY_LEVEL = "level is required"
    const val WHY_VOLUME = "level or muted is required"
    const val WHY_URL = "url must be http or https"
    const val WHY_NAV = "That page isn't allowed"
    const val WHY_KIOSK = "kiosk is not running"

    data class VolumeChange(val level: Double?, val muted: Boolean?)

    /** Brightness `level` clamped to 0.05..1 (and the kiosk's 0.05 step). Null when missing or not a finite number. */
    fun brightnessLevel(cmd: JSONObject): Double? {
        val n = cmd.opt("level") as? Number ?: return null
        val v = n.toDouble()
        if (!v.isFinite()) return null
        return QuickSettingsPlan.brightnessLevel(v)
    }

    /**
     * `level` (0..1) and/or `muted`. /me sends `{level}` from the slider and `{muted}` from the mute toggle.
     * Null when neither field is usable.
     */
    fun volumeChange(cmd: JSONObject): VolumeChange? {
        val hasLevel = cmd.has("level") && !cmd.isNull("level")
        val hasMuted = cmd.has("muted") && !cmd.isNull("muted")
        if (!hasLevel && !hasMuted) return null
        val level = if (!hasLevel) null else {
            val n = cmd.opt("level") as? Number ?: return null
            val v = n.toDouble()
            if (!v.isFinite()) return null
            v.coerceIn(0.0, 1.0)
        }
        val muted = if (!hasMuted) null else cmd.opt("muted") as? Boolean ?: return null
        return VolumeChange(level, muted)
    }

    /** Trimmed http(s) URL with a host, or null. */
    fun httpUrl(raw: String?): String? {
        val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(s) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return s
    }

    fun openUrl(cmd: JSONObject): String? = httpUrl(cmd.optString("url"))

    /** Status fields /me reads for the brightness slider, volume slider and mute button. */
    fun statusFields(brightness: Double, volume: Double, muted: Boolean): Map<String, Any> = mapOf(
        "brightness" to brightness.coerceIn(0.0, 1.0),
        "volume" to volume.coerceIn(0.0, 1.0),
        "muted" to muted,
    )
}
