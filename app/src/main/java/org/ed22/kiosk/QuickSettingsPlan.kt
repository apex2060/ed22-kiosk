package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import kotlin.math.roundToInt

/**
 * Quick settings for /mobile's panel (BRIDGE-SPEC.md, same contract as the laptop's window.linux): the device doc's
 * top-level `quickSettings`, the page gate for the setters and the reply shapes. Pure, so it runs in JVM tests.
 */
object QuickSettingsPlan {
    const val FEATURE = "quickSettings"

    /** Brightness shape: same min / step as the laptop. */
    const val BRIGHTNESS_MIN = 0.05
    const val BRIGHTNESS_STEP = 0.05

    /** Valid `quickSettings.defaultView` values; anything else keeps [DEFAULT_VIEW]. */
    val DEFAULT_VIEWS = setOf("auto", "little", "big")
    const val DEFAULT_VIEW = "auto"

    /** The parent's setting; Wi-Fi is never allowed on a tablet (the bridge cannot scan or join). Missing keys = defaults. */
    data class Allowed(
        val brightness: Boolean = true,
        val volume: Boolean = true,
        val switchAccounts: Boolean = false,
        val studentIds: List<String> = emptyList(),
        val defaultView: String = DEFAULT_VIEW,
        val rotationLock: Boolean = true,
    ) {
        /** Family tablets keep the original keys. House tablets also carry [defaultView] and [rotationLock] for /mobile. */
        fun toJson(house: Boolean = false): JSONObject = JSONObject()
            .put("brightness", brightness)
            .put("volume", volume)
            .put("wifi", false)
            .put("switchAccounts", switchAccounts)
            .put("studentIds", JSONArray(studentIds))
            .also { o ->
                if (house) o.put("defaultView", defaultView).put("rotationLock", rotationLock)
            }
    }

    /**
     * The doc's `quickSettings` (or the cached copy) as [Allowed]; anything that is not a boolean / string id keeps its default.
     * [house]: also read `defaultView` and `rotationLock` (HOL explorer doc). Family tablets ignore those keys.
     */
    fun allowed(raw: JSONObject?, house: Boolean = false): Allowed {
        val d = Allowed()
        if (raw == null) return d
        fun flag(key: String, default: Boolean) = raw.opt(key) as? Boolean ?: default
        val ids = raw.optJSONArray("studentIds")
        val view = if (!house) d.defaultView
            else (raw.opt("defaultView") as? String)?.takeIf { it in DEFAULT_VIEWS } ?: d.defaultView
        return Allowed(
            brightness = flag("brightness", d.brightness),
            volume = flag("volume", d.volume),
            switchAccounts = flag("switchAccounts", d.switchAccounts),
            studentIds = if (ids == null) d.studentIds else (0 until ids.length()).mapNotNull { (ids.opt(it) as? String)?.takeIf(String::isNotBlank) },
            defaultView = view,
            rotationLock = if (!house) d.rotationLock else flag("rotationLock", d.rotationLock),
        )
    }

    fun load(saved: String?, house: Boolean = false): Allowed =
        allowed(saved?.let { runCatching { JSONObject(it) }.getOrNull() }, house)

    /** Page methods that change something, and the allowed flag each needs (wifi.list / wifi.connect reject in kiosk.js). */
    private val SETTERS: Map<String, (Allowed) -> Boolean> = mapOf(
        "setBrightness" to { a -> a.brightness },
        "setVolume" to { a -> a.volume },
        "setMuted" to { a -> a.volume },
    )

    /** The rejection for a page call, or null when it may run: setters only from the top frame of ed22.org/mobile, then the parent's flag. */
    fun gate(method: String, allowed: Allowed, isMainFrame: Boolean, url: String?): String? {
        val flag = SETTERS[method] ?: return null
        if (!isMainFrame || !isMobile(url)) return "not mobile"
        if (!flag(allowed)) return "not allowed"
        return null
    }

    /** https on ed22.org or a subdomain, path /mobile (query and hash ignored). */
    fun isMobile(url: String?): Boolean {
        val u = url?.let { runCatching { URI(it) }.getOrNull() } ?: return false
        val host = u.host ?: return false
        if (u.scheme != "https" || (host != KioskConfig.TRUSTED_DOMAIN && !host.endsWith(".${KioskConfig.TRUSTED_DOMAIN}"))) return false
        return u.path?.trimEnd('/') == "/mobile"
    }

    /** A requested level clamped to min..1 and rounded to the step. */
    fun brightnessLevel(level: Double): Double =
        ((level.coerceIn(BRIGHTNESS_MIN, 1.0) / BRIGHTNESS_STEP).roundToInt() * BRIGHTNESS_STEP).coerceIn(BRIGHTNESS_MIN, 1.0)

    fun brightness(level: Double): JSONObject = JSONObject()
        .put("supported", true)
        .put("level", level.coerceIn(0.0, 1.0))
        .put("min", BRIGHTNESS_MIN)
        .put("step", BRIGHTNESS_STEP)

    fun volume(level: Int, max: Int, muted: Boolean): JSONObject = JSONObject()
        .put("level", (level.toDouble() / max.coerceAtLeast(1)).coerceIn(0.0, 1.0))
        .put("muted", muted)

    /** Wi-Fi signal 0-100 from RSSI (-100 dBm = 0, -50 dBm or better = 100). */
    fun signal(rssi: Int): Int = ((rssi + 100) * 2).coerceIn(0, 100)
}
