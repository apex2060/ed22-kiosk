package org.ed22.kiosk

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.google.android.gms.tasks.Tasks
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.text.DateFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/**
 * Links the device to its Firestore doc `share/library/myItems/<deviceDocId>` (created by /mobile).
 * Signs in with a custom token from the page, reports `status` (at start, on sign-in, every 3 min while running and every 15 min by WorkManager),
 * and listens to `policy`, which is cached in prefs so it still applies offline and after a reboot.
 * Runs in the Application, so it works while /mobile isn't loaded. All callbacks run on the main thread.
 */
object DeviceSync {
    private const val TAG = "DeviceSync"
    private const val PREFS = "kiosk_account"
    private const val KEY_DOC = "deviceDocId"
    private const val KEY_POLICY = "policy"
    /** Parent-given device name (`title` on the explorerDevices doc). Cleaned, max 80. */
    private const val KEY_TITLE = "title"
    /** The policy pushed by the page with kiosk.policy.set (see [setLocalPolicy]). */
    private const val KEY_LOCAL_POLICY = "localPolicy"
    /** The doc's top-level quickSettings, normalized (QuickSettingsPlan), so /mobile's panel works offline. */
    private const val KEY_QUICK = "quickSettings"
    /** Raw house `quickSettings` so a missing `rotationLock` stays distinct from the default. */
    private const val KEY_QUICK_RAW = "quickSettingsRaw"
    /** Last brightness / volume applied from a house `setBrightness` / `setVolume` command. Kept across visit wipes. */
    private const val KEY_HOL_LEVELS = "holLevels"
    private const val KEY_COMMAND = "lastCommandId"
    /** Hash of the installedApps last written to the device doc (packages + versionCodes + labels). */
    private const val KEY_APPS_HASH = "installedAppsHash"
    /** Hash of the appUsage last written to the device doc. */
    private const val KEY_USAGE_HASH = "appUsageHash"
    private const val KEY_CHILD_USAGE_HASH = "appUsageByChildHash"
    /** Hash of the status.log / status.lastExit last written. */
    private const val KEY_LOG_HASH = "deviceLogHash"
    /** Hash of the status.deviceTime last written; and a parent's PIN grant on this tablet {sid, until}. */
    private const val KEY_TIME_HASH = "deviceTimeHash"
    private const val KEY_LOCAL_EXTRA = "deviceTimeLocalExtra"
    const val ICON_PX_LIST = 96
    private const val STATUS_WORK = "kiosk-status-periodic"
    private const val RETRY_MS = 5 * 60_000L

    private lateinit var app: Context
    private val handler = Handler(Looper.getMainLooper())
    private var registration: ListenerRegistration? = null
    private val listeners = mutableSetOf<(JSONObject) -> Unit>()
    private var lastAllowed: Set<String>? = null
    @Volatile private var lastSessionReserveId: String? = null

    fun sessionReserveId(): String? = lastSessionReserveId

    /** Last house explorer `features` list, so cameraPhoto can be removed when CAMERA is lost. */
    private var lastExplorerFeatures: List<String>? = null
    /** Last house explorer `activeStudentId` (blank = none). */
    private var lastExplorerStudentId: String? = null
    private var cameraRemoteWrite: com.google.android.gms.tasks.Task<Void>? = null
    private var cameraRemoteFinalId: String? = null

    /** Shown in the parent menu. */
    var listenerStatus = "Not signed in"
        private set
    var enforcementNote = ""
        private set

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val auth get() = FirebaseAuth.getInstance()

    fun init(ctx: Context) {
        app = ctx.applicationContext
        // installApp results can arrive after a restart (PackageInstaller broadcast); they still end in status.remote.
        AppInstall.onRemoteDone = { s -> reportRemoteId(s.id, s.ok, s.why) }
        ScreenTime.start(app)
        HolVisit.onStart(app)
        enforce(app)
        val wm = WorkManager.getInstance(app)
        wm.enqueueUniquePeriodicWork(
            STATUS_WORK, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<StatusWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
        )
        if (isSignedIn()) {
            startListener()
            reportStatus(app)
        }
    }

    fun uid(): String? = auth.currentUser?.uid
    fun deviceDocId(ctx: Context = app): String? = prefs(ctx).getString(KEY_DOC, null)
    fun isSignedIn() = auth.currentUser != null && deviceDocId() != null

    /** Cached, cleaned `title` from the device doc, or `""` when unsigned / never received / blank. */
    fun deviceTitle(ctx: Context = app): String = prefs(ctx).getString(KEY_TITLE, "") ?: ""

    private fun stored(ctx: Context, key: String): JSONObject? =
        prefs(ctx).getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun inForce(ctx: Context) = Rules.pickPolicy(stored(ctx, KEY_POLICY), stored(ctx, KEY_LOCAL_POLICY), HolVisit.visiting(ctx))

    /** The policy in force: the doc's, or the page-pushed one when its `rev` is higher (see [Rules.pickPolicy]). */
    fun policy(ctx: Context = app): JSONObject {
        val p = JSONObject(inForce(ctx).first.toString())
        // Local parent-menu toggle is the source of truth for policy.hol, including when signed out.
        return HolDevicePlan.applyLocalHol(p, HolDevice.on(ctx), HolDevice.serviceId(ctx), HolDevice.warnMin(ctx))
    }

    /** 'doc' or 'local'. */
    fun policySource(ctx: Context = app): String = inForce(ctx).second

    /** The applied policy's `rev` (0 = none). */
    fun policyRev(ctx: Context = app): Long = Rules.rev(policy(ctx))

    /** kiosk.policy.set: saves [p] (minus locked / command / hol) as the local policy and applies it if it is newer (or during a HOL visit). */
    fun setLocalPolicy(ctx: Context, p: JSONObject): JSONObject {
        if (!HolDevicePlan.canSetLocalPolicy(isSignedIn(), HolDevice.on(ctx))) {
            throw IllegalStateException("Not signed in")
        }
        val local = HolDevicePlan.localPolicy(p, HolDevice.on(ctx))
        prefs(ctx).edit().putString(KEY_LOCAL_POLICY, local.toString()).commit()
        applyPolicy()
        return JSONObject().put("rev", policyRev(ctx)).put("source", policySource(ctx))
    }

    /** `{policy, rev, source}` for kiosk.policy.get(). */
    fun policyInfo(ctx: Context = app): JSONObject = JSONObject()
        .put("policy", policy(ctx)).put("rev", policyRev(ctx)).put("source", policySource(ctx))

    /** Called with the allowed package list whenever the allowed set changes (kiosk.on('apps')). */
    val appsListeners = mutableSetOf<(Set<String>) -> Unit>()

    fun addListener(fn: (JSONObject) -> Unit) { listeners += fn }
    fun removeListener(fn: (JSONObject) -> Unit) { listeners -= fn }

    fun authInfo(): JSONObject = JSONObject()
        .put("signedIn", auth.currentUser != null)
        .put("uid", uid() ?: JSONObject.NULL)
        .put("deviceDocId", deviceDocId() ?: JSONObject.NULL)

