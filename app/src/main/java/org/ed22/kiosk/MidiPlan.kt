package org.ed22.kiosk

import android.Manifest
import org.json.JSONArray
import java.util.UUID

/** Pure logic for kiosk.midi (no Android calls, so it is unit-tested). */
object MidiPlan {
    /** Standard Bluetooth LE MIDI service. */
    val BLE_MIDI_SERVICE: UUID = UUID.fromString("03b80e5a-ede8-4b33-a751-6ce34ec4c700")
    const val MAX_SEND = 4096
    const val MAX_SYSEX = 65_536

    /** [match] is a case-insensitive regex (or plain text if it is not a valid regex); blank matches every device. */
    fun matches(name: String?, match: String?): Boolean {
        if (match.isNullOrBlank()) return true
        if (name.isNullOrBlank()) return false
        return try {
            Regex(match, RegexOption.IGNORE_CASE).containsMatchIn(name)
        } catch (e: IllegalArgumentException) {
            name.contains(match, ignoreCase = true)
        }
    }

    /** First non-blank of the device's name, product and manufacturer. */
    fun name(vararg parts: String?): String? = parts.firstOrNull { !it.isNullOrBlank() }

    /** transport is 'usb', 'bluetooth' or 'any' (default); [type] is the device's transport. */
    fun allows(transport: String?, type: String): Boolean = when (transport.orEmpty().ifBlank { "any" }) {
        "any" -> true
        "usb", "bluetooth" -> transport == type
        else -> throw IllegalArgumentException("transport must be usb, bluetooth or any")
    }

    /** Runtime permissions a BLE scan + connect needs on this SDK. */
    fun bluetoothPermissions(sdk: Int): Array<String> =
        if (sdk >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    /** kiosk.midi.send data: an array of 0-255 integers. */
    fun bytes(data: JSONArray?): ByteArray {
        if (data == null || data.length() == 0) throw IllegalArgumentException("data is required")
        if (data.length() > MAX_SEND) throw IllegalArgumentException("data is longer than $MAX_SEND bytes")
        return ByteArray(data.length()) { i ->
            val v = data.opt(i) as? Number ?: throw IllegalArgumentException("data must be numbers 0-255")
            val n = v.toDouble()
            if (n < 0 || n > 255 || n != Math.floor(n)) throw IllegalArgumentException("data must be numbers 0-255")
            n.toInt().toByte()
        }
    }

    /** Number of data bytes after a status byte. */
    fun dataLength(status: Int): Int = when {
        status >= 0xF8 || status == 0xF6 || status == 0xF7 -> 0
        status == 0xF1 || status == 0xF3 || status and 0xE0 == 0xC0 -> 1
        else -> 2
    }
}

/**
 * Splits a MIDI byte stream (MidiReceiver.onSend chunks) into complete messages: running status, SysEx split across
 * chunks, and real-time bytes in the middle of other messages. Not thread-safe; feed it from one thread at a time.
 */
class MidiFramer(private val onMessage: (ByteArray) -> Unit) {
    private var running = 0
    private val msg = ArrayList<Byte>(3)
    private var sysex: java.io.ByteArrayOutputStream? = null

    fun feed(data: ByteArray, offset: Int = 0, count: Int = data.size) {
        for (i in offset until offset + count) byte(data[i].toInt() and 0xFF)
    }

    private fun byte(b: Int) {
        val sx = sysex
        when {
            b >= 0xF8 -> onMessage(byteArrayOf(b.toByte()))
            b == 0xF0 -> { sysex = java.io.ByteArrayOutputStream().apply { write(b) }; msg.clear(); running = 0 }
            b == 0xF7 -> { if (sx != null) { sx.write(b); onMessage(sx.toByteArray()) }; sysex = null }
            sx != null && b < 0x80 -> if (sx.size() < MidiPlan.MAX_SYSEX) sx.write(b) else sysex = null
            b >= 0x80 -> {
                sysex = null
                msg.clear()
                msg += b.toByte()
                running = if (b < 0xF0) b else 0
                if (MidiPlan.dataLength(b) == 0) { onMessage(msg.toByteArray()); msg.clear() }
            }
            else -> {
                if (msg.isEmpty()) {
                    if (running == 0) return // stray data byte
                    msg += running.toByte()
                }
                msg += b.toByte()
                if (msg.size == MidiPlan.dataLength(msg[0].toInt() and 0xFF) + 1) { onMessage(msg.toByteArray()); msg.clear() }
            }
        }
    }
}
