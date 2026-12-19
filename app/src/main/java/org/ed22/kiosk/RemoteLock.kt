package org.ed22.kiosk

/**
 * Parent lock (`policy.locked`) UI handoff to /mobile (pure, so JVM tests cover it).
 *
 * Native enforcement stays in [DeviceSync] / [Reclaim] / [RemoteCommands]: allowed apps are taken away,
 * the kiosk is brought back if another app is in front, and timed open commands are dropped.
 * The navy [LockScreen] cover is not drawn; /mobile renders the pure-black Locked parent-PIN screen.
 *
 * Policy reaches /mobile as:
 * - the cached doc policy (`locked` always comes from the doc; [Rules.pickPolicy]),
 * - `kiosk.policy.get()` / `kiosk.getAuth().policy` after the page loads,
 * - `kiosk.on('policy')` from [KioskBridge] when [DeviceSync] applies a new snapshot.
 * Events only reach a loaded trusted top-level page, so a WebView that is not on /mobile is sent there
 * and kept there until unlock.
 */
object RemoteLock {
    /** Native `#1F2A44` cover is not used for remote `policy.locked`. */
    const val SHOW_NATIVE_COVER = false

    fun showNativeCover(locked: Boolean): Boolean = SHOW_NATIVE_COVER && locked

    /** True when [url] is the /mobile start page (https ed22.org `/mobile`, query/hash ignored). */
    fun onMobile(url: String?): Boolean = QuickSettingsPlan.isMobile(url)

    /** Offline fallback while /mobile cannot load; recovery then retries the start page. */
    fun onOffline(url: String?): Boolean = url != null && url.startsWith("file:///android_asset/offline.html")

    /** Pages that may stay in the WebView while remotely locked. */
    fun allowedWhileLocked(url: String?): Boolean = onMobile(url) || onOffline(url)

    /** Lock just applied, or the WebView is elsewhere: load /mobile so the lock screen can show. */
    fun needsMobile(locked: Boolean, url: String?): Boolean = locked && !allowedWhileLocked(url)

    /** A top-level navigation while locked that would leave /mobile. */
    fun blocksNavigation(locked: Boolean, url: String?): Boolean = locked && !allowedWhileLocked(url)
}