    fun setAuth(token: String, docId: String?, done: (Result<JSONObject>) -> Unit) {
        auth.signInWithCustomToken(token)
            .addOnSuccessListener {
                if (!docId.isNullOrBlank() && docId != deviceDocId()) {
                    prefs(app).edit().putString(KEY_DOC, docId).remove(KEY_TITLE).remove(KEY_APPS_HASH).remove(KEY_USAGE_HASH).remove(KEY_CHILD_USAGE_HASH).remove(KEY_LOG_HASH).remove(KEY_TIME_HASH).apply()
                }
                startListener()
                reportStatus(app)
                done(Result.success(JSONObject().put("uid", uid()).put("deviceDocId", deviceDocId() ?: JSONObject.NULL)))
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "signInWithCustomToken failed", e)
                done(Result.failure(e))
            }
    }

    fun signOut() {
        stopListener()
        auth.signOut()
        // Visit timers are cleared; the parent-menu hol.on flag and group path are in a different file and stay.
        HolVisit.clearLocal(app)
        prefs(app).edit().remove(KEY_DOC).remove(KEY_POLICY).remove(KEY_TITLE).remove(KEY_QUICK).remove(KEY_QUICK_RAW).remove(KEY_HOL_LEVELS).remove(KEY_LOCAL_POLICY).remove(KEY_APPS_HASH).remove(KEY_USAGE_HASH).remove(KEY_CHILD_USAGE_HASH).remove(KEY_LOG_HASH).remove(KEY_TIME_HASH).remove(KEY_LOCAL_EXTRA).apply()
        listenerStatus = "Not signed in"
        applyPolicy()
    }

    /** Re-applies the policy in force (used when a HOL visit starts or ends). */
    fun applyPolicyNow() {
        if (::app.isInitialized) applyPolicy()
    }

    fun clearLocalExtra(ctx: Context) {
        prefs(ctx).edit().remove(KEY_LOCAL_EXTRA).commit()
    }

    /** Drops the page-pushed policy so the house doc is in force again (end of a HOL visit). */
    fun dropLocalPolicy(ctx: Context) {
        prefs(ctx).edit().remove(KEY_LOCAL_POLICY).commit()
        applyPolicy()
    }

    private fun myItems(docId: String): DocumentReference =
        FirebaseFirestore.getInstance().collection("share").document("library").collection("myItems").document(docId)

    /** The house explorer doc when this is a registered HOL tablet, otherwise the personal myItems doc. */
    fun deviceRef(ctx: Context = app): DocumentReference? {
        HolDevice.explorerRef(ctx)?.let { return it }
        val id = deviceDocId(ctx) ?: return null
        if (HolDevicePlan.isExplorerPath(id)) return FirebaseFirestore.getInstance().document(id)
        if (id.contains("/share/admin")) return null
        return myItems(id)
    }

    private fun doc(docId: String): DocumentReference = deviceRef() ?: myItems(docId)

    private fun stopListener() {
        handler.removeCallbacks(retry)
        registration?.remove()
        registration = null
    }

    private val retry = Runnable { if (isSignedIn()) startListener() }

    private fun startListener() {
        stopListener()
        val ref = deviceRef() ?: return
        listenerStatus = "Connecting…"
        registration = ref.addSnapshotListener { snap, error ->
            if (error != null) {
                Log.w(TAG, "Device doc listener failed: ${error.code}", error)
                listenerStatus = "Error: ${error.code} ${error.message ?: ""}".trim()
                registration = null
                handler.postDelayed(retry, RETRY_MS)
                return@addSnapshotListener
            }
            if (snap == null || !snap.exists()) {
                listenerStatus = "Device doc not found"
                return@addSnapshotListener
            }
            listenerStatus = "Listening (updated ${DateFormat.getTimeInstance().format(Date())}" +
                (if (snap.metadata.isFromCache) ", from cache)" else ")")
            val policy = (toJson(snap.get("policy")) as? JSONObject) ?: JSONObject()
            // Group explorer docs write command at the top level; personal docs keep it under policy.command.
            val topCommand = toJson(snap.get("command")) as? JSONObject
            val fromTopLevel = topCommand != null
            topCommand?.let { policy.put("command", it) }
            lastExplorerFeatures = (snap.get("features") as? List<*>)?.mapNotNull { it as? String }
            lastExplorerStudentId = Rules.docActiveStudentId(snap.get("activeStudentId")).ifEmpty { null }
            CameraPhoto.setExplorerStudentId(lastExplorerStudentId)
            val session = toJson(snap.get("session")) as? JSONObject
            lastSessionReserveId = session?.optString("reserveId")?.takeIf { it.isNotBlank() }
            // Title before applyPolicy so a rename while the cover is up refreshes through the policy listener.
            // The signed camera PUT URL is never cached or sent to the page.
            val pagePolicy = if (HolLoginPlan.hideLogoutFromPage(policy.optJSONObject("command"), HolVisit.visiting(app), HolVisit.reserveId(app), HolLogin.inFlightReserveId ?: lastSessionReserveId)) {
                JSONObject(policy.toString()).apply { remove("command") }
            } else policy
            prefs(app).edit()
                .putString(KEY_POLICY, CameraPhotoPlan.stripPutFromPolicy(pagePolicy).toString())
                .putString(KEY_TITLE, DeviceTitlePlan.clean(snap.get("title")))
                .apply()
            // /mobile's quick settings panel: the parent's top-level quickSettings; kiosk.on('quickSettings') when it changes.
            val house = HolDevice.on(app)
            val rawQuick = toJson(snap.get("quickSettings")) as? JSONObject
            prefs(app).edit().putString(KEY_QUICK_RAW, rawQuick?.toString() ?: "").apply()
            val quick = QuickSettingsPlan.allowed(rawQuick, house)
            if (quick != quickSettings(app)) {
                prefs(app).edit().putString(KEY_QUICK, quick.toJson(house).toString()).apply()
                quickSettingsListeners.toList().forEach { runCatching { it(quick) } }
            }
            MainActivity.current?.applyHouseRotation()
            // Web filter: policy.dns always comes from the doc (kiosk.policy.set never carries it) and is kept in its own
            // prefs, which sign-out and the HOL visit wipe leave alone. Before applyPolicy, so the browser limits are current.
            DnsFilter.onDocPolicy(app, policy.optJSONObject("dns"))
            // /mobile's activeStudentId: applied when it changes in the doc; kiosk.setActiveChild overrides it locally.
            val docSid = Rules.docActiveStudentId(snap.get("activeStudentId"))
            if (docSid != Prefs.docStudentId(app)) {
                Prefs.setDocStudentId(app, docSid)
                setActiveChild(app, docSid.ifEmpty { null })
            }
            // Policy first, so an openApp in the same snapshot sees the new allowedApps (the other commands don't read it).
            applyPolicy()
            runCommand(policy.optJSONObject("command"), fromTopLevel)
        }
    }

    private fun holLevels(ctx: Context) = HolLevelsPlan.load(prefs(ctx).getString(KEY_HOL_LEVELS, null))

    private fun saveHolLevels(ctx: Context, levels: HolLevelsPlan.Levels) {
        prefs(ctx).edit().putString(KEY_HOL_LEVELS, levels.toJson().toString()).apply()
    }

    /** Remember a level applied from a house command. /mobile and hardware changes do not call this. */
    private fun rememberHolBrightness(level: Double) {
        if (!HolDevice.on(app)) return
        saveHolLevels(app, holLevels(app).withBrightness(level))
    }

    private fun rememberHolVolume(level: Double) {
        if (!HolDevice.on(app)) return
        saveHolLevels(app, holLevels(app).withVolume(level))
    }

    /**
     * Re-apply remembered house brightness / volume. No-op on family tablets or when nothing is saved.
     * Does not update the remembered values.
     */
    fun applyHolLevels(ctx: Context = app) {
        if (!HolDevice.on(ctx)) return
        val d = holLevels(ctx)
        if (!d.any) return
        d.brightness?.let { DeviceControls.setBrightness(it) }
        d.volume?.let { DeviceControls.setVolume(ctx, RemoteControl.VolumeChange(it, muted = null)) }
        reportSoon()
    }

    private var reportedPolicy: String? = null

    /** Applies the policy in force (rules, lock task, alarm), tells listeners, and reports a new rev / source. */
    private fun applyPolicy() {
        enforce(app)
        refreshToolFlags(app)
        val policy = policy(app)
        listeners.toList().forEach { runCatching { it(policy) }.onFailure { e -> Log.w(TAG, "policy listener", e) } }
        val key = "${policyRev(app)}|${policySource(app)}"
        if (key != reportedPolicy) {
            reportedPolicy = key
            reportStatus(app)
        }
    }

    // --- commands ---

    /** Runs policy.command once per id (see [RemoteCommands.decide]). Call after [applyPolicy]. */
    private fun runCommand(cmd: JSONObject?, fromTopLevel: Boolean = false) {
        val p = prefs(app)
        val d = RemoteCommands.decide(
            cmd, p.getString(KEY_COMMAND, null), System.currentTimeMillis(),
            locked = policy(app).optBoolean("locked", false), isAllowed = { isAllowed(app, it) },
        )
        // Saved synchronously first so a reboot command can never loop.
        if (d.handled) p.edit().putString(KEY_COMMAND, RemoteCommands.id(cmd)).commit()
        if (!d.run) {
            if (d.handled) Log.w(TAG, "Dropped command ${RemoteCommands.id(cmd)} (${cmd?.optString("type")}): ${d.reason}")
            return
        }
        cmd!!
        val activity = MainActivity.current
        Log.i(TAG, "Running command ${RemoteCommands.id(cmd)}: ${cmd.optString("type")}")
        if (RemoteCommands.wakeForPage(cmd.optString("type"), app.getSystemService(PowerManager::class.java).isInteractive)) RingDevice.wakeScreen(app)
        when (cmd.optString("type")) {
            "reload" -> activity?.webView?.reload() ?: openKiosk(app)
            // From another app the child must see it: bring the kiosk forward too.
            "goHome" -> {
                if (!MainActivity.inForeground && !Prefs.isMaintenance(app)) returnToKiosk(app, "parent's go home")
                activity?.goHome()
            }
            "reboot" -> if (!KioskPolicy.reboot(app)) Log.w(TAG, "reboot needs device owner")
            "openApp" -> runCatching { launch(app, cmd.optString("package")) }
                .onFailure { e -> Log.w(TAG, "openApp ${cmd.optString("package")} failed: ${e.message}") }
            "playWindow", "playWindowClose" -> onMain {
                val minutes = (cmd.opt("minutes") as? Number)?.toInt()
                val r = PlaySetup.onCommand(app, cmd.optString("type"), minutes)
                reportRemote(cmd, r.ok, r.why)
            }
            // The page already got this policy (applyPolicy ran first) and opens the tool itself, once per id.
            // Natively we only make sure Little Explorer is in front of any Android app the child has open.
            "openTool" -> if (RemoteCommands.bringToFront("openTool", MainActivity.inForeground) && !Prefs.isMaintenance(app)) {
                KioskLog.add(app, "openTool", "Brought Little Explorer to the front for ${cmd.optString("title").ifBlank { cmd.optString("toolId") }}" +
                    (AppUsage.openPkg(app)?.let { " (was in $it)" } ?: ""))
                returnToKiosk(app, "open tool")
            }
            "ring" -> onMain { ring(RingDevice.start(app), cmd) }
            "ringStop" -> onMain { RingDevice.stop("ringStop"); ring(null, cmd) }
            // Parent's "remove phone screen lock": clears a PIN/pattern set behind the kiosk, if the reset token is active.
            "clearScreenLock" -> {
                val r = ScreenLock.clear(app, "remote command")
                reportRemote(cmd, r.ok, r.why)
                reportStatus(app)
            }
            // Install another app from an https APK (checks, progress and the result: AppInstall / AppInstallPlan).
            AppInstallPlan.TYPE -> AppInstall.onCommand(app, cmd, RemoteCommands.id(cmd)!!)
            // End the visiting family's session; keep the hol-device identity and hol.on.
            "holLogout" -> onMain { onHolLogout(cmd, fromTopLevel) }
            "holLogin" -> if (HolLoginPlan.accepts(HolDevice.on(app), fromTopLevel, HolLoginPlan.TYPE)) {
                onMain { HolLogin.onCommand(app, cmd) }
            } else Log.i(TAG, "Ignored holLogin (house top-level command only)")
            // The page switches the child (js.remote); woken above if the screen sleeps. The new child's screen time then applies.
            "switchChild" -> Unit
            "setBrightness" -> onMain { applyBrightness(cmd) }
            "setVolume" -> onMain { applyVolume(cmd) }
            "openUrl" -> onMain { openRemoteUrl(cmd) }
            // Like goHome (run once per id, also while locked), but gets the current location and saves it as status.location.
            "getLocation" -> onMain { saveLocation() }
            // /me "Check for update": the self-updater's own check (as at app start), answered in status.remote with its status.
            "update" -> Thread {
                val r = runCatching { Updater.check(app) }
                val why = r.exceptionOrNull()?.let { "Check failed: ${it.message ?: it.javaClass.simpleName}" }
                    ?: app.getSharedPreferences("kiosk_update", Context.MODE_PRIVATE).getString("status", "") ?: ""
                reportRemote(cmd, r.isSuccess, why)
            }.start()
            // On-demand 22 Web local snapshot fetch: background-only, writes single slot items/web22Snap.
            Web22Plan.SNAP_CMD -> Thread { fetchWeb22Snap(cmd) }.start()
            // On-demand 22 Web viewport live stream over atfiliate-realtime (fetches device ticket, forwards to 22 Web).
            Web22Plan.STREAM_CMD -> Thread { handleWeb22Stream(cmd) }.start()
            // On-demand 22 Web flagged audit image stream over atfiliate-realtime (zero Firestore image writes).
            Web22Plan.AUDIT_CMD -> Thread { handleWeb22Audit(cmd) }.start()
            // House explorer top-level cameraPhoto only. Family devices and policy.command ignore it.
            CameraPhotoPlan.TYPE -> if (CameraPhotoPlan.accepts(HolDevice.on(app), fromTopLevel, CameraPhotoPlan.TYPE)) {
                onMain { CameraPhoto.onCommand(app, cmd) }
            } else Log.i(TAG, "Ignored cameraPhoto (house top-level command only)")
            else -> Log.w(TAG, "Unknown command type: ${cmd.optString("type")}")
        }
    }

    /** Pulls one local 3-day WebP snapshot from 22 Web and writes it to items/web22Snap on this device doc. */
    private fun fetchWeb22Snap(cmd: JSONObject) {
        val id = RemoteCommands.id(cmd) ?: return
        val snapId = cmd.optString("snapId")
        val ref = deviceRef(app) ?: return
        if (auth.currentUser == null) return
        val snapRef = ref.collection("items").document(Web22Plan.SNAP_DOC)
        fun write(payload: Map<String, Any?>) {
            snapRef.set(payload).addOnFailureListener { e -> Log.w(TAG, "items/web22Snap write failed", e) }
        }
        val now = System.currentTimeMillis()
        if (!Web22Plan.validSnapId(snapId)) {
            write(Web22Plan.snapResponse(id, snapId, false, error = "bad_id", atMs = now))
            return
        }
        if (!Web22Provider.snapProviderVerified(app)) {
            write(Web22Plan.snapResponse(id, snapId, false, error = "not_installed", atMs = now))
            return
        }
        val b = runCatching {
            app.contentResolver.call(
                Uri.parse("content://${Web22Plan.SNAP_AUTHORITY}"),
                Web22Plan.M_GET_SNAP,
                null,
                Bundle().apply { putString("snapId", snapId) },
            )
        }.getOrNull()
        val ok = b?.getBoolean("ok") == true
        val data = b?.getString("data").orEmpty()
        if (ok && data.isNotEmpty()) {
            write(Web22Plan.snapResponse(id, snapId, true, b?.getString("mime").orEmpty().ifEmpty { "image/webp" }, data, "", System.currentTimeMillis()))
        } else {
            write(Web22Plan.snapResponse(id, snapId, false, error = b?.getString("reason").orEmpty().ifEmpty { "not_found" }, atMs = System.currentTimeMillis()))
        }
    }

    /** Starts or stops 22 Web's viewport live stream over atfiliate-realtime. Fetches a short-lived device ticket with the kiosk JWT so no ticket ever touches Firestore. */
    private fun handleWeb22Stream(cmd: JSONObject) {
        val action = Web22Plan.streamAction(cmd)
        if (action == null) {
            reportRemote(cmd, false, "bad_action")
            return
        }
        if (!Web22Provider.snapProviderVerified(app)) {
            reportRemote(cmd, false, "not_installed")
            return
        }
        val uri = Uri.parse("content://${Web22Plan.SNAP_AUTHORITY}")
        if (action == "stop") {
            val b = runCatching { app.contentResolver.call(uri, Web22Plan.M_STOP_STREAM, null, null) }.getOrNull()
            reportRemote(cmd, b?.getBoolean("ok") == true, b?.getString("reason").orEmpty())
            return
        }
        val user = auth.currentUser
        val deviceId = deviceDocId(app)
        if (user == null || deviceId.isNullOrBlank() || deviceId.contains('/')) {
            reportRemote(cmd, false, "not_linked")
            return
        }
        val jwt = runCatching { Tasks.await(user.getIdToken(false), 10, TimeUnit.SECONDS).token }.getOrNull()
        if (jwt.isNullOrBlank()) {
            reportRemote(cmd, false, "no_token")
            return
        }
        val ticketJson = fetchWeb22StreamTicket(jwt, deviceId)
        if (ticketJson == null) {
            reportRemote(cmd, false, "ticket_failed")
            return
        }
        val extras = Bundle().apply {
            putString("wsUrl", ticketJson.optString("wsUrl"))
            putString("ticket", ticketJson.optString("ticket"))
            putString("channel", ticketJson.optString("channel"))
            putString("origin", ticketJson.optString("origin"))
        }
        val b = runCatching { app.contentResolver.call(uri, Web22Plan.M_START_STREAM, null, extras) }.getOrNull()
        val ok = b?.getBoolean("ok") == true
        reportRemote(cmd, ok, if (ok) "" else b?.getString("reason").orEmpty().ifEmpty { "start_failed" })
    }

    /** Streams one locally saved flagged audit image from 22 Web over atfiliate-realtime. */
    private fun handleWeb22Audit(cmd: JSONObject) {
        val auditId = cmd.optString("auditId")
        if (!Web22Plan.validAuditId(auditId)) {
            reportRemote(cmd, false, "bad_id")
            return
        }
        if (!Web22Provider.snapProviderVerified(app)) {
            reportRemote(cmd, false, "not_installed")
            return
        }
        val user = auth.currentUser
        val deviceId = deviceDocId(app)
        if (user == null || deviceId.isNullOrBlank() || deviceId.contains('/')) {
            reportRemote(cmd, false, "not_linked")
            return
        }
        val jwt = runCatching { Tasks.await(user.getIdToken(false), 10, TimeUnit.SECONDS).token }.getOrNull()
        if (jwt.isNullOrBlank()) {
            reportRemote(cmd, false, "no_token")
            return
        }
        val ticketJson = fetchWeb22StreamTicket(jwt, deviceId)
        if (ticketJson == null) {
            reportRemote(cmd, false, "ticket_failed")
            return
        }
        val uri = Uri.parse("content://${Web22Plan.SNAP_AUTHORITY}")
        val extras = Bundle().apply {
            putString("auditId", auditId)
            putString("wsUrl", ticketJson.optString("wsUrl"))
            putString("ticket", ticketJson.optString("ticket"))
            putString("channel", ticketJson.optString("channel"))
            putString("origin", ticketJson.optString("origin"))
        }
        val b = runCatching { app.contentResolver.call(uri, Web22Plan.M_STREAM_AUDIT, null, extras) }.getOrNull()
        val ok = b?.getBoolean("ok") == true
        reportRemote(cmd, ok, if (ok) "" else b?.getString("reason").orEmpty().ifEmpty { "start_failed" })
    }

    private fun fetchWeb22StreamTicket(jwt: String, deviceId: String): JSONObject? = try {
        val c = (URL(Web22Plan.REALTIME_TICKET_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 10_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            val body = JSONObject()
                .put("jwt", jwt)
                .put("type", "web22")
                .put("deviceId", deviceId)
                .put("role", "device")
                .toString()
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (c.responseCode !in 200..299) null
            else JSONObject(c.inputStream.use { String(it.readBytes(), Charsets.UTF_8) })
        } finally {
            c.disconnect()
        }
    } catch (_: Exception) {
        null
    }

    /** Remote getLocation (/me): kiosk.getLocation's lookup (KioskBridge.lookupLocation), saved as status.location. */
    private fun saveLocation() {
        MainActivity.LOCATION_PERMISSIONS.forEach { KioskPolicy.grantPermission(app, it) }
        KioskBridge.lookupLocation(app, false) { loc, _ ->
            val docId = deviceDocId(app) ?: return@lookupLocation
            if (loc != null && auth.currentUser != null) {
                doc(docId).update("status.location", loc.keys().asSequence().filterNot { loc.isNull(it) }.associateWith { loc.get(it) })
                    .addOnFailureListener { e -> Log.w(TAG, "status.location update failed", e) }
            }
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post(block)
    }

    /** Remote brightness: clamp, apply the kiosk window level, ack, and report status.brightness. Runs while locked. */
    private fun applyBrightness(cmd: JSONObject) {
        val level = RemoteControl.brightnessLevel(cmd)
        if (level == null) {
            reportRemote(cmd, false, RemoteControl.WHY_LEVEL)
            return
        }
        val applied = DeviceControls.setBrightness(level)
        if (applied == null) {
            reportRemote(cmd, false, RemoteControl.WHY_KIOSK)
            return
        }
        rememberHolBrightness(applied)
        reportRemote(cmd, true, "")
        reportStatus(app)
    }

    /** Remote media volume / mute. Either or both of level and muted. Runs while locked. */
    private fun applyVolume(cmd: JSONObject) {
        val change = RemoteControl.volumeChange(cmd)
        if (change == null) {
            reportRemote(cmd, false, RemoteControl.WHY_VOLUME)
            return
        }
        val applied = DeviceControls.setVolume(app, change)
        change.level?.let { rememberHolVolume(applied.first) }
        reportRemote(cmd, true, "")
        reportStatus(app)
    }

    /** Remote openUrl: http(s) only, same freshness / locked rules as openApp, then the kiosk WebView. */
    private fun openRemoteUrl(cmd: JSONObject) {
        val raw = RemoteControl.openUrl(cmd)
        if (raw == null) {
            reportRemote(cmd, false, RemoteControl.WHY_URL)
            return
        }
        if (!AllowedNav.allowsTopLevel(raw)) {
            reportRemote(cmd, false, RemoteControl.WHY_NAV)
            return
        }
        val url = HeadlessUrl.withHeadless(raw)
        if (!MainActivity.inForeground && !Prefs.isMaintenance(app)) returnToKiosk(app, "parent's open URL")
        val activity = MainActivity.current
        if (activity == null) {
            openKiosk(app)
            reportRemote(cmd, false, RemoteControl.WHY_KIOSK)
            return
        }
        activity.openRemoteUrl(url)
        reportRemote(cmd, true, "")
    }

    /** Ring my device: reports status.remote {id, ok, why, at} (the shape /mobile's js.remote.report writes) and logs it. */
    private fun ring(why: String?, cmd: JSONObject) {
        val id = RemoteCommands.id(cmd) ?: return
        if (cmd.optString("type") == "ring") KioskLog.add(app, "ring", if (why == null) "Ringing (parent's Ring my device)" else "Ring failed: $why")
        writeRemote(RingPlan.remote(id, why == null, why ?: "", System.currentTimeMillis()))
    }

    /** The default network has internet (not necessarily validated: Firestore may still reach the server). */
    private fun hasNetwork(): Boolean = runCatching {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    /** status.remote {id, ok, why, at} for a command other than ring. */
    private fun reportRemote(cmd: JSONObject, ok: Boolean, why: String) {
        reportRemoteId(RemoteCommands.id(cmd) ?: return, ok, why)
    }

    private fun reportRemoteId(id: String, ok: Boolean, why: String) {
        writeRemote(RingPlan.remote(id, ok, why, System.currentTimeMillis()))
    }

    /**
     * Family: `status.remote`. House: the same map at top-level `remote` (hol3) and still `status.remote`
     * (existing house builds already write that path on the explorer doc).
     */
    private fun writeRemote(remote: Map<String, Any>) {
        if (!::app.isInitialized) return
        val docId = deviceDocId(app) ?: return
        if (auth.currentUser == null) return
        val fields = HashMap<String, Any>()
        fields["status.remote"] = remote
        if (HolDevice.on(app) && HolDevice.explorerRef(app) != null) fields["remote"] = remote
        doc(docId).update(fields)
            .addOnFailureListener { e -> Log.w(TAG, "status.remote update failed", e) }
    }

    /**
     * House cameraPhoto result: `{id, ok, why, at, camera, phase}` on top-level `remote` and `status.remote`.
     * Writes are chained so a later progress update cannot overwrite the final one. Other commands keep
     * [writeRemote] and the `{id, ok, why, at}` shape.
     */
    /** House holLogin progress and result, including `phase`. Same paths as [writeRemote]. */
    fun reportHolLoginRemote(remote: Map<String, Any>) {
        if (!::app.isInitialized) return
        writeRemote(remote)
    }

    /**
     * Scoped house logout. A reserve id that does not match the active visit is ignored.
     * A reserve id while the active visit has no stored reservation is refused.
     */
    private fun onHolLogout(cmd: JSONObject, fromTopLevel: Boolean) {
        val reserve = cmd.optString("reserveId").takeIf { it.isNotBlank() && !cmd.isNull("reserveId") }
        val inFlight = HolLogin.inFlightReserveId ?: lastSessionReserveId
        when (HolLoginPlan.logout(reserve, HolVisit.visiting(app), HolVisit.reserveId(app), if (HolLogin.inFlight) inFlight else null)) {
            HolLoginPlan.Logout.END -> {
                if (HolLogin.inFlight) HolLogin.cancelInFlight()
                HolVisit.end(app, "house")
                reportRemote(cmd, true, "")
            }
            HolLoginPlan.Logout.CANCEL_LOGIN -> {
                HolLogin.cancelInFlight()
                if (HolVisit.visiting(app) && (HolVisit.reserveId(app) == null || HolVisit.reserveId(app) == reserve)) {
                    HolVisit.end(app, "house")
                }
                reportRemote(cmd, true, "")
            }
            HolLoginPlan.Logout.IGNORE -> {
                Log.i(TAG, "Ignored holLogout for another reservation")
                reportRemote(cmd, true, HolLoginPlan.WHY_IGNORED)
            }
        }
    }

    fun reportCameraRemote(remote: Map<String, Any>) {
        if (!::app.isInitialized) return
        val id = remote["id"] as? String ?: return
        val phase = remote["phase"] as? String ?: ""
        if (phase != CameraPhotoPlan.PHASE_DONE && cameraRemoteFinalId == id) return
        if (phase == CameraPhotoPlan.PHASE_DONE) cameraRemoteFinalId = id
        val docId = deviceDocId(app) ?: return
        if (auth.currentUser == null) return
        val fields = HashMap<String, Any>()
        fields["status.remote"] = remote
        if (HolDevice.on(app) && HolDevice.explorerRef(app) != null) fields["remote"] = remote
        val run = {
            doc(docId).update(fields)
                .addOnFailureListener { e -> Log.w(TAG, "camera remote update failed", e) }
        }
        val prev = cameraRemoteWrite
        cameraRemoteWrite = if (prev == null) run()
        else prev.continueWithTask { run() }
    }

    fun openKiosk(ctx: Context) = openKiosk(ctx, Reclaim.Method.REORDER)

    /** One try at bringing the kiosk activity to the front (see [Reclaim.method]); never throws. */
    fun openKiosk(ctx: Context, method: Reclaim.Method) {
        try {
            when (method) {
                Reclaim.Method.REORDER -> ctx.startActivity(
                    Intent(ctx, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                )
                Reclaim.Method.MOVE_TASK -> {
                    val task = ctx.getSystemService(android.app.ActivityManager::class.java).appTasks
                        .firstOrNull { t -> runCatching { t.taskInfo.baseActivity?.className }.getOrNull() == MainActivity::class.java.name }
                    if (task != null) task.moveToFront() else openKiosk(ctx, Reclaim.Method.CLEAR_TOP)
                }
                Reclaim.Method.CLEAR_TOP -> {
                    val intent = Intent(ctx, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    val pi = PendingIntent.getActivity(ctx, 7302, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    if (Build.VERSION.SDK_INT >= 34) {
                        val opts = android.app.ActivityOptions.makeBasic()
                            .setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                        pi.send(ctx, 0, null, null, null, null, opts.toBundle())
                    } else {
                        pi.send()
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not open the kiosk ($method)", e)
            KioskLog.add(ctx, "returnKiosk", "Opening Little Explorer failed ($method): ${e.javaClass.simpleName}")
        }
    }

    // --- allowed apps ---

    /** policy.allowedApps entries by package (the last one wins). */
    private fun allowedEntries(policy: JSONObject): Map<String, JSONObject> {
        val list = policy.optJSONArray("allowedApps") ?: return emptyMap()
        val out = LinkedHashMap<String, JSONObject>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val pkg = o.optString("package").takeIf { it.isNotBlank() } ?: continue
            out[pkg] = o
        }
        return out
    }

    /**
     * [Rules] state of every allowedApps entry for the active child, in the tablet's time zone. While the child's device-wide
     * screen time is up ([timeState]), no app is allowed (why 'deviceTime'); while policy.locked, none either (why 'locked').
     */
    fun appStates(ctx: Context, now: Long = System.currentTimeMillis()): Map<String, Rules.State> {
        val sid = Prefs.activeStudentId(ctx)
        val zone = ZoneId.systemDefault()
        // CA-12 follow-up (Ryan t513u): a tool flagged leTrack:false is not timed by the tablet's own screen time (ToolTrack).
        // This tablet's minutes in the rule's window + the child's other devices' minutes in it (the shared record, SharedTime).
        val used = ToolTrack.wrap(Rules.Used { pkg, who, from, to ->
            AppUsage.usedMinutes(ctx, pkg, who, from, to) + SharedTime.othersMinutes(ctx, who, SharedTimePlan.toolKey(pkg), from, to)
        }) { pkg, who -> ToolTrack.isUntracked(ctx, who, pkg) }
        val policy = policy(ctx)
        val strict = policy.optBoolean("strict", false)
        val need = Prefs.need(ctx)
        val states = Reclaim.lockedStates(policy.optBoolean("locked", false),
            allowedEntries(policy).mapValues { (pkg, e) ->
                // Browsers with their own DNS-over-HTTPS: never for a child while the web filter is on (not even extra time).
                if (DnsFilter.blocksApp(ctx, sid, pkg)) Rules.State(false, DnsPlan.WHY_BLOCKED)
                else RequiresPlan.state(e, need, now, zone, sid, used, strict)
            })
        if (!sid.isNullOrEmpty() && !timeState(ctx, now).allowed) return states.mapValues { Rules.State(false, "deviceTime") }
        return states
    }

    /** The parent's quick settings for /mobile's panel (defaults until the doc has been seen). */
    fun quickSettings(ctx: Context): QuickSettingsPlan.Allowed =
        QuickSettingsPlan.load(prefs(ctx).getString(KEY_QUICK, null), HolDevice.on(ctx))

    /** Last house/family `quickSettings` object as received, or null. */
    fun rawQuickSettings(ctx: Context): JSONObject? =
        prefs(ctx).getString(KEY_QUICK_RAW, null)?.takeIf { it.isNotEmpty() }?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** Called with the new [quickSettings] when the parent changes them (kiosk.on('quickSettings')). */
    val quickSettingsListeners = mutableSetOf<(QuickSettingsPlan.Allowed) -> Unit>()

    // --- device-wide screen time (policy.deviceTime, DeviceTime + ScreenTime) ---

    /** Called with the active child's screen-time state whenever it changes (the rest cover, kiosk.on('deviceTime')). */
    val timeListeners = mutableSetOf<(DeviceTime.State) -> Unit>()
    /** Called once per run-out with the minutes left (the 5-minute warning). */
    val timeWarnListeners = mutableSetOf<(Int) -> Unit>()
    private var lastTimeKey: String? = null
    private var warnedFor: Long? = null

    /** A parent's PIN grant on this tablet: until (ms) for [sid] when it is in the future, else null. */
    fun localExtra(ctx: Context, sid: String?, now: Long = System.currentTimeMillis()): Long? {
        if (sid.isNullOrEmpty()) return null
        val o = stored(ctx, KEY_LOCAL_EXTRA) ?: return null
        val perChild = o.optLong(sid, 0L)
        if (perChild > now) return perChild
        val until = o.optLong("until", 0L)
        return if (o.optString("sid") == sid && until > now) until else null
    }

    /**
     * Any child's screen time now (null/empty = parent mode, never limited), with this tablet's own clock and zone. Used = this tablet +
     * the child's other devices today: the shared record (SharedTime), or /me's older `elsewhere` total when that is more.
     */
    fun timeState(ctx: Context, sid: String?, now: Long = System.currentTimeMillis()): DeviceTime.State {
        val dt = policy(ctx).optJSONObject("deviceTime")
        val zone = ZoneId.systemDefault()
        val dayStart = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        val others = SharedTime.othersMinutes(ctx, sid, SharedTimePlan.ALL, dayStart, now)
        val more = maxOf(0.0, others - DeviceTime.away(dt, now, zone, sid))
        return DeviceTime.forStudent(dt, now, zone, sid, ScreenTime.minutesToday(ctx, sid, now) + more, localExtra(ctx, sid, now))
    }

    /** The active child's screen time now (parent mode: never limited), with this tablet's own clock and zone. */
    fun timeState(ctx: Context, now: Long = System.currentTimeMillis()): DeviceTime.State =
        timeState(ctx, Prefs.activeStudentId(ctx), now)

    /** Screen time JSON for the page bridge (same shape as the Linux laptop agent, including studentId). */
    fun timeStateJson(ctx: Context, sid: String? = Prefs.activeStudentId(ctx), now: Long = System.currentTimeMillis()): JSONObject =
        timeState(ctx, sid, now).toJson().put("studentId", sid ?: "")

    /** Parent lock (policy.locked): /mobile shows the lock screen. Native enforcement (apps, reclaim, timed commands) stays. */
    fun locked(ctx: Context): Boolean = policy(ctx).optBoolean("locked", false)

    /** Locked or the active child's screen time is up: Reclaim pulls out of external apps and ScreenTime stops counting. */
    fun coverUp(ctx: Context): Boolean = locked(ctx) || !timeState(ctx).allowed

    /** Parent PIN: 30 more minutes for [studentId] (default active child) on this tablet, from the end of any extra time running. */
    fun grantLocalExtra(ctx: Context, forMs: Long = DeviceTime.EXTRA_MS, studentId: String? = Prefs.activeStudentId(ctx)): Long? {
        val sid = studentId?.takeIf { it.isNotEmpty() } ?: return null
        val now = System.currentTimeMillis()
        val s = timeState(ctx, sid, now)
        val from = if (s.why == "extra") maxOf(now, s.until ?: now) else now
        val until = from + forMs
        val map = JSONObject()
        stored(ctx, KEY_LOCAL_EXTRA)?.let { prev ->
            prev.keys().forEach { k -> if (k != "sid" && k != "until" && prev.optLong(k, 0L) > now) map.put(k, prev.optLong(k)) }
        }
        map.put(sid, until)
        prefs(ctx).edit().putString(KEY_LOCAL_EXTRA, map.toString()).commit()
        KioskLog.add(ctx, "deviceTime", "Parent PIN: 30 more minutes for $sid until ${Date(until)}")
        enforce(ctx)
        reportSoon()
        return until
    }

    private fun timeChanged(ctx: Context, s: DeviceTime.State) {
        val key = "${Prefs.activeStudentId(ctx)}|${s.allowed}|${s.why}|${s.next}|${s.warn}|${s.until}"
        if (key != lastTimeKey) {
            val wasBlocked = lastTimeKey?.split("|")?.getOrNull(1) == "false"
            lastTimeKey = key
            handler.post { timeListeners.toList().forEach { runCatching { it(s) } } }
            if (wasBlocked == s.allowed) {
                KioskLog.add(ctx, "deviceTime", if (s.allowed) "Screen time open (${s.why})" else "Screen time up (${s.why}), next ${s.next?.let { Date(it) } ?: "—"}")
                reportSoon()
            }
        }
        if (s.allowed && s.warn && s.until != null && warnedFor != s.until) {
            warnedFor = s.until
            val left = maxOf(1, ceil((s.until - System.currentTimeMillis()) / 60_000.0).toInt())
            val app = ctx.applicationContext
            handler.post {
                timeWarnListeners.toList().forEach { runCatching { it(left) } }
                // In an Android app the kiosk banner is not visible: a toast instead.
                if (!MainActivity.inForeground) android.widget.Toast.makeText(app, LockScreen.warningText(left), android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    fun allowedPackages(ctx: Context, now: Long = System.currentTimeMillis()): Set<String> =
        appStates(ctx, now).filterValues { it.allowed }.keys

    fun isAllowed(ctx: Context, pkg: String) = appStates(ctx)[pkg]?.allowed == true

    /** CA-12 follow-up: re-read the active child's tools' `leTrack` flags (throttled); the rules re-run when one changed. */
    fun refreshToolFlags(ctx: Context, force: Boolean = false) {
        val sid = Prefs.activeStudentId(ctx)
        val pkgs = allowedEntries(policy(ctx)).keys
        ToolTrack.refresh(ctx, sid, pkgs, force) { handler.post { enforce(ctx) } }
    }

    /** The child using the tablet (null = parent mode). Splits an open app session and re-checks the rules. */
    fun setActiveChild(ctx: Context, studentId: String?) {
        val sid = studentId?.takeIf { it.isNotBlank() }
        if (sid == Prefs.activeStudentId(ctx)) return
        Log.i(TAG, "Active child: ${sid ?: "parent"}")
        AppUsage.switchChild(ctx) { Prefs.setActiveStudentId(ctx, sid) }
        enforce(ctx)
        runCatching { SharedTime.sync(ctx) } // the new child's other devices
        refreshToolFlags(ctx, force = true)
        DnsFilter.refresh("active child")
        CameraPhoto.onVisitOrChildChanged()
    }

    /**
     * Recomputes lock task packages and the next check alarm, and sends the child back to the kiosk
     * when an app it opened (or any app that was allowed) is no longer allowed. Safe to call any time.
     */
    fun enforce(ctx: Context) {
        ScreenTime.tick(ctx)		// count up to now (and stop counting while a cover is up)
        val now = System.currentTimeMillis()
        val time = timeState(ctx, now)
        val states = appStates(ctx, now)
        val allowed = states.filterValues { it.allowed }.keys
        scheduleCheck(ctx, now, states, time)
        timeChanged(ctx, time)
        if (allowed != lastAllowed) appsListeners.toList().forEach { runCatching { it(allowed) } }
        if (!KioskPolicy.isDeviceOwner(ctx)) {
            enforcementNote = if (states.isEmpty()) "" else "Allowed apps not enforced: app is not device owner"
            lastAllowed = allowed
            return
        }
        enforcementNote = ""
        KioskPolicy.setLockTaskPackages(ctx, allowed)
        runCatching { AppHide.apply(ctx) }
        val gone = RemoteCommands.noLongerAllowed(lastAllowed, allowed, AppUsage.openPkg(ctx))
        lastAllowed = allowed
        if (gone.isNotEmpty() && !MainActivity.inForeground && !Prefs.isMaintenance(ctx)) {
            Log.i(TAG, "No longer allowed: $gone; returning to the kiosk")
            returnToKiosk(ctx, "${gone.joinToString()} no longer allowed")
        } else {
            backstop(ctx)
        }
    }

    // --- getting the child back to the kiosk ---

    private var returnWhy: String? = null
    private var returnAttempt = 0
    private var returnSince = 0L
    private val returnCheck = Runnable { checkReturned() }

    /**
     * Brings Little Explorer to the front and makes sure it got there: checks after each [Reclaim.retryDelay] and
     * tries again a stronger way ([Reclaim.method]). Logged (status.log 'returnKiosk') when it took more than one try
     * or failed. One return at a time; [backstop] starts a new one later if the child is still elsewhere.
     */
    fun returnToKiosk(ctx: Context, why: String) {
        val c = ctx.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) { handler.post { returnToKiosk(c, why) }; return }
        if (MainActivity.inForeground || Prefs.isMaintenance(c)) return
        // House Install More: leave Play (and anything opened from it) in front until the window ends.
        if (HolPlayPlan.holdKioskReturn(PlaySetup.houseAllowAll(c))) return
        if (returnWhy != null) return
        returnWhy = why
        returnAttempt = 0
        returnSince = android.os.SystemClock.elapsedRealtime()
        openKiosk(c, Reclaim.Method.REORDER)
        Reclaim.retryDelay(0)?.let { handler.postDelayed(returnCheck, it) }
    }

    private fun checkReturned() {
        val why = returnWhy ?: return
        if (MainActivity.inForeground || Prefs.isMaintenance(app)) { onKioskInFront(); return }
        returnAttempt++
        val delay = Reclaim.retryDelay(returnAttempt)
        if (delay == null) {
            val secs = (android.os.SystemClock.elapsedRealtime() - returnSince) / 1000
            KioskLog.add(app, "returnKiosk", "Could not bring Little Explorer back after $returnAttempt tries in ${secs}s ($why)" +
                (AppUsage.openPkg(app)?.let { "; $it still open" } ?: ""), important = true)
            returnWhy = null
            return
        }
        // Lock task drops the tasks of apps that are no longer allowed (when lock task is on).
        runCatching { KioskPolicy.setLockTaskPackages(app, allowedPackages(app)) }
        openKiosk(app, Reclaim.method(returnAttempt))
        handler.postDelayed(returnCheck, delay)
    }

    /** MainActivity.onResume: a pending return is done. */
    fun onKioskInFront() {
        val why = returnWhy ?: return
        handler.removeCallbacks(returnCheck)
        returnWhy = null
        if (returnAttempt > 0) {
            val secs = (android.os.SystemClock.elapsedRealtime() - returnSince) / 1000
            KioskLog.add(app, "returnKiosk", "Back in Little Explorer after ${returnAttempt + 1} tries in ${secs}s ($why)")
        }
    }

    /**
     * The backstop (every [Reclaim.TICK_MS] from [ReturnService], and after enforce): while the screen is on and
     * another app is in front, sends the child back when the device is locked, screen time is up, or the app the
     * kiosk opened is no longer allowed (its minutes may have run out without the alarm firing).
     */
    fun backstop(ctx: Context) {
        val c = ctx.applicationContext
        if (MainActivity.inForeground) return
        val screenOn = runCatching { c.getSystemService(android.os.PowerManager::class.java).isInteractive }.getOrDefault(true)
        if (!screenOn) return
        val open = AppUsage.openPkg(c)
        val why = Reclaim.reason(Reclaim.Check(
            ownsScreen = CrashGuard.shouldOwnScreen(c),
            screenOn = screenOn,
            kioskInFront = MainActivity.inForeground,
            busyOwnScreen = PinSetupActivity.showing || MainActivity.current?.waitingOnResult == true,
            coverUp = coverUp(c),
            openPkg = open,
            openAllowed = open == null || isAllowed(c, open),
        )) ?: return
        returnToKiosk(c, why)
    }

    /**
     * ONE alarm at the next moment the answer can change: the soonest `until` / window end / extraUntil of an
     * allowed app and, while an app opened from the kiosk is in front, its minutes running out and the next
     * local midnight (new day, new budgets). A minute before that app runs out, it fires early for a warning.
     */
    private fun scheduleCheck(ctx: Context, now: Long, states: Map<String, Rules.State>, time: DeviceTime.State? = null) {
        val times = states.values.filter { it.allowed }.mapNotNull { it.until }.toMutableList()
        var kickAt: Long? = null
        val openPkg = AppUsage.openPkg(ctx)
        val open = openPkg?.let { states[it] }?.takeIf { it.allowed }
        if (openPkg != null) {
            times += Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().plusDays(1)
                .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }
        if (open != null) {
            val runOut = if (open.left.isFinite()) now + (open.left * 60_000).toLong() else null
            kickAt = listOfNotNull(open.until, runOut).minOrNull()
            if (kickAt != null) times += kickAt
        }
        times += nextWindowStart(ctx, now) ?: Long.MAX_VALUE // so an opening window updates lock task and kiosk.on('apps')
        // Screen time: when it runs out (and its warning), or when a blocked child may use the tablet again.
        if (time != null && time.allowed && time.until != null && time.why != "parent" && time.why != "open") {
            times += time.until
            val warnMin = (policy(ctx).optJSONObject("deviceTime")?.opt("warnMinutes") as? Number)?.toLong() ?: DeviceTime.WARN_MINUTES.toLong()
            if (time.ends) times += time.until - warnMin * 60_000L
        }
        if (time != null && !time.allowed) time.next?.let { times += it }
        val at = times.filter { it > now && it != Long.MAX_VALUE }.minOrNull()
        val warn = at != null && at == kickAt && at - now > 90_000
        scheduleAlarm(ctx, if (warn) at!! - 60_000 else at, warn)
    }

    /** The next start time (within a day) of any timed rule in the policy; days and children are not checked. */
    private fun nextWindowStart(ctx: Context, now: Long): Long? {
        val zone = ZoneId.systemDefault()
        val t = Instant.ofEpochMilli(now).atZone(zone)
        return allowedEntries(policy(ctx)).values.flatMap { e ->
            val rules = e.optJSONArray("rules") ?: return@flatMap emptyList()
            (0 until rules.length()).mapNotNull { rules.optJSONObject(it)?.takeIf(Rules::timed)?.optString("start") }
        }.mapNotNull { Rules.minutes(it) }.map { m ->
            val today = t.toLocalDate().atStartOfDay(zone).plusMinutes(m.toLong())
            (if (today.isAfter(t)) today else today.plusDays(1)).toInstant().toEpochMilli()
        }.minOrNull()
    }

    private fun scheduleAlarm(ctx: Context, at: Long?, warn: Boolean) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(
            ctx, 0, Intent(ctx, PolicyAlarmReceiver::class.java).putExtra(PolicyAlarmReceiver.EXTRA_WARN, warn),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.cancel(pi)
        if (at == null) return
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at + 500, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at + 500, pi)
        }
    }

    /**
     * Launchable apps other than this one, with their policy state for the active child (`allowed`, the entry's
     * `until`, `left` minutes or null = no limit, `windowUntil` = when the current answer ends, `why` from [Rules])
     * and (unless [withIcons] is false) `icon`: a 96 px PNG data URL, or null.
     */
    fun appList(ctx: Context, withIcons: Boolean = true): JSONArray {
        val entries = allowedEntries(policy(ctx))
        val states = appStates(ctx)
        val out = JSONArray()
        launcherApps(ctx).forEach { app ->
            val st = states[app.pkg]?.takeIf { it.allowed }
            val o = JSONObject().put("package", app.pkg).put("label", app.label).put("allowed", st != null)
                .put("until", (entries[app.pkg]?.opt("until") as? Number)?.toLong() ?: JSONObject.NULL)
                .put("left", st?.left?.takeIf { it.isFinite() }?.let { ceil(it).toInt() } ?: JSONObject.NULL)
                .put("windowUntil", st?.until ?: JSONObject.NULL)
                .put("why", states[app.pkg]?.why ?: "none")
            if (withIcons) o.put("icon", iconDataUrl(ctx, app, ICON_PX_LIST) ?: JSONObject.NULL)
            out.put(o)
        }
        return out
    }

    fun installedApps(ctx: Context): List<Pair<String, String>> = launcherApps(ctx).map { it.pkg to it.label }

    class LauncherApp(val pkg: String, val label: String, val versionCode: Long, val info: ResolveInfo?, val versionName: String = "")

    private fun launcherApps(ctx: Context): List<LauncherApp> {
        val pm = ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = pm.queryIntentActivities(launcher, 0)
            .filter { it.activityInfo.packageName != ctx.packageName }
            .distinctBy { it.activityInfo.packageName }
            .map { ri ->
                val pkg = ri.activityInfo.packageName
                val pi = runCatching { pm.getPackageInfo(pkg, 0) }.getOrNull()
                val vc = pi?.let { PackageInfoCompat.getLongVersionCode(it) } ?: -1L
                LauncherApp(pkg, ri.loadLabel(pm).toString(), vc, ri, pi?.versionName.orEmpty())
            }
            .associateBy { it.pkg }
            .toMutableMap()
        // Hidden apps drop out of queryIntentActivities; parents still need them in status.installedApps / apps.list.
        for (pkg in AppHide.hiddenPackages(ctx)) {
            if (pkg == ctx.packageName || pkg in found) continue
            val hidden = hiddenLauncherApp(pm, pkg) ?: continue
            found[pkg] = hidden
        }
        return found.values.sortedBy { it.label.lowercase() }
    }

    /** A launchable app the kiosk hid: label / version from MATCH_UNINSTALLED_PACKAGES (no ResolveInfo). */
    private fun hiddenLauncherApp(pm: android.content.pm.PackageManager, pkg: String): LauncherApp? {
        val flags = android.content.pm.PackageManager.MATCH_UNINSTALLED_PACKAGES
        val pi = runCatching { pm.getPackageInfo(pkg, flags) }.getOrNull() ?: return null
        val ai = runCatching { pm.getApplicationInfo(pkg, flags) }.getOrNull() ?: return null
        val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(pkg)
        val vc = PackageInfoCompat.getLongVersionCode(pi)
        return LauncherApp(pkg, label, vc, null, pi.versionName.orEmpty())
    }

    // --- icons ---

    /** "pkg:versionCode:px" -> data URL, or "" when rendering failed. */
    private val iconCache = ConcurrentHashMap<String, String>()

    /** The app's launcher icon (adaptive icons included) as a [px]x[px] PNG data URL; null on failure. */
    fun iconDataUrl(ctx: Context, app: LauncherApp, px: Int): String? {
        val key = "${app.pkg}:${app.versionCode}:$px"
        iconCache[key]?.let { return it.ifEmpty { null } }
        val url = try {
            val drawable = app.info?.loadIcon(ctx.packageManager)
                ?: ctx.packageManager.getApplicationInfo(app.pkg, android.content.pm.PackageManager.MATCH_UNINSTALLED_PACKAGES)
                    .loadIcon(ctx.packageManager)
            val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, px, px)
            drawable.draw(Canvas(bmp))
            val bytes = ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
            bmp.recycle()
            "data:image/png;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (e: Throwable) {
            Log.w(TAG, "Icon for ${app.pkg} failed", e)
            null
        }
        // Drop entries for older versions of this package at this size.
        iconCache.keys.removeAll { it.startsWith("${app.pkg}:") && it.endsWith(":$px") && it != key }
        iconCache[key] = url ?: ""
        return url
    }

    fun launch(ctx: Context, pkg: String) {
        if (!isAllowed(ctx, pkg)) throw IllegalStateException("$pkg is not allowed right now")
        if (EscapeGuard.isBlocked(pkg)) throw IllegalStateException("$pkg (system settings) is never opened from the kiosk")
        // A just-allowed app may still be hidden from the previous policy; show it before asking for its launcher.
        runCatching { AppHide.apply(ctx) }
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg)
            ?: throw IllegalArgumentException("$pkg has no launcher activity")
        // Lock task packages follow the rules as of now (a window may have just opened).
        KioskPolicy.setLockTaskPackages(ctx, allowedPackages(ctx))
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val startedAt = AppUsage.start(ctx, pkg)
        // The app never took the screen (the kiosk is still in front): drop that session instead of counting it until the screen goes off.
        val app = ctx.applicationContext
        handler.postDelayed({ runCatching { AppUsage.dropIfBounced(app, pkg, startedAt) } }, AppUsage.BOUNCE_CHECK_MS)
        enforce(ctx) // arms the alarm for this app's window / minutes
    }

    // --- status ---

    /** Status fields other than installedApps and appUsage (always written). */
    fun statusMap(ctx: Context): Map<String, Any> {
        val battery = DeviceInfo.battery(ctx)
        return mapOf(
            "lastSeen" to FieldValue.serverTimestamp(),
            "version" to BuildConfig.VERSION_NAME,
            "versionCode" to BuildConfig.VERSION_CODE,
            "model" to Build.MODEL,
            "manufacturer" to Build.MANUFACTURER,
            "androidVersion" to Build.VERSION.RELEASE,
            "battery" to battery.optInt("level", 0) / 100.0,
            "charging" to battery.optBoolean("charging"),
            "deviceId" to Prefs.deviceId(ctx),
            "deviceOwner" to KioskPolicy.isDeviceOwner(ctx),
            "policyNote" to enforcementNote,
            "timeZone" to ZoneId.systemDefault().id,
            "features" to RemoteCommands.FEATURES,
            "screenLock" to ScreenLock.status(ctx),
            "policyRev" to policyRev(ctx),
            "policySource" to policySource(ctx),
            "deviceTimeNow" to timeState(ctx).let { s -> mapOf("studentId" to (Prefs.activeStudentId(ctx) ?: ""), "allowed" to s.allowed, "why" to s.why,
                "next" to (s.next ?: 0L), "until" to (s.until ?: 0L)) },
            "hol" to HolVisit.status(ctx),
            // Web filter (DnsPlan.status): mode / host / why / rev / ok / err / since / at.
            "dns" to DnsFilter.statusMap(ctx),
            // 22 Text as default SMS app (SmsRolePlan): ok / why / default / hidden (stock SMS apps the kiosk hid).
            "sms" to SmsRole.status(),
            "play" to PlaySetup.status(ctx).let { s -> mapOf(
                "open" to s.open,
                "deadline" to (s.deadline ?: 0L),
                "remainingMs" to (s.remainingMs ?: 0L),
            ) },
        ) + DeviceControls.status(ctx) + (AppInstall.state(ctx)?.let { mapOf("appInstall" to it.toMap()) } ?: emptyMap())
    }

    private fun appsHash(apps: List<LauncherApp>): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("v3-version\n".toByteArray())  // changed format (versionCode/versionName added): forces one rewrite on upgrade
        apps.sortedBy { it.pkg }.forEach { md.update("${it.pkg}\u0000${it.versionCode}\u0000${it.versionName}\u0000${it.label}\n".toByteArray()) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Writes `status.*` with update() and dotted paths, so no other field of the doc (or of `status`) is
     * touched. `status.installedApps` and `status.appUsage` are only included when they changed
     * since the last successful write. Returns null when signed out.
     */
    fun reportStatus(ctx: Context): com.google.android.gms.tasks.Task<Void>? {
        if (auth.currentUser == null) return null
        if (HolDevice.on(ctx) && HolDevice.explorerRef(ctx) != null) return reportExplorer(ctx)
        val id = deviceDocId(ctx) ?: return null
        val fields = HashMap<String, Any>()
        SmsRole.ensure(ctx) // cheap when nothing changed; catches 22 Text installed/removed outside kiosk.install
        statusMap(ctx).forEach { (k, v) -> fields["status.$k"] = v }
        val apps = launcherApps(ctx)
        val hash = appsHash(apps)
        val p = prefs(ctx)
        val sendApps = p.getString(KEY_APPS_HASH, null) != hash
        if (sendApps) {
            fields["status.installedApps"] = apps.map { app -> InstalledAppPlan.entry(app.pkg, app.label, app.versionCode, app.versionName) }
            Log.i(TAG, "Writing status.installedApps: ${apps.size} apps")
        }
        val usage = AppUsage.usageMap(ctx)
        val usageHash = sha256(usage.toString())
        val sendUsage = p.getString(KEY_USAGE_HASH, null) != usageHash
        if (sendUsage) fields["status.appUsage"] = usage
        val byChild = AppUsage.usageByChildMap(ctx)
        val byChildHash = sha256(byChild.toString())
        val sendByChild = p.getString(KEY_CHILD_USAGE_HASH, null) != byChildHash
        if (sendByChild) fields["status.appUsageByChild"] = byChild
        // Screen time per child per day on this tablet (the parent's other devices add it to their daily maximum).
        ScreenTime.tick(ctx)
        val time = ScreenTime.statusMap(ctx)
        val timeHash = sha256(time.toString())
        val sendTime = p.getString(KEY_TIME_HASH, null) != timeHash
        if (sendTime) fields["status.deviceTime"] = time
        // Device event log (KioskLog): the newest entries plus why the kiosk last left the screen unexpectedly.
        val log = KioskLog.forUpload(ctx)
        val lastExit = KioskLog.lastExit(ctx)
        val logHash = sha256(log.toString() + "|" + lastExit?.toString())
        val sendLog = p.getString(KEY_LOG_HASH, null) != logHash
        if (sendLog) {
            fields["status.log"] = log
            if (lastExit != null) fields["status.lastExit"] = mapOf("at" to lastExit.optLong("at"), "why" to lastExit.optString("why"))
        }
        return doc(id).update(fields)
            .addOnSuccessListener {
                // Only remember the hash once the server has it, and only for the doc it was written to.
                if (deviceDocId(ctx) != id) return@addOnSuccessListener
                if (sendApps) p.edit().putString(KEY_APPS_HASH, hash).apply()
                if (sendUsage) p.edit().putString(KEY_USAGE_HASH, usageHash).apply()
                if (sendByChild) p.edit().putString(KEY_CHILD_USAGE_HASH, byChildHash).apply()
                if (sendLog) p.edit().putString(KEY_LOG_HASH, logHash).apply()
                if (sendTime) p.edit().putString(KEY_TIME_HASH, timeHash).apply()
            }
            .addOnFailureListener { e -> Log.w(TAG, "Status update failed", e) }
    }

    /**
     * Group explorer doc: top-level online / appVersion / battery / visiting / name / current /
     * activeStudentId / last / brightness / volume / play / updatedOn. No mute, no screenshot, no
     * tool-usage totals. /me family tablets keep brightness / volume / play under status.*.
     */
    private fun reportExplorer(ctx: Context): com.google.android.gms.tasks.Task<Void>? {
        val ref = HolDevice.explorerRef(ctx) ?: return null
        val battery = DeviceInfo.battery(ctx)
        val hol = HolVisit.explorerState(ctx)
        val fields = HashMap<String, Any?>()
        fields["online"] = true
        fields["appVersion"] = BuildConfig.VERSION_NAME
        fields["battery"] = battery.optInt("level", 0) / 100.0
        fields["visiting"] = hol.visiting
        fields["name"] = hol.name ?: ""
        fields["current"] = hol.current ?: FieldValue.delete()
        fields["activeStudentId"] = hol.studentId ?: FieldValue.delete()
        fields["last"] = hol.last ?: FieldValue.delete()
        fields["dns"] = DnsFilter.statusMap(ctx)
        fields["features"] = explorerFeaturesField(ctx)
        // Same names /me reads under status.*; house docs keep live levels at the top level (like battery).
        val levels = DeviceControls.status(ctx)
        fields["brightness"] = levels.getValue("brightness")
        fields["volume"] = levels.getValue("volume")
        val play = PlaySetup.status(ctx)
        fields["play"] = HolDevicePlan.playReport(play.open, play.deadline, play.remainingMs)
        fields["updatedOn"] = FieldValue.serverTimestamp()
        return ref.update(fields)
            .addOnSuccessListener {
                if (!CameraPhoto.cameraGranted(ctx) && lastExplorerFeatures == null) {
                    ref.update("features", FieldValue.arrayRemove(CameraPhotoPlan.FEATURE))
                }
            }
            .addOnFailureListener { e -> Log.w(TAG, "explorer status update failed", e) }
    }

    /**
     * The web filter's status right after an apply / fallback / restore (otherwise it rides on the 15-minute report):
     * family `status.dns`, house top-level `dns` + `features` (arrayUnion, so nothing else in the list is touched).
     */
    fun writeDnsStatus(ctx: Context, dns: Map<String, Any?>) {
        if (auth.currentUser == null) return
        if (HolDevice.on(ctx)) {
            val ref = HolDevice.explorerRef(ctx) ?: return
            ref.update(mapOf("dns" to dns, "features" to explorerFeaturesField(ctx)))
                .addOnFailureListener { e -> Log.w(TAG, "explorer dns update failed", e) }
            return
        }
        val id = deviceDocId(ctx) ?: return
        val ref = deviceRef(ctx) ?: return
        ref.update("status.dns", dns).addOnFailureListener { e -> Log.w(TAG, "status.dns update failed (${id.take(4)}…)", e) }
    }

    /**
     * House `features`: full list when the last snapshot is known, so `cameraPhoto` can leave when
     * CAMERA is lost. Before the first snapshot, arrayUnion dns (and cameraPhoto when granted).
     */
    private fun explorerFeaturesField(ctx: Context): Any {
        val granted = CameraPhoto.cameraGranted(ctx)
        val known = lastExplorerFeatures
        if (known != null) return HolLoginPlan.features(CameraPhotoPlan.explorerFeatures(known, granted))
        return if (granted) FieldValue.arrayUnion(DnsPlan.FEATURE, CameraPhotoPlan.FEATURE, HolLoginPlan.FEATURE)
        else FieldValue.arrayUnion(DnsPlan.FEATURE, HolLoginPlan.FEATURE)
    }

    private val reportSoonRunnable = Runnable { runCatching { reportStatus(app) } }

    /** An upload in about 10 s (several events in a row make one write). Firestore queues it while offline. */
    fun reportSoon() {
        if (!::app.isInitialized) return
        handler.removeCallbacks(reportSoonRunnable)
        handler.postDelayed(reportSoonRunnable, 10_000)
    }

    /** The internet is back ([NetworkWatch]): restart a failed device-doc listener now (not in 5 min) and upload status. */
    fun onNetworkBack() {
        if (!::app.isInitialized || !isSignedIn()) return
        if (registration == null) {
            Log.i(TAG, "Internet back: restarting the device doc listener")
            startListener()
        }
        reportStatus(app)
        runCatching { SharedTime.sync(app) }
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun toJson(v: Any?): Any = when (v) {
        null -> JSONObject.NULL
        is Timestamp -> v.toDate().time
        is Date -> v.time
        is Map<*, *> -> JSONObject().apply { v.forEach { (k, x) -> put(k.toString(), toJson(x)) } }
        is List<*> -> JSONArray().apply { v.forEach { put(toJson(it)) } }
        is Number, is Boolean, is String -> v
        else -> v.toString()
    }
}

class StatusWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result = try {
        // The web filter's safety net: re-pick / re-apply, and send a pending "filter can't connect" alert.
        DnsFilter.tick()
        DeviceSync.reportStatus(applicationContext)?.let { Tasks.await(it, 60, TimeUnit.SECONDS) }
        Result.success()
    } catch (e: java.util.concurrent.TimeoutException) {
        Result.success() // Queued by Firestore; it will be sent when online.
    } catch (e: Exception) {
        Log.w("StatusWorker", "Status update failed", e)
        Result.retry()
    }
}

/** The rules check alarm (see DeviceSync.scheduleCheck), and time / time-zone changes. */
class PolicyAlarmReceiver : BroadcastReceiver() {
    companion object {
        const val EXTRA_WARN = "warn"
    }

    override fun onReceive(context: Context, intent: Intent) {
        DeviceSync.enforce(context)
        // A clock or zone change can move the web filter into or out of a schedule window.
        if (intent.action != null) DnsFilter.refresh("time change")
        MainActivity.current?.refreshAppsButton()
        if (intent.action == null && intent.getBooleanExtra(EXTRA_WARN, false) &&
            AppUsage.openPkg(context) != null && !MainActivity.inForeground
        ) {
            android.widget.Toast.makeText(context, "1 minute left", android.widget.Toast.LENGTH_LONG).show()
        }
    }
}
