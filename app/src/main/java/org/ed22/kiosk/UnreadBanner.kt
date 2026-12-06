package org.ed22.kiosk

/**
 * The Messages unread banner the kiosk draws itself (status bar stays off).
 * 22 Text pushes the count over the app bridge ([AppBridgePlan.M_PUT_UNREAD]); this object is the
 * pure rules for what is stored and what the banner says. No message body is accepted or shown.
 */
object UnreadBanner {
    const val MAX_COUNT = 9_999
    const val MAX_SENDER_CHARS = 40

    data class State(val count: Int, val sender: String?)

    val empty = State(0, null)

    /** Coerce a pushed count and optional latest-sender label (trimmed, length-capped, no control chars). */
    fun parse(count: Int, sender: String?): State {
        val n = count.coerceIn(0, MAX_COUNT)
        val who = sender?.trim()?.replace(Regex("[\\p{Cntrl}]+"), " ")?.replace(Regex(" +"), " ")?.trim()
            ?.take(MAX_SENDER_CHARS)?.takeIf { it.isNotEmpty() }
        return if (n <= 0) empty else State(n, who)
    }

    fun visible(state: State) = state.count > 0

    /**
     * Dismiss (X or swipe) remembers the count it hid. The banner stays hidden until the count rises above it
     * (a new message). A lower count (mark-read) lowers the mark, so the next arrival shows it again.
     */
    fun shown(state: State, dismissedCount: Int) = visible(state) && state.count > dismissedCount

    /** The dismissed mark after a new push: never above the current count. */
    fun nextDismissed(state: State, dismissedCount: Int) = minOf(dismissedCount, state.count)

    /** Label on the banner. Never includes a message body. */
    fun label(state: State): String {
        if (state.count <= 0) return ""
        val who = state.sender
        return when {
            state.count == 1 && who != null -> "Message from $who"
            state.count == 1 -> "1 new message"
            who != null -> "${state.count} new messages · $who"
            else -> "${state.count} new messages"
        }
    }
}
