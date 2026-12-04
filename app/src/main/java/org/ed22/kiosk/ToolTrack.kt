package org.ed22.kiosk

import android.content.Context
import com.google.firebase.firestore.FirebaseFirestore
import org.json.JSONObject

/**
 * CA-12 follow-up (Ryan t513u): a tool that is NOT tracked by Little Explorer.
 *
 * The child's tool instance (`students/{sid}/team/portfolio/tools/app:<package>`) may carry `leTrack: false`. It is written by the
 * tool itself through the bridge (`request setToolFlag {name: "leTrack", value: false}`), never by Little Explorer. When it is false,
 * the tablet's own screen time in that app (the sessions [AppUsage] records) does NOT count against the app's limit; Little Explorer
 * still records it. Time other slots add (e.g. a TV, which appTools compiles into `elsewhere`) still counts. Absent or true = tracked,
 * as always. Generic: any App tool can set it (the TV Remote does, because its time is TV time, not the minutes on the tablet).
 *
 * The flag is read from the tool doc (refreshed when the child or policy changes, at most every [REFRESH_MS]) and kept in prefs so the
 * rules, which are synchronous and offline-safe, can use it. Pure parts are JVM-tested.
 */
object ToolTrack {
    const val FLAG = "leTrack"
    const val REFRESH_MS = 5 * 60_000L
    private const val PREFS = "kiosk_tooltrack"
    private const val KEY = "untracked"
    private const val KEY_AT = "refreshedAt"

    /** The doc's flag: false only when `leTrack` is exactly false. */
    fun tracked(doc: Map<*, *>?): Boolean = doc?.get(FLAG) != false

    private fun key(sid: String, pkg: String) = "$sid|$pkg"

    /** [json] = `{"sid|pkg": true, ...}` of the untracked ones. */
    fun untracked(json: String?, sid: String?, pkg: String): Boolean =
        !sid.isNullOrEmpty() && runCatching { JSONObject(json ?: "{}").optBoolean(key(sid, pkg), false) }.getOrDefault(false)

    fun with(json: String?, sid: String, pkg: String, tracked: Boolean): String {
        val o = runCatching { JSONObject(json ?: "{}") }.getOrElse { JSONObject() }
        if (tracked) o.remove(key(sid, pkg)) else o.put(key(sid, pkg), true)
        return o.toString()
    }

    /** Forgets what was stored for [sid]'s [pkgs] before a refresh puts the current answers back. */
    fun without(json: String?, sid: String, pkgs: Collection<String>): String {
        val o = runCatching { JSONObject(json ?: "{}") }.getOrElse { JSONObject() }
        pkgs.forEach { o.remove(key(sid, it)) }
        return o.toString()
    }

    /** The rules' usage source with the untracked tablet time left out (other slots arrive as `elsewhere`, untouched). */
    fun wrap(used: Rules.Used, untracked: (pkg: String, sid: String?) -> Boolean): Rules.Used =
        Rules.Used { pkg, who, from, to -> if (untracked(pkg, who)) 0.0 else used.minutes(pkg, who, from, to) }

    // ---- Android side ----
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isUntracked(ctx: Context, sid: String?, pkg: String) = untracked(prefs(ctx).getString(KEY, null), sid, pkg)

    /** Records the answer now (setToolFlag just wrote it). */
    @Synchronized
    fun set(ctx: Context, sid: String, pkg: String, tracked: Boolean) {
        val p = prefs(ctx)
        p.edit().putString(KEY, with(p.getString(KEY, null), sid, pkg, tracked)).commit()
    }

    /**
     * Reads the tool docs of [sid]'s allowed [pkgs] and stores their flags; [onChange] when any answer changed (the rules re-run).
     * Throttled per child; a read that fails keeps the old answer.
     */
    fun refresh(ctx: Context, sid: String?, pkgs: Collection<String>, force: Boolean = false, onChange: () -> Unit) {
        if (sid.isNullOrEmpty() || pkgs.isEmpty()) return
        val p = prefs(ctx); val now = System.currentTimeMillis()
        if (!force && now - p.getLong("$KEY_AT|$sid", 0L) < REFRESH_MS) return
        p.edit().putLong("$KEY_AT|$sid", now).apply()
        val db = runCatching { FirebaseFirestore.getInstance() }.getOrNull() ?: return
        for (pkg in pkgs) {
            db.document(BridgeRequest.toolPath(sid, "app:$pkg")).get().addOnSuccessListener { snap ->
                if (!snap.exists()) return@addOnSuccessListener
                val want = tracked(snap.data)
                if (isUntracked(ctx, sid, pkg) == !want) return@addOnSuccessListener
                set(ctx, sid, pkg, want); onChange()
            }
        }
    }
}
