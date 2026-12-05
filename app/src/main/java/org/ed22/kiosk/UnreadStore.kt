package org.ed22.kiosk

import android.content.Context

/**
 * Last unread count 22 Text pushed over [AppBridgePlan.M_PUT_UNREAD]. Survives a kiosk process
 * restart until Messages pushes again (it does that on start, on receive, and on mark-read).
 */
object UnreadStore {
    private const val PREFS = "messages_unread"

    @Volatile var state: UnreadBanner.State = UnreadBanner.empty
        private set

    /** Count the child dismissed at (see [UnreadBanner.shown]); 0 = nothing dismissed. */
    @Volatile var dismissedCount: Int = 0
        private set

    fun load(ctx: Context) {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        state = UnreadBanner.parse(p.getInt("count", 0), p.getString("sender", null))
        dismissedCount = UnreadBanner.nextDismissed(state, p.getInt("dismissed", 0))
    }

    fun set(ctx: Context, next: UnreadBanner.State) {
        state = next
        dismissedCount = UnreadBanner.nextDismissed(next, dismissedCount)
        save(ctx)
        MainActivity.current?.refreshUnreadBanner()
    }

    /** The child closed or swiped the banner: hide it until a new message raises the count. */
    fun dismiss(ctx: Context) {
        dismissedCount = state.count
        save(ctx)
        MainActivity.current?.refreshUnreadBanner()
    }

    private fun save(ctx: Context) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("count", state.count)
            .putString("sender", state.sender)
            .putInt("dismissed", dismissedCount)
            .commit()
    }
}
