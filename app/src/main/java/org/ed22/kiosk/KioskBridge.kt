package org.ed22.kiosk

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.Location
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.WindowManager
import android.webkit.WebView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Native side of `window.kiosk`. Pages post `{id, method, args}` messages through the `KioskNative`
 * object, which WebView only injects into pages whose origin is in [KioskConfig.BRIDGE_ORIGIN_RULES].
 * Replies are `{id, result}` or `{id, error}`; pushed events are `{event, data}`.
 */
class KioskBridge(private val activity: MainActivity) : WebViewCompat.WebMessageListener {
    companion object {
        private const val TAG = "KioskBridge"
        private const val OBJECT_NAME = "KioskNative"

        private val PERMISSION_NAMES: Map<String, List<String>> = buildMap {
            put("camera", listOf(Manifest.permission.CAMERA))
            put("microphone", listOf(Manifest.permission.RECORD_AUDIO))
            put("location", MainActivity.LOCATION_PERMISSIONS.toList())
            put("phone", listOf(Manifest.permission.READ_PHONE_STATE))
            if (Build.VERSION.SDK_INT >= 29) put("activity", listOf(Manifest.permission.ACTIVITY_RECOGNITION))
            put("bluetooth", MidiPlan.bluetoothPermissions(Build.VERSION.SDK_INT).toList())
        }

        private val VOLUME_STREAMS = mapOf(
            "music" to AudioManager.STREAM_MUSIC,
            "ring" to AudioManager.STREAM_RING,
            "alarm" to AudioManager.STREAM_ALARM,
            "notification" to AudioManager.STREAM_NOTIFICATION,
            "system" to AudioManager.STREAM_SYSTEM,
            "call" to AudioManager.STREAM_VOICE_CALL,
        )

        /** The location lookup behind kiosk.getLocation and the remote getLocation command (DeviceSync): [done] gets the location JSON, or null and why. */
        @SuppressLint("MissingPermission")
        fun lookupLocation(ctx: Context, highAccuracy: Boolean, done: (JSONObject?, String) -> Unit) {
                val lm = ctx.getSystemService(LocationManager::class.java)
                val gps = lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                val net = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
                val provider = when {
                    gps && (highAccuracy || !net) -> LocationManager.GPS_PROVIDER
                    net -> LocationManager.NETWORK_PROVIDER
                    else -> {
                        done(null, "Location is turned off on this device")
                        return
                    }
                }
                LocationManagerCompat.getCurrentLocation(
                    lm, provider, null as android.os.CancellationSignal?, ContextCompat.getMainExecutor(ctx)
                ) { location ->
                    val loc = location ?: lm.getLastKnownLocation(provider)
                    if (loc == null) done(null, "Location unavailable") else done(locationJson(loc), "")
                }
        }

        private fun locationJson(loc: Location) = JSONObject()
            .put("latitude", loc.latitude)
            .put("longitude", loc.longitude)
            .put("accuracyM", loc.accuracy.toDouble())
            .put("altitudeM", if (loc.hasAltitude()) loc.altitude else JSONObject.NULL)
            .put("speedMps", if (loc.hasSpeed()) loc.speed.toDouble() else JSONObject.NULL)
            .put("bearing", if (loc.hasBearing()) loc.bearing.toDouble() else JSONObject.NULL)
            .put("provider", loc.provider ?: JSONObject.NULL)
            .put("timestamp", loc.time)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val sensors = SensorHub(activity)
    private var mainFrame: JavaScriptReplyProxy? = null
    private var fallbackShim: String? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    /** Utterances waiting to be spoken, in order; [speaking] is the one TextToSpeech is saying now. */
    private val speechQueue = ArrayDeque<Pair<String, String>>()
    private var speaking: String? = null
    private var nextUtterance = 1
    private val nfc = NfcReader(activity) { tag -> handler.post { emit("nfc", tag) } }
    /** kiosk.midi events go to the frame that opened the device (like sensor readings), so iframes work too. */
    private var midiProxy: JavaScriptReplyProxy? = null
    private val midi = MidiBridge(activity) { event, data ->
        midiProxy?.let { send(it, JSONObject().put("event", event).put("data", data)) }
    }
    /** kiosk.ble events go to the frame that scanned/opened the device, so iframes work too. */
    private var bleProxy: JavaScriptReplyProxy? = null
    private val ble = BleBridge(activity) { event, data ->
        bleProxy?.let { send(it, JSONObject().put("event", event).put("data", data)) }
    }
    private var lastBattery: String? = null
    private var lastNetwork: String? = null
    private val policyListener: (JSONObject) -> Unit = { policy -> emit("policy", policy) }
    private val appsListener: (Set<String>) -> Unit = { allowed -> emit("apps", JSONObject().put("allowed", JSONArray(allowed.sorted()))) }
    /** kiosk.on('deviceTime', s): the active child's screen time changed (same shape as Linux laptop agent, with studentId). */
    private val timeListener: (DeviceTime.State) -> Unit = { s -> emit("deviceTime", s.toJson().put("studentId", Prefs.activeStudentId(activity) ?: "")) }
    /** kiosk.on('dns', s): the web filter's status changed (s.paused / s.text for parent mode). */
    private val dnsListener: (JSONObject) -> Unit = { s -> emit("dns", s) }
    private val playListener: (JSONObject) -> Unit = { s -> emit("play", s) }
    /** Event carries only the login id. The custom token is pulled once with kiosk.hol.takeLogin(). */
    private val holLoginListener: (String) -> Unit = { loginId -> emit("holLogin", JSONObject().put("loginId", loginId)) }
    private val appInstallListener: (JSONObject) -> Unit = { s -> emit("appInstall", s) }
    private val timeWarnListener: (Int) -> Unit = { left -> emit("deviceTimeWarning", JSONObject().put("minutesLeft", left)) }
    private val quickSettingsListener: (QuickSettingsPlan.Allowed) -> Unit = { a ->
        emit("quickSettings", a.toJson(HolDevice.on(activity)))
    }

    private inner class Call(val id: Int, val proxy: JavaScriptReplyProxy) {
        fun ok(result: Any? = true) =
            send(proxy, JSONObject().put("id", id).put("result", result ?: JSONObject.NULL))

        fun fail(message: String) = send(proxy, JSONObject().put("id", id).put("error", message))
    }

    fun install(webView: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            Log.e(TAG, "This WebView is too old for the kiosk bridge; update Android System WebView.")
            return
        }
        WebViewCompat.addWebMessageListener(webView, OBJECT_NAME, KioskConfig.BRIDGE_ORIGIN_RULES, this)
        val shim = activity.assets.open("kiosk.js").bufferedReader().use { it.readText() } + "\n" +
            activity.assets.open("ble-shim.js").bufferedReader().use { it.readText() }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, shim, KioskConfig.BRIDGE_ORIGIN_RULES)
        } else {
            fallbackShim = shim
        }
        ContextCompat.registerReceiver(
            activity, batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        activity.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
        ContextCompat.registerReceiver(
            activity, screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        DeviceSync.addListener(policyListener)
        DeviceSync.appsListeners += appsListener
        DeviceSync.timeListeners += timeListener
        DnsFilter.listeners += dnsListener
        PlaySetup.listeners += playListener
        HolLogin.listen(holLoginListener)
        AppInstall.listeners += appInstallListener
        DeviceSync.timeWarnListeners += timeWarnListener
        DeviceSync.quickSettingsListeners += quickSettingsListener
    }

    fun onNavigation(webView: WebView, url: String) {
        mainFrame = null
        sensors.clearAll()
        midi.close(notify = false)
        midiProxy = null
        ble.stopScan()
        ble.close(deviceId = null, notify = false)
        bleProxy = null
        injectFallback(webView, url)
    }

    fun onPageFinished(webView: WebView, url: String) = injectFallback(webView, url)

    fun onResume() {
        sensors.resume()
        nfc.onResume()
    }

    fun onPause() {
        sensors.pause()
        nfc.onPause()
    }

    fun onFocusChanged(focused: Boolean) = emit("focus", JSONObject().put("focused", focused))

    fun destroy() {
        DeviceSync.removeListener(policyListener)
        DeviceSync.appsListeners -= appsListener
        DeviceSync.timeListeners -= timeListener
        DnsFilter.listeners -= dnsListener
        PlaySetup.listeners -= playListener
        HolLogin.unlisten(holLoginListener)
        AppInstall.listeners -= appInstallListener
        DeviceSync.timeWarnListeners -= timeWarnListener
        DeviceSync.quickSettingsListeners -= quickSettingsListener
        sensors.clearAll()
        midi.destroy()
        ble.destroy()
        try {
            activity.unregisterReceiver(batteryReceiver)
            activity.unregisterReceiver(screenReceiver)
            activity.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        } catch (e: IllegalArgumentException) {
            // Never registered.
        }
        tts?.shutdown()
        tts = null
    }

    private fun injectFallback(webView: WebView, url: String) {
        val shim = fallbackShim ?: return
        if (KioskConfig.isTrusted(Uri.parse(url))) webView.evaluateJavascript(shim, null)
    }

    override fun onPostMessage(
        view: WebView,
        message: WebMessageCompat,
        sourceOrigin: Uri,
        isMainFrame: Boolean,
        replyProxy: JavaScriptReplyProxy,
    ) {
        val msg = try {
            JSONObject(message.data ?: return)
        } catch (e: JSONException) {
            return
        }
        if (isMainFrame) mainFrame = replyProxy
        if (isMainFrame && view === activity.webView && msg.optString("method") == "appsList") activity.setPageHasAppsUi(true)
        val call = Call(msg.optInt("id", -1), replyProxy)
        val args = msg.optJSONObject("args") ?: JSONObject()
        // Quick-settings setters: only the top frame of ed22.org/mobile, and only what the parent allowed (view.url follows pushState).
        QuickSettingsPlan.gate(msg.optString("method"), DeviceSync.quickSettings(activity), isMainFrame, view.url)?.let {
            call.fail(it)
            return
        }
        val method = msg.optString("method")
        if ((method == "holTakeLogin" || method == "holLoginResult") && !HolLoginPlan.bridgeAllowed(isMainFrame, view.url)) {
            call.fail("not mobile")
            return
        }
        try {
            handle(msg.optString("method"), args, call)
        } catch (e: Exception) {
            Log.w(TAG, "kiosk.${msg.optString("method")} failed", e)
            call.fail(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun handle(method: String, args: JSONObject, call: Call) {
        when (method) {
            "hello" -> call.ok(
                JSONObject()
                    .put("version", BuildConfig.VERSION_NAME)
                    .put("deviceId", Prefs.deviceId(activity))
            )
            "getBattery" -> call.ok(DeviceInfo.battery(activity))
            "getNetwork" -> call.ok(DeviceInfo.network(activity))
            "getWifi" -> call.ok(DeviceInfo.wifi(activity))
            "getDevice" -> call.ok(DeviceInfo.device(activity))
            "getStorage" -> call.ok(DeviceInfo.storage())
            "getMemory" -> call.ok(DeviceInfo.memory(activity))
            "getLocation" -> getLocation(args, call)
            "getPermissions" -> call.ok(permissionStatus())
            "requestPermissions" -> requestPermissions(args, call)
            "vibrate" -> call.ok(vibrate(args))
            "getQuickSettings" -> call.ok(quickSettings())
            "getBrightness" -> call.ok(brightness())
            "setBrightness" -> call.ok(setBrightness(args.optDouble("level", -1.0)))
            "getVolume" -> call.ok(volumes())
            "setVolume" -> call.ok(setVolume(args))
            "setMuted" -> call.ok(setMuted(args.optBoolean("muted")))
            "setKeepScreenOn" -> call.ok(setKeepScreenOn(args.optBoolean("on", true)))
            "setTorch" -> call.ok(setTorch(args.optBoolean("on", true)))
            "setOrientation" -> call.ok(setOrientation(args.optString("orientation", "auto")))
            "toast" -> {
                Toast.makeText(activity, args.optString("text"), Toast.LENGTH_LONG).show()
                call.ok()
            }
            "speak" -> call.ok(speak(args.optString("text")))
            "stopSpeaking" -> call.ok(stopSpeaking())
            "cancelSpeak" -> call.ok(cancelSpeak(args.optString("id")))
            "nfcStatus" -> call.ok(nfc.status())
            "nfcEnable" -> call.ok(nfc.enable())
            "nfcDisable" -> call.ok(nfc.disable())
            "storageGet" -> call.ok(NativeStorage.get(activity, args.optString("key")) ?: JSONObject.NULL)
            "storageSet" -> {
                if (!args.has("value") || args.isNull("value")) throw IllegalArgumentException("value is required")
                NativeStorage.set(activity, args.optString("key"), args.get("value").toString())
                call.ok()
            }
            "storageRemove" -> {
                NativeStorage.remove(activity, args.optString("key"))
                call.ok()
            }
            "storageKeys" -> call.ok(NativeStorage.keys(activity))
            "getScreen" -> call.ok(screen())
            "isInFocus" -> call.ok(activity.hasWindowFocus())
            "reload" -> {
                call.ok()
                activity.webView.reload()
            }
            "goHome" -> {
                call.ok()
                activity.goHome()
            }
            "reboot" -> call.ok(KioskPolicy.reboot(activity))
            "sensorList" -> call.ok(sensors.list())
            "sensorWatch" -> sensorWatch(args, call)
            "sensorClear" -> {
                sensors.clear(args.optInt("watchId"))
                call.ok()
            }
            "setAuth" -> {
                val token = args.optString("token")
                if (token.isBlank()) throw IllegalArgumentException("token is required")
                val docId = args.optString("deviceDocId").takeIf { it.isNotBlank() && !args.isNull("deviceDocId") }
                DeviceSync.setAuth(token, docId) { r ->
                    r.fold({ call.ok(it) }, { e -> call.fail(e.message ?: "Sign-in failed") })
                }
            }
            "getAuth" -> call.ok(DeviceSync.authInfo().put("policy", DeviceSync.policy(activity)).also { auth ->
                DeviceTitlePlan.forAuth(DeviceSync.isSignedIn(), DeviceSync.deviceTitle(activity))?.let { auth.put("deviceTitle", it) }
            })
            "signOut" -> {
                DeviceSync.signOut()
                call.ok()
            }
            "setActiveChild" -> {
                val parsed = Rules.parseSetActiveChildArgs(args)
                if (parsed.apply) DeviceSync.setActiveChild(activity, parsed.studentId)
                call.ok(Prefs.activeStudentId(activity) ?: JSONObject.NULL)
            }
            "appsList" -> call.ok(DeviceSync.appList(activity))
            "appsUsage" -> call.ok(AppUsage.usage(activity))
            "appsUsageByChild" -> call.ok(JSONObject(AppUsage.usageByChildMap(activity)))
            "policySet" -> call.ok(DeviceSync.setLocalPolicy(activity, args.optJSONObject("policy") ?: throw IllegalArgumentException("policy is required")))
            "policyNeed" -> {
                val need = RequiresPlan.parseOrNull(args.optJSONObject("need"))
                if (need == null) call.ok(JSONObject.NULL)
                else {
                    Prefs.setNeed(activity, need)
                    DeviceSync.enforce(activity)
                    call.ok(JSONObject().put("ok", true))
                }
            }
            "policyGet" -> call.ok(DeviceSync.policyInfo(activity))
            "holEnd" -> {
                HolVisit.end(activity, args.optString("reason").takeIf { it.isNotBlank() && !args.isNull("reason") }, pageInitiated = true)
                call.ok(true)
            }
            "holSetVisit" -> {
                val ends = (args.opt("endsAtMs") as? Number)?.toLong() ?: throw IllegalArgumentException("endsAtMs is required")
                val warn = (args.opt("warnMin") as? Number)?.toInt()
                val reserve = args.optString("reserveId").takeIf { it.isNotBlank() && !args.isNull("reserveId") }
                call.ok(HolVisit.setVisit(activity, ends, warn, reserve))
            }
            "holTakeLogin" -> call.ok(HolLogin.takeLogin() ?: JSONObject.NULL)
            "holLoginResult" -> {
                HolLogin.loginResult(
                    args.optString("loginId").takeIf { it.isNotBlank() },
                    args.optBoolean("ok"),
                    args.optString("why").takeIf { it.isNotBlank() && !args.isNull("why") },
                )
                call.ok(true)
            }
            "holReport" -> call.ok(HolVisit.report(activity, args))
            "deviceTime" -> {
                val sid = if (args.has("studentId")) args.optString("studentId").takeIf { it.isNotEmpty() && !args.isNull("studentId") } else Prefs.activeStudentId(activity)
                call.ok(DeviceSync.timeStateJson(activity, sid))
            }
            "deviceTimeExtra" -> {
                val sid = if (args.has("studentId")) args.optString("studentId").takeIf { it.isNotEmpty() && !args.isNull("studentId") } else Prefs.activeStudentId(activity)
                DeviceSync.grantLocalExtra(activity, studentId = sid)
                call.ok(DeviceSync.timeStateJson(activity, sid))
            }
            "screenOff" -> call.ok(activity.screenOffFromPage())
            "dnsStatus" -> call.ok(DnsFilter.statusJson(activity))
            "appsLaunch" -> {
                DeviceSync.launch(activity, args.optString("package"))
                call.ok()
            }
            // Any trusted ed22.org page (Ed22 does approval); resolves the {id, at, phase, ok, why, …} payload.
            "appsInstall" -> call.ok(AppInstall.startFromPage(activity, args))
            "appsInstallStatus" -> call.ok(AppInstall.statusJson(activity))
            "playOpen" -> call.ok(PlaySetup.open(activity, (args.opt("minutes") as? Number)?.toInt()))
            "playClose" -> call.ok(PlaySetup.close(activity))
            "playStatus" -> call.ok(PlaySetup.statusJson(activity))
            "midiOpen" -> {
                midiProxy = call.proxy
                midi.open(args, { call.ok(it) }, { call.fail(it) })
            }
            "midiSend" -> call.ok(midi.send(MidiPlan.bytes(args.optJSONArray("data"))))
            "midiClose" -> call.ok(midi.close(notify = false))
            "bleAvailable" -> call.ok(ble.available())
            "bleGetDevices" -> call.ok(ble.getDevices())
            "bleStartScan" -> {
                bleProxy = call.proxy
                ble.startScan(args, { call.ok(it) }, { call.fail(it) })
            }
            "bleStopScan" -> call.ok(ble.stopScan())
            "bleOpen" -> {
                bleProxy = call.proxy
                ble.open(args, { call.ok(it) }, { call.fail(it) })
            }
            "bleWrite" -> ble.write(args, { call.ok(it) }, { call.fail(it) })
            "bleRead" -> ble.read(args, { call.ok(it) }, { call.fail(it) })
            "bleSubscribe" -> ble.subscribe(args, enable = true, { call.ok(it) }, { call.fail(it) })
            "bleUnsubscribe" -> ble.subscribe(args, enable = false, { call.ok(it) }, { call.fail(it) })
            "bleClose" -> call.ok(ble.close(args.optString("deviceId", "").ifBlank { null }, notify = false))
            else -> call.fail("Unknown kiosk method: $method")
        }
    }

    // --- events ---

    private fun send(proxy: JavaScriptReplyProxy, payload: JSONObject) {
        try {
            proxy.postMessage(payload.toString())
        } catch (e: Exception) {
            // The page that asked has gone away.
        }
    }

    private fun emit(event: String, data: Any) {
        val proxy = mainFrame ?: return
        send(proxy, JSONObject().put("event", event).put("data", data))
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val battery = DeviceInfo.battery(activity)
            val key = "${battery.opt("level")}|${battery.opt("charging")}|${battery.opt("plugged")}"
            if (key == lastBattery) return
            lastBattery = key
            emit("battery", battery)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON) activity.pageSleepScreenOn()
            emit("screen", JSONObject().put("on", intent.action == Intent.ACTION_SCREEN_ON))
        }
    }

    private fun screen(): JSONObject {
        val brightness = activity.window.attributes.screenBrightness
        return JSONObject()
            .put("on", activity.getSystemService(android.os.PowerManager::class.java).isInteractive)
            .put("brightness", if (brightness < 0) -1.0 else brightness.toDouble())
            .put(
                "orientation",
                if (activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait"
            )
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            HistoryReporter.flush(activity)
            changed()
        }

        override fun onLost(network: Network) = changed()

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changed()

        private fun changed() {
            handler.post {
                val net = DeviceInfo.network(activity)
                val key = net.toString()
                if (key != lastNetwork) {
                    lastNetwork = key
                    emit("network", net)
                }
            }
        }
    }

    // --- permissions and location ---

    private fun permissionStatus(): JSONObject = JSONObject().apply {
        PERMISSION_NAMES.forEach { (name, perms) ->
            put(name, if (name == "bluetooth") perms.all(activity::isGranted) else perms.any(activity::isGranted))
        }
    }

    private fun requestPermissions(args: JSONObject, call: Call) {
        val names = args.optJSONArray("permissions") ?: JSONArray()
        val wanted = (0 until names.length()).flatMap { i ->
            val name = names.optString(i)
            PERMISSION_NAMES[name] ?: throw IllegalArgumentException("Unknown permission: $name")
        }
        activity.requestAndroidPermissions(wanted.toTypedArray()) { call.ok(permissionStatus()) }
    }

    private fun getLocation(args: JSONObject, call: Call) {
        activity.requestAndroidPermissions(MainActivity.LOCATION_PERMISSIONS) { granted ->
            if (granted.values.none { it }) {
                call.fail("Location permission denied")
                return@requestAndroidPermissions
            }
            lookupLocation(activity, args.optBoolean("highAccuracy")) { loc, why ->
                if (loc == null) call.fail(why) else call.ok(loc)
            }
        }
    }

    // --- sensors ---

    private fun sensorWatch(args: JSONObject, call: Call) {
        val type = args.optString("type")
        val rateMs = args.optLong("rateMs", 100)
        val start = {
            val id = sensors.watch(type, rateMs) { reading ->
                send(call.proxy, JSONObject().put("event", "sensor").put("data", reading))
            }
            call.ok(id)
        }
        if (type.startsWith("step_") && Build.VERSION.SDK_INT >= 29) {
            activity.requestAndroidPermissions(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION)) {
                try {
                    start()
                } catch (e: Exception) {
                    call.fail(e.message ?: "Sensor unavailable")
                }
            }
        } else {
            start()
        }
    }

    // --- device controls ---

    private fun vibrate(args: JSONObject): Boolean {
        val vibrator = activity.getSystemService(Vibrator::class.java) ?: return false
        if (!vibrator.hasVibrator()) return false
        val pattern = args.optJSONArray("pattern")
        val effect = if (pattern != null && pattern.length() > 0) {
            // Same format as navigator.vibrate: on, off, on, ... in milliseconds.
            val timings = LongArray(pattern.length() + 1) { i -> if (i == 0) 0 else pattern.optLong(i - 1) }
            VibrationEffect.createWaveform(timings, -1)
        } else {
            VibrationEffect.createOneShot(args.optLong("ms", 200).coerceIn(1, 10_000), VibrationEffect.DEFAULT_AMPLITUDE)
        }
        vibrator.vibrate(effect)
        return true
    }

    /** /mobile's panel in one call (BRIDGE-SPEC Snapshot); allowed.wifi is always false here. */
    private fun quickSettings(): JSONObject {
        val network = DeviceInfo.network(activity)
        return JSONObject()
            .put("allowed", DeviceSync.quickSettings(activity).toJson(HolDevice.on(activity)))
            .put("brightness", brightness())
            .put("volume", volume())
            .put("wifi", DeviceInfo.wifi(activity))
            .put("network", JSONObject().put("online", network.optBoolean("online")).put("type", network.optString("type")))
            .put("activeStudentId", Prefs.activeStudentId(activity) ?: JSONObject.NULL)
    }

    /** The kiosk window's brightness, or the system setting (0-255) while the window does not override it. */
    private fun brightness(): JSONObject {
        val own = activity.window.attributes.screenBrightness
        val level = if (own >= 0) own.toDouble()
            else Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255.0
        return QuickSettingsPlan.brightness(level)
    }

    /** -1 returns to the system setting; otherwise clamped to min..1 and rounded to the step. Resolves the read-back. */
    private fun setBrightness(level: Double): JSONObject {
        val attrs = activity.window.attributes
        attrs.screenBrightness = if (level < 0) {
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        } else {
            QuickSettingsPlan.brightnessLevel(level).toFloat()
        }
        activity.window.attributes = attrs
        return brightness().also { emit("brightness", it) }
    }

    /** The panel's Volume: the media stream. */
    private fun volume(): JSONObject {
        val am = activity.getSystemService(AudioManager::class.java)
        val s = AudioManager.STREAM_MUSIC
        return QuickSettingsPlan.volume(am.getStreamVolume(s), am.getStreamMaxVolume(s), am.isStreamMute(s))
    }

    private fun setMuted(muted: Boolean): JSONObject {
        activity.getSystemService(AudioManager::class.java)
            .adjustStreamVolume(AudioManager.STREAM_MUSIC, if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
        return volume().also { emit("volume", it) }
    }

    private fun volumes(): JSONObject {
        val am = activity.getSystemService(AudioManager::class.java)
        return JSONObject().apply {
            VOLUME_STREAMS.forEach { (name, stream) ->
                val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
                put(name, am.getStreamVolume(stream).toDouble() / max)
            }
        }
    }

    /** With a stream: the old per-stream form, resolving [volumes]. Without: the panel's media volume, resolving [volume]. */
    private fun setVolume(args: JSONObject): JSONObject {
        val name = args.optString("stream", "music")
        val stream = VOLUME_STREAMS[name] ?: throw IllegalArgumentException("Unknown volume stream: $name")
        val am = activity.getSystemService(AudioManager::class.java)
        val max = am.getStreamMaxVolume(stream)
        am.setStreamVolume(stream, (args.optDouble("level", 0.5).coerceIn(0.0, 1.0) * max).roundToInt(), 0)
        val now = volume().also { emit("volume", it) }
        return if (args.has("stream")) volumes() else now
    }

    private fun setKeepScreenOn(on: Boolean): Boolean = activity.setKeepScreenOnWanted(on)

    private fun setTorch(on: Boolean): Boolean {
        val cm = activity.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: throw IllegalStateException("This device has no flashlight")
        cm.setTorchMode(id, on)
        return on
    }

    private fun setOrientation(orientation: String): String {
        if (orientation != "portrait" && orientation != "landscape" && orientation != "auto") {
            throw IllegalArgumentException("Orientation must be portrait, landscape or auto")
        }
        val applied = HolRotationPlan.pageRequest(HolDevice.on(activity), DeviceSync.rawQuickSettings(activity), orientation)
        activity.requestedOrientation = when (applied) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        return orientation
    }

    /** Queues [text] and returns its utterance id; progress is pushed as 'speech' events. */
    private fun speak(text: String): String {
        if (text.isBlank()) throw IllegalArgumentException("Nothing to say")
        val id = "u${nextUtterance++}"
        speechQueue.addLast(id to text)
        if (tts == null) {
            tts = TextToSpeech(activity) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) speakNext() else failAllSpeech()
            }.apply { setOnUtteranceProgressListener(speechListener) }
        } else if (ttsReady) {
            speakNext()
        }
        return id
    }

    private fun speakNext() {
        if (speaking != null || !ttsReady) return
        val (id, text) = speechQueue.removeFirstOrNull() ?: return
        speaking = id
        if (tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) speechEnded(id, "error")
    }

    private fun speechEnded(id: String, state: String) {
        if (speaking != id) return // Already reported (e.g. cancelled).
        speaking = null
        emitSpeech(id, state)
        speakNext()
    }

    private fun failAllSpeech() {
        while (speechQueue.isNotEmpty()) emitSpeech(speechQueue.removeFirst().first, "error")
    }

    /** Cancels one utterance, queued or playing. Returns false if it already finished. */
    private fun cancelSpeak(id: String): Boolean {
        if (speaking == id) {
            tts?.stop()
            speechEnded(id, "stopped")
            return true
        }
        val queued = speechQueue.firstOrNull { it.first == id } ?: return false
        speechQueue.remove(queued)
        emitSpeech(id, "stopped")
        return true
    }

    private fun stopSpeaking(): Boolean {
        while (speechQueue.isNotEmpty()) emitSpeech(speechQueue.removeFirst().first, "stopped")
        speaking?.let { id ->
            tts?.stop()
            speechEnded(id, "stopped")
        }
        return true
    }

    private fun emitSpeech(id: String, state: String) =
        emit("speech", JSONObject().put("id", id).put("state", state))

    private val speechListener = object : UtteranceProgressListener() {
        override fun onStart(id: String) {
            handler.post { if (speaking == id) emitSpeech(id, "start") }
        }

        override fun onDone(id: String) {
            handler.post { speechEnded(id, "done") }
        }

        override fun onStop(id: String, interrupted: Boolean) {
            handler.post { speechEnded(id, "stopped") }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(id: String) {
            handler.post { speechEnded(id, "error") }
        }

        override fun onError(id: String, errorCode: Int) {
            handler.post { speechEnded(id, "error") }
        }
    }
}
