package org.ed22.kiosk

import android.os.SystemClock

/** Fires [onTriggered] after the required number of taps land in the bottom-left (or [right]: bottom-right) corner within the time window. */
class CornerTapDetector(
    private val sizePx: Float,
    private val right: Boolean = false,
    private val onTriggered: () -> Unit,
) {
    private val taps = ArrayDeque<Long>()

    fun onDown(x: Float, y: Float, viewWidth: Int, viewHeight: Int) {
        val inX = if (right) x >= viewWidth - sizePx else x <= sizePx
        if (!inX || y < viewHeight - sizePx) {
            taps.clear()
            return
        }
        val now = SystemClock.uptimeMillis()
        taps.addLast(now)
        while (taps.isNotEmpty() && now - taps.first() > KioskConfig.CORNER_TAP_WINDOW_MS) taps.removeFirst()
        if (taps.size >= KioskConfig.CORNER_TAPS) {
            taps.clear()
            onTriggered()
        }
    }
}
