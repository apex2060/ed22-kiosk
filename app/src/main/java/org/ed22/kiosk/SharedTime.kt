package org.ed22.kiosk

import android.content.Context
import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * One shared screen-time record per child per local day, for every device (Ryan pt918u). Pure; Windows twin: 22 Web sharedtime.js.
 *
 *   students/{sid}/team/portfolio/screenTime/{yyyy-MM-dd} = {
 *     studentId, date,
 *     devices: {<deviceKey>: {platform, name, tz, at, use: {<tool>: {tHHMM: seconds}}}}
 *   }
 *
 * tool = [ALL] (the device's whole screen time) or an app key (package, dots -> '~', as students.appAccess). tHHMM = seconds used in
 * that local minute. Each device writes only its own devices.<key> leaves (a merge) with the absolute seconds it counted, so a queued
 * or retried write never counts twice and devices never overwrite each other. Every device reads the doc and adds the OTHER
 * devices' minutes when it checks a limit.
 */
object SharedTimePlan {
    const val ALL = "all"
    private val SLOT = Regex("^t([01]\\d|2[0-3])([0-5]\\d)$")

    fun path(sid: String, date: String) = "students/$sid/team/portfolio/screenTime/$date"
    fun toolKey(pkg: String) = pkg.replace('.', '~')
    fun slotKey(minuteOfDay: Int) = String.format(Locale.US, "t%02d%02d", minuteOfDay / 60, minuteOfDay % 60)

    fun slotStart(date: LocalDate, key: String, zone: ZoneId): Long? {
        val m = SLOT.matchEntire(key) ?: return null
        return date.atTime(m.groupValues[1].toInt(), m.groupValues[2].toInt()).atZone(zone).toInstant().toEpochMilli()
    }

    /** Adds [from, to) to [out] as milliseconds per local minute: date -> slot -> ms. */
    fun addSpan(out: MutableMap<String, MutableMap<String, Long>>, from: Long, to: Long, zone: ZoneId) {
        var a = from
        while (a < to) {
            val z = Instant.ofEpochMilli(a).atZone(zone)
            val b = minOf(to, z.truncatedTo(ChronoUnit.MINUTES).plusMinutes(1).toInstant().toEpochMilli())
            val slots = out.getOrPut(z.toLocalDate().toString()) { HashMap() }
            val k = slotKey(z.hour * 60 + z.minute)
            slots[k] = (slots[k] ?: 0L) + (b - a)
            a = b
        }
    }

    /** ms per slot -> whole seconds (1..60). */
    fun seconds(ms: Map<String, Long>): Map<String, Long> =
        ms.mapValues { (_, v) -> minOf(60L, Math.round(v / 1000.0)) }.filterValues { it > 0 }

    /** The leaves of [now] (tool -> slot -> seconds) that differ from [sent] (same shape), empty when nothing changed. */
    fun changed(now: Map<String, Map<String, Long>>, sent: JSONObject?): Map<String, Map<String, Long>> {
        val out = HashMap<String, Map<String, Long>>()
        for ((tool, slots) in now) {
            val was = sent?.optJSONObject(tool)
            val diff = slots.filter { (k, v) -> was == null || !was.has(k) || was.optLong(k) != v }
            if (diff.isNotEmpty()) out[tool] = diff
        }
        return out
    }

    /** Minutes the devices other than [self] used [tool] in [from, to) (a minute counts when it starts in range). [docs] = date -> devices. */
    fun others(docs: JSONObject?, self: String, tool: String, from: Long, to: Long, zone: ZoneId): Double {
        if (docs == null) return 0.0
        var sec = 0L
        for (date in docs.keys()) {
            val day = runCatching { LocalDate.parse(date) }.getOrNull() ?: continue
            val devices = docs.optJSONObject(date) ?: continue
            for (key in devices.keys()) {
                if (key == self) continue
                val slots = devices.optJSONObject(key)?.optJSONObject("use")?.optJSONObject(tool) ?: continue
                for (k in slots.keys()) {
                    val t = slotStart(day, k, zone) ?: continue
                    if (t in from until to) sec += slots.optLong(k).coerceIn(0L, 60L)
                }
            }
        }
        return sec / 60.0
    }
}

/**
 * This tablet's side of the shared record: every 2 minutes ([ScreenTime] beat) it writes the minutes it counted per child (screen time
 * as [SharedTimePlan.ALL], apps from [AppUsage]) that changed since the last acknowledged write, for today and yesterday, and reads the
 * active child's record for both days (overnight rules). Firestore queues writes while offline. Not on a House of Learning tablet.
 */
object SharedTime {
    private const val TAG = "SharedTime"
    private const val PREFS = "kiosk_shared_time"
    private const val KEY_SENT = "sent"   // {date: {sid: {tool: {slot: seconds}}}} acknowledged by the server
    private const val KEY_DOCS = "docs"   // {sid: {date: devices}} last read
    @Volatile private var issued: JSONObject? = null // sent + writes still in flight
    @Volatile private var docs: JSONObject? = null

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun stored(ctx: Context, key: String) = prefs(ctx).getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

    fun deviceKey(ctx: Context) = "le-" + (DeviceSync.deviceDocId(ctx) ?: Prefs.deviceId(ctx))

    /** Minutes [sid]'s OTHER devices used [tool] in [from, to), from the last read (0 when never read). */
    fun othersMinutes(ctx: Context, sid: String?, tool: String, from: Long, to: Long): Double {
        if (sid.isNullOrEmpty()) return 0.0
        val all = docs ?: stored(ctx, KEY_DOCS).also { docs = it }
        return SharedTimePlan.others(all.optJSONObject(sid), deviceKey(ctx), tool, from, to, ZoneId.systemDefault())
    }

    /** What this tablet counted for [dates]: date -> sid -> tool -> slot -> seconds. */
    private fun mine(ctx: Context, dates: List<String>, zone: ZoneId): Map<String, Map<String, Map<String, Map<String, Long>>>> {
        val ms = HashMap<String, HashMap<String, HashMap<String, MutableMap<String, Long>>>>() // date -> sid -> tool -> slot -> ms
        val slots = ScreenTime.slots(ctx)
        for (date in dates) {
            val bySid = slots.optJSONObject(date) ?: continue
            for (sid in bySid.keys()) {
                val s = bySid.optJSONObject(sid) ?: continue
                val m = ms.getOrPut(date) { HashMap() }.getOrPut(sid) { HashMap() }.getOrPut(SharedTimePlan.ALL) { HashMap() }
                for (k in s.keys()) m[k] = (s.optDouble(k, 0.0) * 1000).toLong()
            }
        }
        val from = LocalDate.parse(dates.first()).atStartOfDay(zone).toInstant().toEpochMilli()
        for (p in AppUsage.pieces(ctx)) {
            if (p.isNull("studentId")) continue
            val sid = p.optString("studentId").takeIf { it.isNotEmpty() } ?: continue
            val tool = SharedTimePlan.toolKey(p.optString("pkg").takeIf { it.isNotEmpty() } ?: continue)
            val byDate = HashMap<String, MutableMap<String, Long>>()
            SharedTimePlan.addSpan(byDate, maxOf(from, p.optLong("startMs")), p.optLong("endMs"), zone)
            for ((date, s) in byDate) {
                if (date !in dates) continue
                val m = ms.getOrPut(date) { HashMap() }.getOrPut(sid) { HashMap() }.getOrPut(tool) { HashMap() }
                s.forEach { (k, v) -> m[k] = (m[k] ?: 0L) + v }
            }
        }
        return ms.mapValues { (_, bySid) -> bySid.mapValues { (_, tools) -> tools.mapValues { (_, s) -> SharedTimePlan.seconds(s) }.filterValues { it.isNotEmpty() } } }
    }

    private fun merge(into: JSONObject, date: String, sid: String, diff: Map<String, Map<String, Long>>) {
        val d = into.optJSONObject(date) ?: JSONObject().also { into.put(date, it) }
        val s = d.optJSONObject(sid) ?: JSONObject().also { d.put(sid, it) }
        for ((tool, slots) in diff) {
            val t = s.optJSONObject(tool) ?: JSONObject().also { s.put(tool, it) }
            slots.forEach { (k, v) -> t.put(k, v) }
        }
    }

    private fun keepDates(o: JSONObject, dates: List<String>, nested: Boolean) {
        if (!nested) { o.keys().asSequence().toList().filter { it !in dates }.forEach { o.remove(it) }; return }
        o.keys().asSequence().toList().forEach { sid -> o.optJSONObject(sid)?.let { keepDates(it, dates, false) } }
    }

    /** Writes what changed, then reads the active child's record and re-runs the rules. */
    @Synchronized
    fun sync(ctx: Context) {
        val app = ctx.applicationContext
        if (FirebaseAuth.getInstance().currentUser == null || HolDevice.on(app) || DeviceSync.deviceDocId(app) == null) return
        ScreenTime.tick(app)
        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val dates = listOf(today.minusDays(1).toString(), today.toString())
        val db = FirebaseFirestore.getInstance()
        val key = deviceKey(app)
        val sent = stored(app, KEY_SENT).also { keepDates(it, dates, false) }
        val out = issued?.also { keepDates(it, dates, false) } ?: JSONObject(sent.toString()).also { issued = it }
        for ((date, bySid) in mine(app, dates, zone)) for ((sid, tools) in bySid) {
            val diff = SharedTimePlan.changed(tools, out.optJSONObject(date)?.optJSONObject(sid))
            if (diff.isEmpty()) continue
            merge(out, date, sid, diff)
            val device = mapOf("platform" to "android", "name" to DeviceSync.deviceTitle(app).ifEmpty { android.os.Build.MODEL }.take(60),
                "tz" to zone.id, "at" to now, "use" to diff)
            db.document(SharedTimePlan.path(sid, date))
                .set(mapOf("studentId" to sid, "date" to date, "devices" to mapOf(key to device)), SetOptions.merge())
                .addOnSuccessListener {
                    val s = stored(app, KEY_SENT); merge(s, date, sid, diff); keepDates(s, dates, false)
                    prefs(app).edit().putString(KEY_SENT, s.toString()).apply()
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "shared screen time write failed ($date)", e)
                    issued = null // retry from what the server has acknowledged
                }
        }
        val sid = Prefs.activeStudentId(app) ?: return
        for (date in dates) {
            db.document(SharedTimePlan.path(sid, date)).get().addOnSuccessListener { snap ->
                val all = stored(app, KEY_DOCS)
                val bySid = all.optJSONObject(sid) ?: JSONObject().also { all.put(sid, it) }
                bySid.put(date, JSONObject((snap.get("devices") as? Map<*, *>) ?: emptyMap<String, Any>()))
                keepDates(all, dates, true)
                docs = all
                prefs(app).edit().putString(KEY_DOCS, all.toString()).apply()
                DeviceSync.enforce(app)
            }.addOnFailureListener { e -> Log.w(TAG, "shared screen time read failed ($date)", e) }
        }
    }
}
