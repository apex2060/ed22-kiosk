package org.ed22.kiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnreadBannerTest {
    @Test fun zeroOrNegativeHidesAndDropsSender() {
        assertEquals(UnreadBanner.empty, UnreadBanner.parse(0, "Mom"))
        assertEquals(UnreadBanner.empty, UnreadBanner.parse(-3, "Mom"))
        assertFalse(UnreadBanner.visible(UnreadBanner.empty))
        assertEquals("", UnreadBanner.label(UnreadBanner.empty))
    }

    @Test fun countIsCapped() {
        val s = UnreadBanner.parse(50_000, "Ada")
        assertEquals(UnreadBanner.MAX_COUNT, s.count)
        assertEquals("Ada", s.sender)
        assertTrue(UnreadBanner.visible(s))
    }

    @Test fun senderIsTrimmedCappedAndStripsControls() {
        assertEquals("Mom", UnreadBanner.parse(1, "  Mom  ").sender)
        assertEquals("A".repeat(UnreadBanner.MAX_SENDER_CHARS), UnreadBanner.parse(1, "A".repeat(80)).sender)
        assertEquals("Mom Dad", UnreadBanner.parse(1, "Mom\n\tDad").sender)
        assertNull(UnreadBanner.parse(1, "   ").sender)
        assertNull(UnreadBanner.parse(1, null).sender)
    }

    @Test fun labels() {
        assertEquals("1 new message", UnreadBanner.label(UnreadBanner.State(1, null)))
        assertEquals("Message from Mom", UnreadBanner.label(UnreadBanner.State(1, "Mom")))
        assertEquals("3 new messages", UnreadBanner.label(UnreadBanner.State(3, null)))
        assertEquals("3 new messages · Mom", UnreadBanner.label(UnreadBanner.State(3, "Mom")))
    }

    @Test fun labelNeverContainsABodyOnlyTheSender() {
        val s = UnreadBanner.parse(2, "Mom")
        assertFalse(UnreadBanner.label(s).contains("secret"))
        assertTrue(UnreadBanner.label(s).contains("Mom"))
    }

    @Test fun dismissHidesUntilANewMessageArrives() {
        val two = UnreadBanner.State(2, "Mom")
        assertTrue(UnreadBanner.shown(two, 0))
        // Child dismisses at 2: same count (repeat pushes on start) stays hidden.
        var mark = 2
        assertFalse(UnreadBanner.shown(two, mark))
        mark = UnreadBanner.nextDismissed(two, mark)
        assertFalse(UnreadBanner.shown(two, mark))
        // New message raises the count: shown again.
        val three = UnreadBanner.State(3, "Dad")
        mark = UnreadBanner.nextDismissed(three, mark)
        assertTrue(UnreadBanner.shown(three, mark))
    }

    @Test fun markReadLowersTheDismissMarkSoTheNextArrivalShows() {
        var mark = 3
        mark = UnreadBanner.nextDismissed(UnreadBanner.empty, mark)
        assertEquals(0, mark)
        val one = UnreadBanner.State(1, "Mom")
        mark = UnreadBanner.nextDismissed(one, mark)
        assertTrue(UnreadBanner.shown(one, mark))
    }

    @Test fun neverShownAtZero() {
        assertFalse(UnreadBanner.shown(UnreadBanner.empty, 0))
    }
}
