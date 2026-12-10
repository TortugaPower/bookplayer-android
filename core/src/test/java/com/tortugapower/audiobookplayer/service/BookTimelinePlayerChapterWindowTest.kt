package com.tortugapower.audiobookplayer.service

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.tortugapower.audiobookplayer.database.entities.ChapterEntity
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.logic.ChapterQueueWindow
import com.tortugapower.audiobookplayer.logic.PlayableItemBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * How [BookTimelinePlayer] lists a long book's chapters to the session ([ChapterQueueWindow]) and maps the
 * session's seeks back: a playlist index counts from the first chapter listed, and another controller's pick
 * right after the window moved is ignored. Robolectric's clock only moves when a test moves it.
 */
@RunWith(RobolectricTestRunner::class)
class BookTimelinePlayerChapterWindowTest {

    private val chapterCount = 1_000
    private val chapterMs = 10_000L

    /** One file of [chapterCount] chapters of [chapterMs] each, which seeks where it's told: the ExoPlayer stand-in */
    private inner class FakeFilePlayer(var positionMs: Long) : SimpleBasePlayer(Looper.getMainLooper()) {
        /** The playlist's window uid: ExoPlayer makes a new one every time its playlist is set */
        var playlistUid: Any = "file"

        override fun getState(): State = State.Builder()
            .setAvailableCommands(
                Player.Commands.Builder()
                    .addAll(
                        Player.COMMAND_GET_TIMELINE,
                        Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                        Player.COMMAND_GET_METADATA,
                        Player.COMMAND_PLAY_PAUSE,
                        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                    )
                    .build()
            )
            .setPlaylist(
                listOf(
                    MediaItemData.Builder(playlistUid)
                        .setMediaItem(MediaItem.fromUri("file:///book.m4b"))
                        .setDurationUs(chapterCount * chapterMs * 1000)
                        .setIsSeekable(true)
                        .build()
                )
            )
            .setCurrentMediaItemIndex(0)
            .setContentPositionMs(positionMs)
            .setPlaybackState(Player.STATE_READY)
            .build()

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
            this.positionMs = positionMs
            return Futures.immediateVoidFuture()
        }

        /** The same file set again as the playlist, as the app's controller does when it reloads the book */
        fun reload() {
            playlistUid = Any()
            invalidateState()
            shadowOf(Looper.getMainLooper()).idle()
        }

        /** Playback reaching [chapter] on its own, as when the listener skips there in the app */
        fun reach(chapter: Int) {
            positionMs = chapter * chapterMs
            invalidateState()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private val book = PlayableItemBuilder.buildSingle(
        LibraryItemEntity(
            uuid = "book", title = "book", duration = chapterCount * chapterMs / 1000.0,
            relativePath = "book.m4b", type = ItemType.BOOK
        ),
        (0 until chapterCount).map { i ->
            ChapterEntity(bookUuid = "book", title = "Chapter $i", start = i * chapterMs / 1000.0, duration = chapterMs / 1000.0, index = i)
        }
    )

    private fun wrap(wrapped: Player) = BookTimelinePlayer(
        wrapped = wrapped,
        timelineFlow = MutableStateFlow(book.timeline),
        chapterContextFlow = MutableStateFlow(true),
        playableFlow = MutableStateFlow(book),
        chapterIndexFlow = MutableStateFlow(0),
        scope = CoroutineScope(Dispatchers.Main)
    )

    private fun Player.currentChapterExtra() =
        currentMediaItem!!.mediaMetadata.extras!!.getInt(ChapterQueueWindow.EXTRA_CHAPTER_INDEX)

    @Test fun `a long book lists the 401 chapters around the current one, each tagged with its chapter`() {
        val player = wrap(FakeFilePlayer(positionMs = 600 * chapterMs))

        assertEquals(ChapterQueueWindow.SIZE, player.mediaItemCount)
        assertEquals(200, player.currentMediaItemIndex)
        assertEquals(600, player.currentChapterExtra())
        assertEquals("Chapter 400", player.getMediaItemAt(0).mediaMetadata.title)
    }

    @Test fun `a pick by playlist index lands on the chapter it lists`() {
        val fake = FakeFilePlayer(positionMs = 600 * chapterMs)
        val player = wrap(fake)

        player.seekToDefaultPosition(10)

        assertEquals(410 * chapterMs, fake.positionMs)
    }

    @Test fun `a pick right after the window moved is ignored, a seek in the current chapter isn't`() {
        val fake = FakeFilePlayer(positionMs = 600 * chapterMs)
        val player = wrap(fake)
        assertEquals(600, player.currentChapterExtra()) // the session reads the state as soon as it has the player
        fake.reach(900) // past the window's edge: it moves
        assertEquals(900, player.currentChapterExtra())

        player.seekToDefaultPosition(10)
        assertEquals(900 * chapterMs, fake.positionMs)

        player.seekTo(5_000)
        assertEquals(900 * chapterMs + 5_000, fake.positionMs)
    }

    @Test fun `once the window has settled a pick counts from its new start`() {
        val fake = FakeFilePlayer(positionMs = 600 * chapterMs)
        val player = wrap(fake)
        assertEquals(600, player.currentChapterExtra()) // the session reads the state as soon as it has the player
        fake.reach(900)
        val start = 900 - player.currentMediaItemIndex

        ShadowSystemClock.advanceBy(Duration.ofMillis(ChapterQueueWindow.MOVED_GRACE_MS))
        player.seekToDefaultPosition(10)

        assertEquals((start + 10) * chapterMs, fake.positionMs)
    }

    @Test fun `a whole-book seek reaches a chapter the window doesn't list`() {
        val fake = FakeFilePlayer(positionMs = 600 * chapterMs)
        val player = wrap(fake)

        player.seekWholeBook(5 * chapterMs + 1_234)

        assertEquals(5 * chapterMs + 1_234, fake.positionMs)
    }

    @Test fun `reloading the same book presents a new timeline, so the session sends it to the controller`() {
        // A controller's setMediaItems replaces its timeline with the file it sent until the session answers, and the
        // session leaves the timeline out when it equals the last one sent: equal windows crashed the app's
        // controller (ANDROID-BOOKPLAYER-Q, "old index: 0 (count=1), new index = 24").
        val fake = FakeFilePlayer(positionMs = 600 * chapterMs)
        val player = wrap(fake)
        val before = player.currentTimeline
        var timelineChanges = 0
        player.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) { timelineChanges++ }
        })

        fake.reload()

        assertNotEquals(before, player.currentTimeline)
        assertEquals(1, timelineChanges)
        assertEquals(600, player.currentChapterExtra())
    }

    @Test fun `the timeline stays equal while the same playlist plays on`() {
        val fake = FakeFilePlayer(positionMs = 600 * chapterMs)
        val player = wrap(fake)
        val before = player.currentTimeline

        fake.reach(601)

        assertEquals(before, player.currentTimeline)
    }
}
