package com.tortugapower.audiobookplayer.logic

import com.tortugapower.audiobookplayer.logic.ChapterQueueWindow.EDGE_MARGIN
import com.tortugapower.audiobookplayer.logic.ChapterQueueWindow.RADIUS
import com.tortugapower.audiobookplayer.logic.ChapterQueueWindow.SIZE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterQueueWindowTest {

    @Test
    fun `a book that fits lists every chapter, wherever it plays`() {
        for (current in listOf(0, 200, SIZE - 1)) {
            assertEquals(0, ChapterQueueWindow.startFor(SIZE, current, previousStart = null))
        }
        assertEquals(SIZE, ChapterQueueWindow.sizeFor(SIZE))
        assertEquals(12, ChapterQueueWindow.sizeFor(12))
    }

    @Test
    fun `a long book lists the chapters around the current one`() {
        assertEquals(40_000 - RADIUS, ChapterQueueWindow.startFor(80_000, 40_000, previousStart = null))
        assertEquals(SIZE, ChapterQueueWindow.sizeFor(80_000))
    }

    @Test
    fun `the window stops at the book's first and last chapters`() {
        assertEquals(0, ChapterQueueWindow.startFor(80_000, 10, previousStart = null))
        assertEquals(80_000 - SIZE, ChapterQueueWindow.startFor(80_000, 79_990, previousStart = null))
    }

    @Test
    fun `the window stays put while the current chapter is clear of its edges`() {
        val start = 1_000
        assertEquals(start, ChapterQueueWindow.startFor(80_000, start + EDGE_MARGIN, start))
        assertEquals(start, ChapterQueueWindow.startFor(80_000, start + SIZE - 1 - EDGE_MARGIN, start))
    }

    @Test
    fun `the window re-centers once the current chapter nears an edge`() {
        val start = 1_000
        val nearEnd = start + SIZE - EDGE_MARGIN
        assertEquals(nearEnd - RADIUS, ChapterQueueWindow.startFor(80_000, nearEnd, start))
        val nearStart = start + EDGE_MARGIN - 1
        assertEquals(nearStart - RADIUS, ChapterQueueWindow.startFor(80_000, nearStart, start))
    }

    @Test
    fun `at the book's first and last chapters, there's no edge to move past`() {
        assertEquals(0, ChapterQueueWindow.startFor(80_000, 3, previousStart = 0))
        val last = 80_000 - SIZE
        assertEquals(last, ChapterQueueWindow.startFor(80_000, 79_999, previousStart = last))
    }

    @Test
    fun `a jump outside the window re-centers on it`() {
        assertEquals(60_000 - RADIUS, ChapterQueueWindow.startFor(80_000, 60_000, previousStart = 1_000))
    }

    @Test
    fun `playing through a long book, the current chapter is always listed, clear of a movable edge`() {
        var start: Int? = null
        for (current in 0 until 5_000) {
            val s = ChapterQueueWindow.startFor(5_000, current, start)
            assertTrue(current in s until s + SIZE)
            start = s
        }
    }

    @Test
    fun `a pick from a controller's playlist just after the window moved counts from the previous window`() {
        assertEquals(1_000, ChapterQueueWindow.startForSeek(currentStart = 1_150, previousStart = 1_000, msSinceMove = 300, withinCurrentEntry = false))
    }

    @Test
    fun `once the grace is over, a pick counts from the current window`() {
        val start = ChapterQueueWindow.startForSeek(
            currentStart = 1_150, previousStart = 1_000, msSinceMove = ChapterQueueWindow.MOVED_GRACE_MS, withinCurrentEntry = false,
        )
        assertEquals(1_150, start)
    }

    @Test
    fun `a seek within the current entry always counts from the current window`() {
        assertEquals(1_150, ChapterQueueWindow.startForSeek(currentStart = 1_150, previousStart = 1_000, msSinceMove = 300, withinCurrentEntry = true))
    }

    @Test
    fun `with no move, a pick counts from the current window`() {
        assertEquals(0, ChapterQueueWindow.startForSeek(currentStart = 0, previousStart = null, msSinceMove = 300, withinCurrentEntry = false))
    }
}
