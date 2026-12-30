package org.ed22.kiosk

/**
 * Parent-given device name (`title` on the explorerDevices doc). Cached by [DeviceSync], shown on the lock cover.
 * Same clean as explorerDevices.rename: trim, then at most 80 characters. Never invents a fallback name.
 */
object DeviceTitlePlan {
    const val MAX_LEN = 80
    const val TEXT_SP = 22f
    /** Space between the name and the clock so they stay a clear pair. */
    const val CLOCK_TOP_DP = 12

    /** [raw] is `snap.get("title")`. Non-strings, missing, and blank become `""`. */
    fun clean(raw: Any?): String {
        if (raw !is String) return ""
        return raw.trim().take(MAX_LEN)
    }

    /**
     * In-memory stand-in for the prefs cache: a snapshot replaces the title;
     * sign-out and a device-doc id change clear it so a previous name cannot flash.
     */
    class Cache(initial: String = "") {
        var title: String = clean(initial)
            private set

        fun applySnapshot(raw: Any?): String {
            title = clean(raw)
            return title
        }

        fun clear(): String {
            title = ""
            return title
        }

        fun deviceTitle(): String = title
    }

    fun nameVisible(title: String): Boolean = title.isNotEmpty()

    /** `getAuth.deviceTitle`: the cached name when signed in and non-blank, else omitted. */
    fun forAuth(signedIn: Boolean, title: String): String? =
        title.takeIf { signedIn && it.isNotBlank() }

    /** Cover column, top to bottom. The name is first when present; otherwise the clock is first. */
    fun columnOrder(title: String): List<String> = buildList {
        if (nameVisible(title)) add("name")
        add("clock")
        add("date")
        add("battery")
        add("wifi")
        add("message")
        add("sub")
    }
}
