package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/** Pure logic for kiosk.ble (no Android calls, so it is unit-tested). */
object BlePlan {
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
    const val MAX_WRITE = 4096
    const val DEFAULT_OP_TIMEOUT_MS = 10_000L
    const val MAX_GRANTED_DEVICES = 64

    // Standard Bluetooth GATT characteristic property bitmasks (match BluetoothGattCharacteristic.PROPERTY_*).
    const val PROP_BROADCAST = 0x01
    const val PROP_READ = 0x02
    const val PROP_WRITE_NO_RESPONSE = 0x04
    const val PROP_WRITE = 0x08
    const val PROP_NOTIFY = 0x10
    const val PROP_INDICATE = 0x20
    const val PROP_SIGNED_WRITE = 0x40
    const val PROP_EXTENDED_PROPS = 0x80

    private val FULL_UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val SHORT_UUID = Regex("^[0-9a-f]{4}$|^[0-9a-f]{8}$")

    /** Normalizes a 16-bit, 32-bit, or 128-bit UUID string to lowercase canonical 128-bit form. */
    fun canonicalUuid(raw: String): String {
        val s = raw.trim().lowercase(Locale.US).removePrefix("0x")
        return when {
            FULL_UUID.matches(s) -> s
            SHORT_UUID.matches(s) -> "${s.padStart(8, '0')}-0000-1000-8000-00805f9b34fb"
            else -> throw IllegalArgumentException("Invalid Bluetooth UUID: $raw")
        }
    }

    fun parseUuid(raw: String): UUID = UUID.fromString(canonicalUuid(raw))

    /** Validates a JSON array of 0-255 integers into a ByteArray. */
    fun bytes(data: JSONArray?): ByteArray {
        if (data == null) throw IllegalArgumentException("data is required")
        if (data.length() > MAX_WRITE) throw IllegalArgumentException("data is longer than $MAX_WRITE bytes")
        return ByteArray(data.length()) { i ->
            val v = data.opt(i) as? Number ?: throw IllegalArgumentException("data must be numbers 0-255")
            val n = v.toDouble()
            if (n < 0 || n > 255 || n != Math.floor(n)) throw IllegalArgumentException("data must be numbers 0-255")
            n.toInt().toByte()
        }
    }

    fun toJsonArray(bytes: ByteArray): JSONArray = JSONArray().apply {
        for (b in bytes) put(b.toInt() and 0xFF)
    }

    fun propertiesJson(props: Int): JSONObject = JSONObject()
        .put("broadcast", props and PROP_BROADCAST != 0)
        .put("read", props and PROP_READ != 0)
        .put("writeWithoutResponse", props and PROP_WRITE_NO_RESPONSE != 0)
        .put("write", props and PROP_WRITE != 0)
        .put("notify", props and PROP_NOTIFY != 0)
        .put("indicate", props and PROP_INDICATE != 0)
        .put("authenticatedSignedWrites", props and PROP_SIGNED_WRITE != 0)
        .put("reliableWrite", false)
        .put("writableAuxiliaries", props and PROP_EXTENDED_PROPS != 0)

    data class Filter(
        val name: String? = null,
        val namePrefix: String? = null,
        val services: List<String> = emptyList(),
    )

    /**
     * Parses either Web Bluetooth style ({filters: [{name, namePrefix, services}], acceptAllDevices})
     * or shorthand ({name, namePrefix, services}).
     */
    fun parseFilters(args: JSONObject): Pair<Boolean, List<Filter>> {
        if (args.has("filters")) {
            val filtersArr = args.optJSONArray("filters") ?: return Pair(false, emptyList())
            val out = ArrayList<Filter>(filtersArr.length())
            for (i in 0 until filtersArr.length()) {
                val f = filtersArr.optJSONObject(i) ?: continue
                out += parseOneFilter(f)
            }
            return Pair(false, out)
        }
        val single = parseOneFilter(args)
        val hasSingle = single.name != null || single.namePrefix != null || single.services.isNotEmpty()
        if (hasSingle) return Pair(false, listOf(single))
        if (args.has("acceptAllDevices")) return Pair(args.optBoolean("acceptAllDevices", false), emptyList())
        return Pair(true, emptyList())
    }

