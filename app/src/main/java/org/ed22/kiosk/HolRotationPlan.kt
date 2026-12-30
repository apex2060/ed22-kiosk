package org.ed22.kiosk

import org.json.JSONObject

/**
 * House-tablet rotation. /mobile locks portrait at init and only reads house `rotationLock` while a
 * guest is signed in, so the idle Quick Connect screen stays portrait. When the house doc actually
 * has `rotationLock`, the kiosk applies it natively and, while unlocked, ignores a page portrait lock.
 *
 * Family tablets, and house tablets whose doc has no `rotationLock` key, are left alone.
 * A locked house tablet still honors `setOrientation('auto')` so an add-on with `meta.rotation`
 * can turn the screen while it is showing, matching /mobile.
 */
object HolRotationPlan {
    const val PORTRAIT = "portrait"
    const val AUTO = "auto"

    /** True / false when the house doc set the key; null when absent or not a boolean. */
    fun houseLock(raw: JSONObject?): Boolean? {
        if (raw == null || !raw.has("rotationLock") || raw.isNull("rotationLock")) return null
        return raw.opt("rotationLock") as? Boolean
    }

    /** Native mode to apply, or null to leave orientation to the page. */
    fun nativeMode(house: Boolean, raw: JSONObject?): String? {
        val lock = houseLock(raw) ?: return null
        if (!house) return null
        return if (lock) PORTRAIT else AUTO
    }

    /**
     * Orientation the activity should use for a page `setOrientation` request.
     * Unlocked house tablets stay on auto. Everything else uses [requested].
     */
    fun pageRequest(house: Boolean, raw: JSONObject?, requested: String): String {
        val mode = nativeMode(house, raw) ?: return requested
        return if (mode == AUTO) AUTO else requested
    }
}
