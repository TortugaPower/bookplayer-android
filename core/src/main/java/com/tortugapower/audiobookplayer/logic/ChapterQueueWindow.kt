package com.tortugapower.audiobookplayer.logic

/**
 * Which chapters the media session lists in chapter context (BookTimelinePlayer's per-chapter playlist, which
 * Android Auto shows as its queue). A book lists all its chapters up to [SIZE]; a longer one lists the [RADIUS]
 * chapters on each side of the current one. Every listed chapter is a playlist entry the session rebuilds and
 * hands to each controller, so listing all of them cost ~2.8 KB of heap per chapter: a book with tens of
 * thousands (a damaged chapter track) filled the heap within seconds of every launch (ANDROID-BOOKPLAYER-3T).
 *
 * The window only moves when the current chapter comes within [EDGE_MARGIN] of an edge it can move past, then
 * re-centers: moving it replaces the session's playlist, which shouldn't happen on every chapter change.
 *
 * An entry's position in the list is no longer its chapter number, so each entry carries its chapter in its
 * metadata extras ([EXTRA_CHAPTER_INDEX]); the app's controller reads it from the current entry, and seeks by
 * whole-book position, never by index. Only other controllers' picks (Android Auto's queue) seek by index; one
 * that can't be told apart from a pick in the previous window is ignored ([startForSeek]).
 */
object ChapterQueueWindow {
    const val RADIUS = 200
    const val EDGE_MARGIN = 50
    const val SIZE = RADIUS * 2 + 1

    /** The chapter an entry of the per-chapter playlist stands for, in its MediaMetadata extras */
    const val EXTRA_CHAPTER_INDEX = "com.tortugapower.audiobookplayer.chapterIndex"

    /**
     * The first chapter to list while [current] of [chapterCount] plays. [previousStart] (the window listed
     * now, null for none) is kept while [current] stays clear of the edges it could move past.
     */
    fun startFor(chapterCount: Int, current: Int, previousStart: Int?): Int {
        if (chapterCount <= SIZE) return 0
        val maxStart = chapterCount - SIZE
        val chapter = current.coerceIn(0, chapterCount - 1)
        if (previousStart != null && previousStart in 0..maxStart) {
            val end = previousStart + SIZE - 1
            val clearOfStart = previousStart == 0 || chapter >= previousStart + EDGE_MARGIN
            val clearOfEnd = end == chapterCount - 1 || chapter <= end - EDGE_MARGIN
            if (chapter in previousStart..end && clearOfStart && clearOfEnd) return previousStart
        }
        return (chapter - RADIUS).coerceIn(0, maxStart)
    }

    /** How many chapters the window lists */
    fun sizeFor(chapterCount: Int): Int = chapterCount.coerceIn(0, SIZE)

    /**
     * How long after the window moves another controller's pick by playlist index is ambiguous: a controller in
     * another process (Android Auto's queue) may still show the previous window, or already the new one, and an
     * index means a different chapter in each (media3 uses the index as the queue item's id).
     */
    const val MOVED_GRACE_MS = 1_000L

    /**
     * The window start a seek's playlist index counts from, or null when it can't be told: a pick of another
     * entry arriving within [MOVED_GRACE_MS] of a move, which the session then ignores rather than land on a
     * chapter nobody picked (the driver picks again). A seek within the current entry (the scrubber, a relative
     * seek) is the session's own current entry, so always the current window.
     */
    fun startForSeek(currentStart: Int, msSinceMove: Long, moved: Boolean, withinCurrentEntry: Boolean): Int? =
        if (!withinCurrentEntry && moved && msSinceMove in 0 until MOVED_GRACE_MS) null else currentStart
}