    private fun parseOneFilter(obj: JSONObject): Filter {
        val name = obj.optString("name", "").ifEmpty { null }
        val prefix = obj.optString("namePrefix", "").ifEmpty { null }
        val servicesArr = obj.optJSONArray("services")
        val services = if (servicesArr != null) {
            (0 until servicesArr.length()).mapNotNull { i ->
                servicesArr.optString(i, "").takeIf { it.isNotBlank() }?.let { canonicalUuid(it) }
            }
        } else emptyList()
        return Filter(name = name, namePrefix = prefix, services = services)
    }

    /** True if a scanned device satisfies acceptAll or at least one filter (AND within a filter, OR across filters). */
    fun matchesFilters(
        deviceName: String?,
        advertisedServices: Collection<String>,
        acceptAll: Boolean,
        filters: List<Filter>,
    ): Boolean {
        if (acceptAll) return true
        if (filters.isEmpty()) return false
        val adv = advertisedServices.mapTo(HashSet()) { it.lowercase(Locale.US) }
        return filters.any { f ->
            (f.name == null || deviceName == f.name) &&
                (f.namePrefix == null || (deviceName != null && deviceName.startsWith(f.namePrefix))) &&
                f.services.all { it in adv }
        }
    }

    data class GrantedDevice(val id: String, val name: String?)

    fun decodeGrantedDevices(raw: String?): List<GrantedDevice> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id", "").ifBlank { return@mapNotNull null }
                val name = if (o.isNull("name")) null else o.optString("name", "").ifBlank { null }
                GrantedDevice(id, name)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun encodeGrantedDevices(list: List<GrantedDevice>): String = JSONArray().apply {
        for (d in list.take(MAX_GRANTED_DEVICES)) {
            put(JSONObject().put("id", d.id).put("name", d.name ?: JSONObject.NULL))
        }
    }.toString()

    /** Inserts or updates a granted device at the front of the list (most-recently-used first). */
    fun upsertGrantedDevice(existing: List<GrantedDevice>, id: String, name: String?): List<GrantedDevice> {
        val prev = existing.firstOrNull { it.id == id }
        val resolvedName = name?.takeIf { it.isNotBlank() } ?: prev?.name
        val rest = existing.filter { it.id != id }
        return (listOf(GrantedDevice(id, resolvedName)) + rest).take(MAX_GRANTED_DEVICES)
    }
}

/**
 * Serializes asynchronous GATT operations for a single connection: runs strictly one at a time,
 * enforces a per-op timeout, and fails everything cleanly on disconnect. Main thread only.
 */
class BleOpQueue(
    private val schedule: (delayMs: Long, action: Runnable) -> (() -> Unit),
    private val defaultTimeoutMs: Long = BlePlan.DEFAULT_OP_TIMEOUT_MS,
) {
    private class Entry(
        val timeoutMs: Long,
        val start: () -> Boolean,
        val onOk: (Any?) -> Unit,
        val onFail: (String) -> Unit,
    )

    private val pending = ArrayDeque<Entry>()
    private var active: Entry? = null
    private var cancelTimeout: (() -> Unit)? = null

    val isBusy: Boolean get() = active != null
    val size: Int get() = pending.size + if (active != null) 1 else 0

    fun enqueue(
        timeoutMs: Long = defaultTimeoutMs,
        start: () -> Boolean,
        onOk: (Any?) -> Unit,
        onFail: (String) -> Unit,
    ) {
        pending.addLast(Entry(timeoutMs, start, onOk, onFail))
        if (active == null) pump()
    }

    fun complete(result: Any? = true) {
        val cur = active ?: return
        clearActive()
        cur.onOk(result)
        pump()
    }

    fun fail(error: String) {
        val cur = active ?: return
        clearActive()
        cur.onFail(error)
        pump()
    }

    fun failAll(error: String) {
        val cur = active
        clearActive()
        val rest = pending.toList()
        pending.clear()
        cur?.onFail?.invoke(error)
        for (e in rest) e.onFail(error)
    }

    private fun clearActive() {
        cancelTimeout?.invoke()
        cancelTimeout = null
        active = null
    }

    private fun pump() {
        while (active == null && pending.isNotEmpty()) {
            val next = pending.removeFirst()
            active = next
            val started = try {
                next.start()
            } catch (e: Exception) {
                clearActive()
                next.onFail(e.message ?: "GATT operation failed")
                continue
            }
            if (!started) {
                clearActive()
                next.onFail("GATT operation could not start")
                continue
            }
            // Note: start() may have completed synchronously (e.g., no CCCD to write).
            if (active === next) {
                cancelTimeout = schedule(next.timeoutMs, Runnable {
                    if (active === next) fail("GATT operation timed out")
                })
            }
        }
    }
}
