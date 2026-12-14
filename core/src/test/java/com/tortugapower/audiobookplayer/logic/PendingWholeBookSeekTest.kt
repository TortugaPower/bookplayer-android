package com.tortugapower.audiobookplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingWholeBookSeekTest {

    private val book = Any()
    private val otherBook = Any()

    @Test
    fun `nothing sent, nothing pending`() {
        val pending = PendingWholeBookSeek()
        assertNull(pending.positionFor(book))
        assertFalse(pending.isPendingFor(book))
    }

    @Test
    fun `a seek sent stands in for the position until it comes back`() {
        val pending = PendingWholeBookSeek()
        pending.sent(book, 60_000)
        assertEquals(60_000L, pending.positionFor(book))
        pending.back()
        assertNull(pending.positionFor(book))
    }

    @Test
    fun `two seeks sent, the first back keeps the second's target`() {
        val pending = PendingWholeBookSeek()
        pending.sent(book, 60_000)
        pending.sent(book, 90_000)
        pending.back()
        assertEquals(90_000L, pending.positionFor(book))
        pending.back()
        assertNull(pending.positionFor(book))
    }

    @Test
    fun `a refused seek counts as back`() {
        val pending = PendingWholeBookSeek()
        pending.sent(book, 60_000)
        pending.back() // refused
        assertFalse(pending.isPendingFor(book))
    }

    @Test
    fun `another book reads its own position`() {
        val pending = PendingWholeBookSeek()
        pending.sent(book, 60_000)
        assertNull(pending.positionFor(otherBook))
        assertFalse(pending.isPendingFor(otherBook))
    }

    @Test
    fun `a seek sent in another book starts over`() {
        val pending = PendingWholeBookSeek()
        pending.sent(book, 60_000)
        pending.sent(book, 90_000)
        pending.sent(otherBook, 5_000)
        pending.back()
        assertNull(pending.positionFor(otherBook))
        assertNull(pending.positionFor(book))
    }

    @Test
    fun `a discontinuity with nothing pending changes nothing`() {
        val pending = PendingWholeBookSeek()
        pending.back()
        pending.sent(book, 60_000)
        assertEquals(60_000L, pending.positionFor(book))
    }

    @Test
    fun `clearing drops the target and every seek in flight`() {
        val pending = PendingWholeBookSeek()
        pending.sent(book, 60_000)
        pending.sent(book, 90_000)
        pending.clear()
        assertNull(pending.positionFor(book))
        pending.back()
        pending.sent(book, 30_000)
        assertTrue(pending.isPendingFor(book))
        pending.back()
        assertFalse(pending.isPendingFor(book))
    }
}
