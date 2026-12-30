package org.ed22.kiosk

import org.json.JSONObject

/**
 * House-tablet persistent brightness / volume (`defaults` on the explorer doc). Pure parse / cache /
 * apply decisions so JVM tests can cover them. Mute is ignored: /me already handles mute on the
 * existing `setVolume` command, and this feature does not add a mute default.
 *
 * /me has no persistent defaults, so the house fields stay `defaults.brightness` and `defaults.volume`.
 * Absent or null values mean "leave the tablet as it is today".
 */
object HolDefaultsPlan {
    data class Defaults(val brightness: Double? = null, val volume: Double? = null) {
        val any: Boolean get() = brightness != null || volume != null

        fun toJson(): JSONObject = JSONObject().also { o ->
            brightness?.let { o.put("brightness", it) }
            volume?.let { o.put("volume", it) }
        }
    }

    /** Doc `defaults` (or the cached copy). Unknown / non-finite / muted-only maps yield empty defaults. */
    fun parse(raw: JSONObject?): Defaults {
        if (raw == null) return Defaults()
        return Defaults(brightness = brightnessOf(raw), volume = volumeOf(raw))
    }

    fun load(saved: String?): Defaults = parse(saved?.let { runCatching { JSONObject(it) }.getOrNull() })

    fun brightnessOf(raw: JSONObject): Double? {
        if (!raw.has("brightness") || raw.isNull("brightness")) return null
        val n = raw.opt("brightness") as? Number ?: return null
        val v = n.toDouble()
        if (!v.isFinite()) return null
        return QuickSettingsPlan.brightnessLevel(v)
    }

    /** Same 0..1 clamp as /me `setVolume` `level`. */
    fun volumeOf(raw: JSONObject): Double? {
        if (!raw.has("volume") || raw.isNull("volume")) return null
        val n = raw.opt("volume") as? Number ?: return null
        val v = n.toDouble()
        if (!v.isFinite()) return null
        return v.coerceIn(0.0, 1.0)
    }

    /**
     * A same-snapshot `setBrightness` / `setVolume` that will actually run already sets the live
     * level; skip re-applying defaults so the command wins.
     */
    fun commandOverrides(cmd: JSONObject?, lastId: String?, nowMs: Long, locked: Boolean): Boolean {
        val type = cmd?.optString("type") ?: return false
        if (type != "setBrightness" && type != "setVolume") return false
        return RemoteCommands.decide(cmd, lastId, nowMs, locked) { true }.run
    }
}
