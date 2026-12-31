package org.ed22.kiosk

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BlePlanTest {
    @Test
    fun canonicalUuidExpandsShortAndNormalizesCase() {
        assertEquals("0000180f-0000-1000-8000-00805f9b34fb", BlePlan.canonicalUuid("180F"))
        assertEquals("0000180f-0000-1000-8000-00805f9b34fb", BlePlan.canonicalUuid("0x180f"))
        assertEquals("00002902-0000-1000-8000-00805f9b34fb", BlePlan.canonicalUuid("00002902"))
        assertEquals(
            "3d0869ef-e8a4-4088-9459-5454e16820ac",
            BlePlan.canonicalUuid("3D0869EF-E8A4-4088-9459-5454E16820AC"),
        )
        assertThrows(IllegalArgumentException::class.java) { BlePlan.canonicalUuid("not-a-uuid") }
    }

    @Test
    fun bytesValidatesRangeAndRoundTrips() {
        val raw = BlePlan.bytes(JSONArray(listOf(0, 65, 255)))
        assertArrayEquals(byteArrayOf(0, 65, -1), raw)
        assertEquals(listOf(0, 65, 255), (0 until 3).map { BlePlan.toJsonArray(raw).getInt(it) })
        assertEquals(0, BlePlan.bytes(JSONArray()).size)
        assertThrows(IllegalArgumentException::class.java) { BlePlan.bytes(null) }
        assertThrows(IllegalArgumentException::class.java) { BlePlan.bytes(JSONArray(listOf(-1))) }
        assertThrows(IllegalArgumentException::class.java) { BlePlan.bytes(JSONArray(listOf(256))) }
        assertThrows(IllegalArgumentException::class.java) { BlePlan.bytes(JSONArray(listOf(1.5))) }
        assertThrows(IllegalArgumentException::class.java) { BlePlan.bytes(JSONArray(listOf("x"))) }
    }

    @Test
    fun propertiesJsonMapsStandardBits() {
        val p = BlePlan.propertiesJson(BlePlan.PROP_READ or BlePlan.PROP_WRITE_NO_RESPONSE or BlePlan.PROP_NOTIFY)
        assertTrue(p.getBoolean("read"))
        assertTrue(p.getBoolean("writeWithoutResponse"))
        assertTrue(p.getBoolean("notify"))
        assertFalse(p.getBoolean("write"))
        assertFalse(p.getBoolean("indicate"))
    }

    @Test
    fun filterParsingAndMatching() {
        val neo = "3d0869ef-e8a4-4088-9459-5454e16820ac"
        val nus = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"

        // Shorthand open({namePrefix, services})
        val (all1, f1) = BlePlan.parseFilters(
            JSONObject().put("namePrefix", "Square Off").put("services", JSONArray(listOf(neo)))
        )
        assertFalse(all1)
        assertTrue(BlePlan.matchesFilters("Square Off NEO", listOf(neo, nus), all1, f1))
        assertFalse(BlePlan.matchesFilters("Square Off NEO", listOf(nus), all1, f1))
        assertFalse(BlePlan.matchesFilters("Other Board", listOf(neo), all1, f1))

        // Web Bluetooth filters[] (OR across filters, AND within each filter)
        val (all2, f2) = BlePlan.parseFilters(
            JSONObject().put(
                "filters",
                JSONArray()
                    .put(JSONObject().put("namePrefix", "Square Off"))
                    .put(JSONObject().put("services", JSONArray(listOf("180f"))))
            )
        )
        assertFalse(all2)
        assertTrue(BlePlan.matchesFilters("Square Off Grand", emptyList(), all2, f2))
        assertTrue(BlePlan.matchesFilters("Sensor", listOf("0000180f-0000-1000-8000-00805f9b34fb"), all2, f2))
        assertFalse(BlePlan.matchesFilters("Sensor", emptyList(), all2, f2))

        // acceptAllDevices
        val (all3, f3) = BlePlan.parseFilters(JSONObject().put("acceptAllDevices", true))
        assertTrue(all3)
        assertTrue(BlePlan.matchesFilters(null, emptyList(), all3, f3))
    }

    @Test
    fun grantedDevicesUpsertAndRoundTrip() {
        var list = BlePlan.decodeGrantedDevices(null)
        assertTrue(list.isEmpty())
        list = BlePlan.upsertGrantedDevice(list, "AA:BB:CC:DD:EE:01", "Square Off")
        list = BlePlan.upsertGrantedDevice(list, "AA:BB:CC:DD:EE:02", null)
        list = BlePlan.upsertGrantedDevice(list, "AA:BB:CC:DD:EE:01", null) // moves to front, keeps name
        val roundTripped = BlePlan.decodeGrantedDevices(BlePlan.encodeGrantedDevices(list))
        assertEquals(2, roundTripped.size)
        assertEquals("AA:BB:CC:DD:EE:01", roundTripped[0].id)
        assertEquals("Square Off", roundTripped[0].name)
        assertEquals("AA:BB:CC:DD:EE:02", roundTripped[1].id)
        assertNull(roundTripped[1].name)
    }

    @Test
    fun opQueueSerializesOneAtATime() {
        val timers = ArrayList<Pair<Long, Runnable>>()
        val q = BleOpQueue(schedule = { delay, r ->
            val p = Pair(delay, r)
            timers += p
            ({ timers.remove(p); Unit })
        })
        val log = ArrayList<String>()

        q.enqueue(
            start = { log += "start1"; true },
            onOk = { log += "ok1:$it" },
            onFail = { log += "fail1:$it" },
        )
        q.enqueue(
            start = { log += "start2"; true },
            onOk = { log += "ok2:$it" },
            onFail = { log += "fail2:$it" },
        )

        assertEquals(listOf("start1"), log)
        assertTrue(q.isBusy)
        assertEquals(2, q.size)

        q.complete("A")
        assertEquals(listOf("start1", "ok1:A", "start2"), log)
        assertEquals(1, q.size)

        q.complete("B")
        assertEquals(listOf("start1", "ok1:A", "start2", "ok2:B"), log)
        assertFalse(q.isBusy)
        assertTrue(timers.isEmpty())
    }

    @Test
    fun opQueueTimeoutAndDisconnectFailAll() {
        val timers = ArrayList<Runnable>()
        val q = BleOpQueue(schedule = { _, r ->
            timers += r
            ({ timers.remove(r); Unit })
        })
        val log = ArrayList<String>()

        q.enqueue(
            timeoutMs = 500L,
            start = { log += "s1"; true },
            onOk = { log += "ok1" },
            onFail = { log += "f1:$it" },
        )
        q.enqueue(
            timeoutMs = 500L,
            start = { log += "s2"; true },
            onOk = { log += "ok2" },
            onFail = { log += "f2:$it" },
        )
        q.enqueue(
            timeoutMs = 500L,
            start = { log += "s3"; true },
            onOk = { log += "ok3" },
            onFail = { log += "f3:$it" },
        )

        // Trigger timeout on op 1 -> fails op 1 and starts op 2
        timers.first().run()
        assertEquals(listOf("s1", "f1:GATT operation timed out", "s2"), log)

        // Disconnect fails active op 2 and queued op 3
        q.failAll("Disconnected")
        assertEquals(
            listOf("s1", "f1:GATT operation timed out", "s2", "f2:Disconnected", "f3:Disconnected"),
            log,
        )
        assertFalse(q.isBusy)
        assertTrue(timers.isEmpty())
    }

    @Test
    fun opQueueHandlesStartFailureAndSyncComplete() {
        val q = BleOpQueue(schedule = { _, _ -> ({}) })
        val log = ArrayList<String>()

        q.enqueue(
            start = { log += "s1"; false },
            onOk = { log += "ok1" },
            onFail = { log += "f1:$it" },
        )
        q.enqueue(
            start = { log += "s2"; q.complete("sync"); true },
            onOk = { log += "ok2:$it" },
            onFail = { log += "f2:$it" },
        )
        assertEquals(listOf("s1", "f1:GATT operation could not start", "s2", "ok2:sync"), log)
        assertFalse(q.isBusy)
    }

    @Test
    fun featuresIncludesBle() {
        assertTrue("ble" in RemoteCommands.FEATURES)
    }
}
