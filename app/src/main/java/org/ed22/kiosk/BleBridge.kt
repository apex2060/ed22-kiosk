package org.ed22.kiosk

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * kiosk.ble: generic Bluetooth LE GATT bridge for pages (and the document-start navigator.bluetooth shim).
 * Reuses MidiPlan.bluetoothPermissions and supports scanning, multiple concurrent connections keyed by
 * deviceId, per-connection serialized GATT operations, notifications/indications, and persisted granted devices.
 * Main thread only.
 */
class BleBridge(private val activity: MainActivity, private val emit: (String, JSONObject) -> Unit) {
    companion object {
        private const val PREFS_FILE = "kiosk_ble"
        private const val KEY_DEVICES = "granted_devices"
        private val CCCD_UUID: UUID = UUID.fromString(BlePlan.CCCD_UUID)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val sessions = LinkedHashMap<String, GattSession>()
    private var lastDeviceId: String? = null
    private var activeScan: ScanCallback? = null
    private var scanTimeout: Runnable? = null

    private fun adapter(): BluetoothAdapter? {
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return null
        return activity.getSystemService(BluetoothManager::class.java)?.adapter
    }

    fun available(): Boolean = adapter()?.isEnabled == true

    fun getDevices(): JSONArray {
        val list = BlePlan.decodeGrantedDevices(prefs().getString(KEY_DEVICES, null))
        return JSONArray().apply {
            for (d in list) put(JSONObject().put("id", d.id).put("name", d.name ?: JSONObject.NULL))
        }
    }

    private fun recordGrantedDevice(id: String, name: String?) {
        val prev = BlePlan.decodeGrantedDevices(prefs().getString(KEY_DEVICES, null))
        val updated = BlePlan.upsertGrantedDevice(prev, id, name)
        prefs().edit().putString(KEY_DEVICES, BlePlan.encodeGrantedDevices(updated)).apply()
    }

    private fun prefs() = activity.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    private fun withBluetoothReady(onReady: (BluetoothAdapter) -> Unit, onFail: (String) -> Unit) {
        val a = adapter() ?: return onFail("Bluetooth LE is not supported on this device")
        if (!a.isEnabled) return onFail("Bluetooth is off")
        activity.requestAndroidPermissions(MidiPlan.bluetoothPermissions(Build.VERSION.SDK_INT)) { granted ->
            if (granted.values.any { !it }) onFail("Bluetooth permission denied")
            else onReady(a)
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan(args: JSONObject, onOk: (JSONObject) -> Unit, onFail: (String) -> Unit) {
        stopScan()
        val (acceptAll, filters) = BlePlan.parseFilters(args)
        val timeoutMs = args.optLong("timeoutMs", 30_000L).coerceIn(1_000L, 120_000L)
        withBluetoothReady({ a ->
            val scanner = a.bluetoothLeScanner ?: return@withBluetoothReady onFail("Bluetooth is off")
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (activeScan !== this) return
                    val name = scanName(result)
                    val services = scanServices(result)
                    if (!BlePlan.matchesFilters(name, services, acceptAll, filters)) return
                    emit(
                        "bleScan",
                        JSONObject()
                            .put("id", result.device.address)
                            .put("name", name ?: JSONObject.NULL)
                            .put("rssi", result.rssi)
                            .put("services", JSONArray(services))
                    )
                }

                override fun onScanFailed(errorCode: Int) {
                    if (activeScan !== this) return
                    stopScan()
                }
            }
            activeScan = cb
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanner.startScan(null, settings, cb)
            val stopTask = Runnable { if (activeScan === cb) stopScan() }
            scanTimeout = stopTask
            handler.postDelayed(stopTask, timeoutMs)
            onOk(JSONObject().put("scanning", true))
        }, onFail)
    }

    @SuppressLint("MissingPermission")
    fun stopScan(): Boolean {
        val cb = activeScan ?: return false
        activeScan = null
        scanTimeout?.let { handler.removeCallbacks(it) }
        scanTimeout = null
        try {
            adapter()?.bluetoothLeScanner?.stopScan(cb)
        } catch (_: Exception) {}
        return true
    }

    @SuppressLint("MissingPermission")
    fun open(args: JSONObject, onOk: (JSONObject) -> Unit, onFail: (String) -> Unit) {
        val deviceId = args.optString("deviceId", "").ifBlank { null }
        val timeoutMs = args.optLong("timeoutMs", 15_000L).coerceIn(1_000L, 60_000L)
        withBluetoothReady({ a ->
            if (deviceId != null) {
                val device = try {
                    a.getRemoteDevice(deviceId)
                } catch (_: IllegalArgumentException) {
                    return@withBluetoothReady onFail("Invalid Bluetooth device id: $deviceId")
                }
                connectDevice(device, try { device.name } catch (_: SecurityException) { null }, timeoutMs, onOk, onFail)
            } else {
                val (acceptAll, filters) = BlePlan.parseFilters(args)
                val scanner = a.bluetoothLeScanner ?: return@withBluetoothReady onFail("Bluetooth is off")
                stopScan()
                var done = false
                val cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        if (activeScan !== this || done) return
                        val name = scanName(result)
                        val services = scanServices(result)
                        if (!BlePlan.matchesFilters(name, services, acceptAll, filters)) return
                        done = true
                        stopScan()
                        connectDevice(result.device, name, timeoutMs, onOk, onFail)
                    }

                    override fun onScanFailed(errorCode: Int) {
                        if (activeScan !== this || done) return
                        done = true
                        stopScan()
                        onFail("Bluetooth scan failed ($errorCode)")
                    }
                }
                activeScan = cb
                val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
                scanner.startScan(null, settings, cb)
                val timeoutTask = Runnable {
                    if (activeScan === cb && !done) {
                        done = true
                        stopScan()
                        onFail("No matching Bluetooth device found")
                    }
                }
                scanTimeout = timeoutTask
                handler.postDelayed(timeoutTask, timeoutMs)
            }
        }, onFail)
    }

    @SuppressLint("MissingPermission")
    private fun connectDevice(
        device: BluetoothDevice,
        hintName: String?,
        timeoutMs: Long,
        onOk: (JSONObject) -> Unit,
        onFail: (String) -> Unit,
    ) {
        val id = device.address
        sessions.remove(id)?.close(notify = false)
        val session = GattSession(id, hintName, timeoutMs, onOk, onFail)
        sessions[id] = session
        lastDeviceId = id
        session.connect(device)
    }

    private fun resolveSession(args: JSONObject): GattSession {
        val id = args.optString("deviceId", "").ifBlank { lastDeviceId }
            ?: throw IllegalStateException("No BLE device is open")
        return sessions[id] ?: throw IllegalStateException("BLE device is not open: $id")
    }

    fun write(args: JSONObject, onOk: (Boolean) -> Unit, onFail: (String) -> Unit) {
        val session = resolveSession(args)
        val service = BlePlan.parseUuid(args.optString("service", ""))
        val characteristic = BlePlan.parseUuid(args.optString("characteristic", ""))
        val data = BlePlan.bytes(args.optJSONArray("data"))
        val withResponse = args.optBoolean("withResponse", true)
        session.write(service, characteristic, data, withResponse, onOk, onFail)
    }

    fun read(args: JSONObject, onOk: (JSONObject) -> Unit, onFail: (String) -> Unit) {
        val session = resolveSession(args)
        val service = BlePlan.parseUuid(args.optString("service", ""))
        val characteristic = BlePlan.parseUuid(args.optString("characteristic", ""))
        session.read(service, characteristic, onOk, onFail)
    }

    fun subscribe(args: JSONObject, enable: Boolean, onOk: (Boolean) -> Unit, onFail: (String) -> Unit) {
        val session = resolveSession(args)
        val service = BlePlan.parseUuid(args.optString("service", ""))
        val characteristic = BlePlan.parseUuid(args.optString("characteristic", ""))
        session.subscribe(service, characteristic, enable, onOk, onFail)
    }

    fun close(deviceId: String? = null, notify: Boolean = true): Boolean {
        if (deviceId != null) {
            val s = sessions.remove(deviceId) ?: return false
            if (lastDeviceId == deviceId) lastDeviceId = sessions.keys.lastOrNull()
            s.close(notify)
            return true
        }
        val had = sessions.isNotEmpty()
        val all = sessions.values.toList()
        sessions.clear()
        lastDeviceId = null
        for (s in all) s.close(notify)
        return had
    }

    fun destroy() {
        stopScan()
        close(deviceId = null, notify = false)
    }

    @SuppressLint("MissingPermission")
    private fun scanName(result: ScanResult): String? =
        result.scanRecord?.deviceName ?: try { result.device.name } catch (_: SecurityException) { null }

    private fun scanServices(result: ScanResult): List<String> =
        result.scanRecord?.serviceUuids?.map { it.uuid.toString().lowercase() } ?: emptyList()

    private inner class GattSession(
        val deviceId: String,
        private var deviceName: String?,
        private val connectTimeoutMs: Long,
        onOpenOk: (JSONObject) -> Unit,
        onOpenFail: (String) -> Unit,
    ) {
        private var gatt: BluetoothGatt? = null
        private var openOk: ((JSONObject) -> Unit)? = onOpenOk
        private var openFail: ((String) -> Unit)? = onOpenFail
        private var connectTimer: Runnable? = null
        private var closed = false
        private var ready = false

        private val queue = BleOpQueue(
            schedule = { delayMs, runnable ->
                handler.postDelayed(runnable, delayMs)
                ({ handler.removeCallbacks(runnable) })
            }
        )

        private val callback = object : BluetoothGattCallback() {
            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                handler.post {
                    if (closed || gatt !== g) return@post
                    if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                        if (!g.discoverServices()) failOpen("Failed to discover GATT services")
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                        if (!ready) {
                            failOpen("Bluetooth connection failed (status $status)")
                        } else {
                            sessions.remove(deviceId)
                            if (lastDeviceId == deviceId) lastDeviceId = sessions.keys.lastOrNull()
                            close(notify = true)
                        }
                    }
                }
            }

            @SuppressLint("MissingPermission")
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                handler.post {
                    if (closed || gatt !== g) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        failOpen("GATT service discovery failed (status $status)")
                        return@post
                    }
                    ready = true
                    cancelConnectTimer()
                    val name = deviceName ?: try { g.device.name } catch (_: SecurityException) { null }
                    deviceName = name
                    recordGrantedDevice(deviceId, name)
                    val ok = openOk
                    openOk = null
                    openFail = null
                    ok?.invoke(describe(g, name))
                }
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
                handler.post {
                    if (closed || gatt !== g) return@post
                    if (status == BluetoothGatt.GATT_SUCCESS) queue.complete(true)
                    else queue.fail("GATT write failed (status $status)")
                }
            }

            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
                if (Build.VERSION.SDK_INT >= 33) return
                onReadDone(g, ch.value ?: ByteArray(0), status)
            }

            override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                onReadDone(g, value, status)
            }

            private fun onReadDone(g: BluetoothGatt, value: ByteArray, status: Int) {
                val copy = value.copyOf()
                handler.post {
                    if (closed || gatt !== g) return@post
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        queue.complete(JSONObject().put("data", BlePlan.toJsonArray(copy)))
                    } else {
                        queue.fail("GATT read failed (status $status)")
                    }
                }
            }

            override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                handler.post {
                    if (closed || gatt !== g) return@post
                    if (status == BluetoothGatt.GATT_SUCCESS) queue.complete(true)
                    else queue.fail("GATT descriptor write failed (status $status)")
                }
            }

            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT >= 33) return
                onNotify(g, ch, ch.value ?: ByteArray(0))
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
                onNotify(g, ch, value)
            }

            private fun onNotify(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
                val copy = value.copyOf()
                val serviceUuid = ch.service.uuid.toString().lowercase()
                val charUuid = ch.uuid.toString().lowercase()
                handler.post {
                    if (closed || gatt !== g) return@post
                    emit(
                        "ble",
                        JSONObject()
                            .put("deviceId", deviceId)
                            .put("service", serviceUuid)
                            .put("characteristic", charUuid)
                            .put("data", BlePlan.toJsonArray(copy))
                    )
                }
            }
        }

        @SuppressLint("MissingPermission")
        fun connect(device: BluetoothDevice) {
            val timer = Runnable { if (!ready && !closed) failOpen("Bluetooth connection timed out") }
            connectTimer = timer
            handler.postDelayed(timer, connectTimeoutMs)
            gatt = device.connectGatt(activity, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) failOpen("Could not connect to Bluetooth device")
        }

        @SuppressLint("MissingPermission")
        fun write(
            serviceUuid: UUID,
            charUuid: UUID,
            data: ByteArray,
            withResponse: Boolean,
            onOk: (Boolean) -> Unit,
            onFail: (String) -> Unit,
        ) {
            val g = requireReadyGatt(onFail) ?: return
            val ch = findCharacteristic(g, serviceUuid, charUuid, onFail) ?: return
            val writeType = if (withResponse) {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }
            queue.enqueue(
                start = {
                    if (Build.VERSION.SDK_INT >= 33) {
                        g.writeCharacteristic(ch, data, writeType) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        ch.writeType = writeType
                        @Suppress("DEPRECATION")
                        ch.value = data
                        @Suppress("DEPRECATION")
                        g.writeCharacteristic(ch)
                    }
                },
                onOk = { onOk(true) },
                onFail = onFail,
            )
        }

        @SuppressLint("MissingPermission")
        fun read(
            serviceUuid: UUID,
            charUuid: UUID,
            onOk: (JSONObject) -> Unit,
            onFail: (String) -> Unit,
        ) {
            val g = requireReadyGatt(onFail) ?: return
            val ch = findCharacteristic(g, serviceUuid, charUuid, onFail) ?: return
            queue.enqueue(
                start = { g.readCharacteristic(ch) },
                onOk = { onOk(it as JSONObject) },
                onFail = onFail,
            )
        }

        @SuppressLint("MissingPermission")
        fun subscribe(
            serviceUuid: UUID,
            charUuid: UUID,
            enable: Boolean,
            onOk: (Boolean) -> Unit,
            onFail: (String) -> Unit,
        ) {
            val g = requireReadyGatt(onFail) ?: return
            val ch = findCharacteristic(g, serviceUuid, charUuid, onFail) ?: return
            val props = ch.properties
            val cccdValue = when {
                !enable -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                props and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 -> BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                props and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                else -> return onFail("Characteristic does not support notifications or indications")
            }
            queue.enqueue(
                start = {
                    if (!g.setCharacteristicNotification(ch, enable)) return@enqueue false
                    val cccd = ch.getDescriptor(CCCD_UUID)
                    if (cccd == null) {
                        queue.complete(true)
                        return@enqueue true
                    }
                    if (Build.VERSION.SDK_INT >= 33) {
                        g.writeDescriptor(cccd, cccdValue) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = cccdValue
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(cccd)
                    }
                },
                onOk = { onOk(true) },
                onFail = onFail,
            )
        }

        private fun requireReadyGatt(onFail: (String) -> Unit): BluetoothGatt? {
            if (closed || !ready) {
                onFail("BLE device is not connected")
                return null
            }
            return gatt ?: run {
                onFail("BLE device is not connected")
                null
            }
        }

        private fun findCharacteristic(
            g: BluetoothGatt,
            serviceUuid: UUID,
            charUuid: UUID,
            onFail: (String) -> Unit,
        ): BluetoothGattCharacteristic? {
            val svc = g.getService(serviceUuid) ?: run {
                onFail("Service not found: $serviceUuid")
                return null
            }
            return svc.getCharacteristic(charUuid) ?: run {
                onFail("Characteristic not found: $charUuid")
                return null
            }
        }

        private fun describe(g: BluetoothGatt, name: String?): JSONObject {
            val services = JSONArray()
            for (svc in g.services) {
                val chars = JSONArray()
                for (ch in svc.characteristics) {
                    chars.put(
                        JSONObject()
                            .put("uuid", ch.uuid.toString().lowercase())
                            .put("properties", BlePlan.propertiesJson(ch.properties))
                    )
                }
                services.put(
                    JSONObject()
                        .put("uuid", svc.uuid.toString().lowercase())
                        .put("characteristics", chars)
                )
            }
            return JSONObject()
                .put("id", deviceId)
                .put("name", name ?: JSONObject.NULL)
                .put("services", services)
        }

        private fun failOpen(message: String) {
            sessions.remove(deviceId)
            if (lastDeviceId == deviceId) lastDeviceId = sessions.keys.lastOrNull()
            val fail = openFail
            openOk = null
            openFail = null
            close(notify = false)
            fail?.invoke(message)
        }

        private fun cancelConnectTimer() {
            connectTimer?.let { handler.removeCallbacks(it) }
            connectTimer = null
        }

        @SuppressLint("MissingPermission")
        fun close(notify: Boolean) {
            if (closed) return
            closed = true
            val wasReady = ready
            ready = false
            cancelConnectTimer()
            val fail = openFail
            openOk = null
            openFail = null
            queue.failAll("Disconnected")
            try { gatt?.disconnect() } catch (_: Exception) {}
            try { gatt?.close() } catch (_: Exception) {}
            gatt = null
            fail?.invoke("Cancelled")
            if (wasReady && notify) emit("bleClose", JSONObject().put("deviceId", deviceId))
        }
    }
}
