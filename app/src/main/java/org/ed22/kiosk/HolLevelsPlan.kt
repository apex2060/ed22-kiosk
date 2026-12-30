package org.ed22.kiosk

import org.json.JSONObject

/**
 * House-tablet remembered brightness / volume. The house manager sends only /me-style
 * `setBrightness` / `setVolume` commands; the kiosk stores the last level applied from one of
 * those commands and puts it back on startup and at visit start / end. Device-side changes
 * (the /mobile panel, hardware keys) do not write this cache. Nothing saved = leave the level alone.
 */
object HolLevelsPlan {
    data class Levels(val brightness: Double? = null, val volume: Double? = null) {
        val any: Boolean get() = brightness != null || volume != null

        fun toJson(): JSONObject = JSONObject().also { o ->
            brightness?.let { o.put("brightness", it) }
            volume?.let { o.put("volume", it) }
        }

        fun withBrightness(level: Double) = copy(brightness = QuickSettingsPlan.brightnessLevel(level))
        fun withVolume(level: Double) = copy(volume = level.coerceIn(0.0, 1.0))
    }

    fun load(saved: String?): Levels {
        val raw = saved?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return Levels()
        return Levels(brightness = number(raw, "brightness")?.let(QuickSettingsPlan::brightnessLevel),
            volume = number(raw, "volume")?.coerceIn(0.0, 1.0))
    }

    private fun number(raw: JSONObject, key: String): Double? {
        if (!raw.has(key) || raw.isNull(key)) return null
        val n = raw.opt(key) as? Number ?: return null
        val v = n.toDouble()
        return v.takeIf { it.isFinite() }
    }
}
