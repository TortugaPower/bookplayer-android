package com.tortugapower.audiobookplayer.service

import android.app.PendingIntent
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.entities.ChapterEntity
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.logic.ChapterQueueWindow
import com.tortugapower.audiobookplayer.logic.PlayableItem
import com.tortugapower.audiobookplayer.logic.PlayableItemBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The app's own controller against the session it drives, both media3's own, in one process as in the app: a real
 * ExoPlayer behind [BookTimelinePlayer], and [MediaPlaybackService]'s callback deciding what each controller may do.
 *
 * Reloading a loaded book used to crash the app ("Invalid PlayerInfo update, old index: 0 (count=1), new index =
 * 34"). The controller shows the file playlist it sent until the session's update arrives, one main-thread turn after
 * the session runs the commands. A command sent in that turn is what broke it, so [turns] lands each step there.
 */
@RunWith(RobolectricTestRunner::class)
class AppControllerPlaylistTest {

    /** Never created: only its callback is used, the one production decides the controllers' commands with */
    class CallbackOnlyService : MediaPlaybackService() {
        override fun createSessionActivity(): PendingIntent? = null
        override fun buildMediaButtonPreferences(): List<CommandButton> = emptyList()
        public override fun createSessionCallback(): BaseLibrarySessionCallback = BaseLibrarySessionCallback()
    }

    private val chapterMs = 10_000L

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val mainLooper = shadowOf(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val loadedBook = MutableStateFlow<PlayableItem?>(null)
    private val exoPlayer = ExoPlayer.Builder(context).build()
    private val sessionPlayer = BookTimelinePlayer(
        wrapped = exoPlayer,
        timelineFlow = MutableStateFlow(null),
        chapterContextFlow = MutableStateFlow(true),
        playableFlow = loadedBook,
        chapterIndexFlow = MutableStateFlow(0),
        scope = scope,
    )
    private val callback = Robolectric.buildService(CallbackOnlyService::class.java).get().createSessionCallback()
    private val session = MediaLibrarySession.Builder(context, sessionPlayer, callback).build()
    private val controller = MediaController.Builder(context, session.token).buildAsync()
        .also { mainLooper.idle() }
        .get()

    @After fun tearDown() {
        controller.release()
        session.release()
        exoPlayer.release()
        scope.cancel()
    }

    private fun chapters(bookUuid: String, count: Int, title: (Int) -> String) = (0 until count).map { i ->
        ChapterEntity(bookUuid = bookUuid, title = title(i), start = i * chapterMs / 1000.0, duration = chapterMs / 1000.0, index = i)
    }

    /** One file with [count] chapters */
    private fun book(count: Int, title: (Int) -> String = { "Chapter $it" }) = PlayableItemBuilder.buildSingle(
        LibraryItemEntity(
            uuid = "book", title = "Book", duration = count * chapterMs / 1000.0, relativePath = "book.m4b", type = ItemType.BOOK
        ),
        chapters("book", count, title)
    )

    /** [files] files with [perFile] chapters each */
    private fun volume(files: Int, perFile: Int): PlayableItem {
        val books = (0 until files).map { i ->
            LibraryItemEntity(
                uuid = "file-$i", title = "File $i", duration = perFile * chapterMs / 1000.0, relativePath = "volume/$i.mp3",
                type = ItemType.BOOK, orderRank = i
            )
        }
        return PlayableItemBuilder.buildBound(
            LibraryItemEntity(
                uuid = "volume", title = "Volume", duration = files * perFile * chapterMs / 1000.0, relativePath = "volume",
                type = ItemType.BOUND
            ),
            books,
            books.associate { file -> file.uuid to chapters(file.uuid, perFile) { "${file.title}, chapter $it" } }
        )
    }

    /** What PlaybackManager.playItem sends for a silent load, once the book is resolved */
    private fun load(book: PlayableItem, chapter: Int) {
        loadedBook.value = book
        val start = book.timeline.toLocal(book.timeline.wholeBookOfChapter(chapter, 5_000))
        val files = book.fileGroups().map { file ->
            MediaItem.Builder()
                .setMediaId(file.first().uuid)
                .setUri("file:///${file.first().relativePath}")
                .setMediaMetadata(MediaMetadata.Builder().setTitle(book.title).build())
                .build()
        }
        controller.setMediaItems(files, start.mediaItemIndex, start.positionMs)
        controller.pause()
        controller.setPlaybackSpeed(1f)
        controller.volume = 1f
    }

    /**
     * Runs each step after the session has run the one before, and before its update for it: a step's first command
     * queues the session's run, the next step is queued behind it, and the update behind that.
     */
    private fun turns(vararg steps: () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        fun run(index: Int) {
            if (index == steps.size) return
            steps[index]()
            main.post { run(index + 1) }
        }
        main.post { run(0) }
        mainLooper.idle()
    }

    private fun assertAppShows(chapter: Int, positionMs: Long = 5_000) {
        assertEquals(chapter, controller.currentMediaItem?.mediaMetadata?.extras?.getInt(ChapterQueueWindow.EXTRA_CHAPTER_INDEX, -1))
        assertEquals(positionMs, controller.currentPosition)
        assertEquals(chapterMs, controller.duration)
    }

    @Test fun `the loaded book loaded twice more`() {
        load(book(80), chapter = 34)
        mainLooper.idle()

        turns({ load(book(80), chapter = 34) }, { load(book(80), chapter = 34) })

        assertAppShows(chapter = 34)
    }

    @Test fun `the loaded book loaded once more, then a volume change`() {
        load(book(80), chapter = 34)
        mainLooper.idle()

        turns({ load(book(80), chapter = 34) }, { controller.volume = 0.5f })

        assertAppShows(chapter = 34)
    }

    @Test fun `the first load, then two volume changes`() {
        turns({ load(book(80), chapter = 34) }, { controller.volume = 0.5f }, { controller.volume = 0.7f })

        assertAppShows(chapter = 34)
    }

    // The chapter's index is a file's too, so nothing crashed: the app read file 20's position, not chapter 20's
    @Test fun `a volume with more files than the chapter's index`() {
        load(volume(files = 27, perFile = 3), chapter = 20)
        mainLooper.idle()

        turns({ load(volume(files = 27, perFile = 3), chapter = 20) }, { controller.volume = 0.5f })

        assertAppShows(chapter = 20)
    }

    // PendingWholeBookSeek counts these. Same titles, same offsets: nothing but the entry itself tells them apart
    @Test fun `every seek to another chapter comes back as a seek`() {
        load(book(80) { "Chapter" }, chapter = 3)
        mainLooper.idle()
        var seeks = 0
        controller.addListener(object : Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) seeks++
            }
        })

        for (chapter in 4..6) {
            sessionPlayer.seekWholeBook(chapter * chapterMs + 2_000)
            mainLooper.idle()
            assertAppShows(chapter, positionMs = 2_000)
        }

        assertEquals(3, seeks)
    }

    @Test fun `only the app's own controller goes without the playlist`() {
        fun other(packageName: String, hints: Bundle = Bundle.EMPTY) = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            packageName, 1, 1, 1, 1, /* trusted= */ true, hints, true
        )
        val car = other("com.google.android.projection.gearhead")
        // media3's own, in the app's package: the lock screen and headphones get what it may see
        val notification = other(
            context.packageName, Bundle().apply { putBoolean("androidx.media3.session.MediaNotificationManager", true) }
        )

        assertTrue(callback.playerCommandsFor(session, car).contains(Player.COMMAND_GET_TIMELINE))
        assertTrue(callback.playerCommandsFor(session, notification).contains(Player.COMMAND_GET_TIMELINE))
        assertFalse(controller.isCommandAvailable(Player.COMMAND_GET_TIMELINE))
    }
}
