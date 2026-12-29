package com.tortugapower.audiobookplayer.service

import android.content.Context
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.logic.ContentsListing
import com.tortugapower.audiobookplayer.logic.PlaybackManager
import com.tortugapower.audiobookplayer.logic.PlaybackSyncCoordinator
import com.tortugapower.audiobookplayer.model.ContentsResponse
import com.tortugapower.audiobookplayer.model.SyncableItem
import com.tortugapower.audiobookplayer.repository.RoomSyncTaskRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A book played on two devices is where its newest play left it, so only a play may date one: a book this phone held
 * paused was saved again as another one loaded, and its old place replaced the newer one. The real player
 * ([PlaybackTestApp]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayDateTest {
    private val app = PlaybackTestApp()
    private val hourAgo = System.currentTimeMillis() / 1000 - 3_600

    /** As the phone's own ([PlaybackManager] behind the sync) */
    private val player = object : PlaybackSyncCoordinator {
        override fun isPlaying() = PlaybackManager.isPlaying.value
        override fun currentItem() = PlaybackManager.currentItem.value
        override fun syncLastPlayed(context: Context, item: LibraryItemEntity) = PlaybackManager.syncLastPlayed(context, item)
    }

    @Test fun onlyAPlayDatesABook() {
        app.setUp(cloudUrl = "http://localhost/")
        listOf("here" to 20.0, "there" to 5.0).forEach { (uuid, at) -> app.addDownloaded(uuid, at, seconds = 40_000) }
        app.start(lastPlayed = "here")
        app.waitUntil("the last book is back, paused") { app.isPlaying("here") }

        // Another device played it further, then another book. This phone only opens the app.
        val there = server("there", at = 60.0, playedAt = hourAgo)
        list(server("here", at = 9_000.0, playedAt = hourAgo - 600), there, last = there)
        app.waitUntil("the other device's last book is here") { app.isPlaying("there") }
        app.idle(300)
        assertEquals("the book before is where the other device left it", 9_000.0, row("here").currentTime, 0.0)
        assertEquals("and was played when it did", (hourAgo - 600) * 1000, row("here").lastPlayDate)

        // Moved and played here now: the seek, the play and its pause each save it
        PlaybackManager.seekTo(500_000)
        app.waitUntil("the seek is saved") { row("there").currentTime == 500.0 }
        app.idle(300)
        val sought = row("there").lastPlayDate!!
        assertTrue("and dated", sought / 1000 > hourAgo)
        PlaybackManager.play()
        app.waitUntil("the play is saved") { row("there").lastPlayDate!! > sought }
        val playing = row("there")
        PlaybackManager.pause()
        val played = saved(after = playing.lastPlayDate!!)
        assertTrue("from where it was: ${played.currentTime}", played.currentTime >= 500.0)

        val inThePlayer = PlaybackManager.currentItem.value!!
        assertEquals("the player's copy too", played.currentTime to played.lastPlayDate, inThePlayer.currentTime to inThePlayer.lastPlayDate)

        // Neither this play, listed back, nor an older one of another book changes what the player holds
        list(last = server("there", at = played.currentTime, playedAt = played.lastPlayDate!! / 1000))
        app.idle(500)
        assertSame("the book isn't loaded again", inThePlayer, PlaybackManager.currentItem.value)
        list(last = server("here", at = 9_100.0, playedAt = hourAgo + 60))
        app.idle(500)
        assertSame("nor replaced", inThePlayer, PlaybackManager.currentItem.value)

        // Left paused for another book: still played when it was
        val paused = row("there")
        app.play("here")
        app.waitUntil("the tapped book plays") { app.isPlaying("here") }
        app.idle(300)
        assertEquals(paused, row("there"))
    }

    private fun row(uuid: String) = runBlocking { app.repository.getItemById(uuid)!! }

    /**
     * The book as its next save leaves it. A save needs only its own thread, so the app's main one stands still here, and
     * the test doesn't need any sound to go on (Robolectric's can stop for good).
     */
    private fun saved(after: Long): LibraryItemEntity {
        val end = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < end) {
            Thread.sleep(10)
            row("there").takeIf { it.lastPlayDate!! > after }?.let { return it }
        }
        throw AssertionError("not saved after $after")
    }

    private fun list(vararg items: SyncableItem, last: SyncableItem) = runBlocking {
        ContentsListing.apply(
            app.context, app.database.libraryDao(), RoomSyncTaskRepository(app.database.syncTaskDao()), player, "",
            ContentsResponse(content = items.toList(), lastItemPlayed = last), canDelete = false,
        )
    }

    private fun server(uuid: String, at: Double, playedAt: Long) = SyncableItem(
        uuid = uuid, relativePath = "$uuid.wav", title = uuid, details = "", originalFileName = "", duration = 40_000.0,
        currentTime = at, percentCompleted = at / 400, isFinished = false, orderRank = 0, type = 2, remoteURL = null,
        artworkURL = null, speed = null, lastPlayDateTimestamp = playedAt.toDouble(),
    )
}
