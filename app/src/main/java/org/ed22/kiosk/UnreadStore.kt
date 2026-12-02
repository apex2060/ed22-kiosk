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

    fun load(ctx: Context) {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        state = UnreadBanner.parse(p.getInt("count", 0), p.getString("sender", null))
    }

    fun set(ctx: Context, next: UnreadBanner.State) {
        state = next
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("count", next.count)
            .putString("sender", next.sender)
            .commit()
        MainActivity.current?.refreshUnreadBanner()
    }
}
