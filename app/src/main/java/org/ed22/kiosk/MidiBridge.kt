package org.ed22.kiosk

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.pm.PackageManager
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import org.json.JSONArray
import org.json.JSONObject

/**
 * kiosk.midi: one MIDI device for the page. USB (and already-connected) devices come from MidiManager; otherwise a
 * Bluetooth LE scan for the MIDI service finds one and MidiManager.openBluetoothDevice opens it (Android does the
 * BLE-MIDI framing). Incoming bytes are split into whole messages and pushed as [emit] ('midi', {data}); a device that
 * goes away pushes ('midiClose', {}). Works with any class-compliant MIDI device. Main thread only.
 */
class MidiBridge(private val activity: MainActivity, private val emit: (String, JSONObject) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val manager: MidiManager? =
        if (activity.packageManager.hasSystemFeature(PackageManager.FEATURE_MIDI)) activity.getSystemService(MidiManager::class.java) else null
    private var device: MidiDevice? = null
    private var input: MidiInputPort? = null // we write to the device
    private var output: MidiOutputPort? = null // the device writes to us
    private var scan: ScanCallback? = null
    private var generation = 0 // a newer open() or close() cancels an open in progress
    private var watching = false
    private var cancelPending: (() -> Unit)? = null

    private val deviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceRemoved(info: MidiDeviceInfo) {
            if (device?.info?.id == info.id) close()
        }
    }

    fun open(args: JSONObject, onOk: (JSONObject) -> Unit, onFail: (String) -> Unit) {
        val m = manager ?: return onFail("MIDI is not supported on this device")
        close(notify = false)
        val gen = ++generation
        var done = false // each open() answers exactly once
        val ok = { r: JSONObject -> if (!done) { done = true; cancelPending = null; onOk(r) } }
        val fail = { e: String -> if (!done) { done = true; cancelPending = null; onFail(e) } }
        cancelPending = { fail("Cancelled") }
        val match = args.optString("match")
        val transport = args.optString("transport", "any")
        val timeoutMs = args.optLong("timeoutMs", 15_000).coerceIn(1_000, 60_000)
        if (!watching) { m.registerDeviceCallback(deviceCallback, handler); watching = true }

        @Suppress("DEPRECATION")
        val found = m.devices.filter {
            val type = transportOf(it)
            type != "virtual" && MidiPlan.allows(transport, type) && MidiPlan.matches(nameOf(it), match) &&
                it.inputPortCount + it.outputPortCount > 0
        }.minByOrNull { if (it.type == MidiDeviceInfo.TYPE_USB) 0 else 1 }
        if (found != null) {
            m.openDevice(found, { d -> opened(gen, d, ok, fail) }, handler)
            return
        }
        if (!MidiPlan.allows(transport, "bluetooth")) return fail("No MIDI device found")
        // As device owner the app grants these itself (no prompt); otherwise Android asks once.
        activity.requestAndroidPermissions(MidiPlan.bluetoothPermissions(Build.VERSION.SDK_INT)) { granted ->
            when {
                gen != generation -> fail("Cancelled")
                granted.values.any { !it } -> fail("Bluetooth permission denied")
                else -> scanBluetooth(m, gen, match, timeoutMs, ok, fail)
            }
        }
    }

    fun send(data: ByteArray): Boolean {
        val port = input ?: throw IllegalStateException(if (device == null) "No MIDI device is open" else "This device does not accept MIDI")
        port.send(data, 0, data.size)
        return true
    }

    /** Closes the device (or stops an open in progress). [notify] pushes 'midiClose' if a device was open. */
    fun close(notify: Boolean = true): Boolean {
        generation++
        stopScan()
        cancelPending?.invoke()
        val had = device != null
        try { output?.close() } catch (_: Exception) {}
        try { input?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        output = null
        input = null
        device = null
        if (had && notify) emit("midiClose", JSONObject())
        return had
    }

    fun destroy() {
        close(notify = false)
        if (watching) manager?.unregisterDeviceCallback(deviceCallback)
        watching = false
    }

    @SuppressLint("MissingPermission")
    private fun scanBluetooth(m: MidiManager, gen: Int, match: String, timeoutMs: Long, ok: (JSONObject) -> Unit, fail: (String) -> Unit) {
        val adapter = activity.getSystemService(BluetoothManager::class.java)?.adapter ?: return fail("This device has no Bluetooth")
        val scanner = adapter.bluetoothLeScanner
        if (!adapter.isEnabled || scanner == null) return fail("Bluetooth is off")
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (scan !== this) return
                val name = result.scanRecord?.deviceName ?: try { result.device.name } catch (e: SecurityException) { null }
                if (!MidiPlan.matches(name, match)) return
                stopScan()
                m.openBluetoothDevice(result.device, { d -> opened(gen, d, ok, fail) }, handler)
            }

            override fun onScanFailed(errorCode: Int) {
                if (scan !== this) return
                stopScan()
                fail("Bluetooth scan failed ($errorCode)")
            }
        }
        scan = cb
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(MidiPlan.BLE_MIDI_SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, cb)
        handler.postDelayed({
            if (scan === cb) {
                stopScan()
                fail("No MIDI device found (is it on and not connected to another app?)")
            }
        }, timeoutMs)
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        val cb = scan ?: return
        scan = null
        try {
            activity.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner?.stopScan(cb)
        } catch (_: Exception) {}
    }

    private fun opened(gen: Int, d: MidiDevice?, ok: (JSONObject) -> Unit, fail: (String) -> Unit) {
        if (d == null) return fail("Could not open the MIDI device")
        if (gen != generation) { d.close(); return fail("Cancelled") }
        val info = d.info
        device = d
        input = if (info.inputPortCount > 0) d.openInputPort(0) else null
        output = if (info.outputPortCount > 0) d.openOutputPort(0) else null
        val framer = MidiFramer { msg ->
            val data = JSONArray().apply { msg.forEach { put(it.toInt() and 0xFF) } }
            handler.post { if (device === d) emit("midi", JSONObject().put("data", data)) }
        }
        output?.connect(object : MidiReceiver() {
            override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) = synchronized(framer) { framer.feed(msg, offset, count) }
        })
        ok(describe(info))
    }

    private fun transportOf(info: MidiDeviceInfo) = when (info.type) {
        MidiDeviceInfo.TYPE_USB -> "usb"
        MidiDeviceInfo.TYPE_BLUETOOTH -> "bluetooth"
        else -> "virtual"
    }

    private fun nameOf(info: MidiDeviceInfo): String? = info.properties.let {
        MidiPlan.name(it.getString(MidiDeviceInfo.PROPERTY_NAME), it.getString(MidiDeviceInfo.PROPERTY_PRODUCT), it.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER))
    }

    private fun describe(info: MidiDeviceInfo) = JSONObject()
        .put("name", nameOf(info) ?: JSONObject.NULL)
        .put("manufacturer", info.properties.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER) ?: JSONObject.NULL)
        .put("transport", transportOf(info))
        .put("canSend", info.inputPortCount > 0)
        .put("canReceive", info.outputPortCount > 0)
}
