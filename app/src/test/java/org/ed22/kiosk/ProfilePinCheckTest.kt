package org.ed22.kiosk

import org.ed22.kiosk.ProfilePinCheck.Read
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfilePinCheckTest {
    private class FakeSource(var uid: String? = "parent1", var read: Read = Read.Pin(2468L)) : ProfilePinCheck.Source {
        var reads = 0
        var readUid: String? = null
        override fun uid() = uid
        override fun read(uid: String): Read { reads++; readUid = uid; return read }
    }

    private class FakeAttempts : ProfilePinCheck.Attempts {
        var s = PinStore.Attempts(0, 0)
        var until = 0L
        override fun lockedForMs(now: Long) = (until - now).coerceAtLeast(0)
        override fun state() = s
        override fun save(state: PinStore.Attempts, lockedUntil: Long) { s = state; if (lockedUntil > 0) until = lockedUntil }
    }

    private val now = 1_000_000L
    private fun run(typed: String?, src: FakeSource = FakeSource(), a: FakeAttempts = FakeAttempts(), at: Long = now) = ProfilePinCheck.verify(typed, src, a, at)

    @Test fun rightAndWrong() {
        assertEquals("ok", run("2468").result)
        assertEquals("wrong", run("2469").result)
        assertEquals("wrong", run("0000").result)
        assertEquals("wrong", run("24680").result)
    }

    @Test fun readsTheKiosksOwnUidOnly() {
        val src = FakeSource(uid = "kioskParent")
        run("2468", src)
        assertEquals("kioskParent", src.readUid)
    }

    @Test fun storedPinFormats() {
        assertEquals("2468", ProfilePinCheck.storedPin(2468L))
        assertEquals("2468", ProfilePinCheck.storedPin(2468))
        assertEquals("2468", ProfilePinCheck.storedPin(2468.0))
        assertEquals("0123", ProfilePinCheck.storedPin(123L))       // /me saves a Number: the leading zero is lost
        assertEquals("0007", ProfilePinCheck.storedPin(7))
        assertEquals("2468", ProfilePinCheck.storedPin(" 2468 "))
        assertEquals("123456", ProfilePinCheck.storedPin("123456"))
        for (bad in listOf(null, "", "abc", "12", -5, 12.5, "12 34", true, listOf(1))) assertNull(bad.toString(), ProfilePinCheck.storedPin(bad))
        assertEquals("ok", run("0123", FakeSource(read = Read.Pin(123L))).result)   // typed with its zero
        assertEquals("wrong", run("123", FakeSource(read = Read.Pin(123L))).result)
        assertEquals("ok", run("2468", FakeSource(read = Read.Pin("2468"))).result)
    }

    @Test fun nothingToCheckAgainstIsNoPin() {
        assertEquals("no_pin", run("2468", FakeSource(uid = null)).result)                 // nobody signed in
        assertEquals("no_pin", run("2468", FakeSource(read = Read.None)).result)           // no doc / no pin / not readable
        assertEquals("no_pin", run("2468", FakeSource(read = Read.Pin(null))).result)
        assertEquals("no_pin", run("2468", FakeSource(read = Read.Pin("abcd"))).result)
        val src = FakeSource(uid = null); run("2468", src); assertEquals(0, src.reads)     // nothing is read without a session
    }

    @Test fun unreadableNowIsErrorNotFallback() {
        val a = FakeAttempts()
        assertEquals("error", run("2468", FakeSource(read = Read.Error), a).result)
        assertEquals(PinStore.Attempts(0, 0), a.s)                                          // no strike
    }

    @Test fun fiveWrongLockAndLockoutWinsOverTheRightPin() {
        val a = FakeAttempts(); val src = FakeSource()
        repeat(4) { assertEquals("wrong", run("1111", src, a).result) }
        val fifth = run("1111", src, a)
        assertEquals("locked", fifth.result); assertEquals(60_000L, fifth.lockedForMs)
        val reads = src.reads
        val during = run("2468", src, a, at = now + 10_000)                                 // right PIN while locked
        assertEquals("locked", during.result); assertEquals(50_000L, during.lockedForMs)
        assertEquals(reads, src.reads)                                                      // nothing read or compared while locked
        assertEquals("ok", run("2468", src, a, at = now + 61_000).result)                   // after the lockout, right PIN works and resets
        assertEquals(PinStore.Attempts(0, 0), a.s)
    }

    @Test fun lockoutGrows() {
        val a = FakeAttempts(); val src = FakeSource(); var t = now
        repeat(5) { run("1111", src, a, t) }
        t += 61_000
        repeat(4) { run("1111", src, a, t) }
        assertEquals(120_000L, run("1111", src, a, t).lockedForMs)                          // 2nd lockout = 2 min
    }

    @Test fun unusableInputIsWrongWithoutAStrike() {
        val a = FakeAttempts()
        for (t in listOf(null, "", "1".repeat(65))) assertEquals("wrong", run(t, FakeSource(), a).result)
        assertEquals(PinStore.Attempts(0, 0), a.s)
    }

    @Test fun neverEchoesThePin() {
        for (t in listOf("2468", "9999")) {
            val r = run(t)
            assertFalse(r.result.contains(t)); assertTrue(r.result in setOf("ok", "wrong"))
        }
    }
}
