package com.tortugapower.audiobookplayer.service

import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.logic.PlaybackManager
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch

/**
 * A book on a slow server is the current one for seconds before the player has it, and the book before it plays on.
 * Its position was saved as the new book's, which lost where the user was. The real player ([PlaybackTestApp]), with a
 * media server that answers when the test says so.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BookLoadPositionTest {

    private val app = PlaybackTestApp()
    private val server = MockWebServer()

    /** The server's answers about a book, held until the test opens them */
    private val held = ConcurrentHashMap<String, CountDownLatch>()

    @After fun tearDown() {
        held.values.forEach { it.countDown() }
        server.shutdown()
    }

    private val streamed = listOf("last", "slow", "next", "left", "left-in-car", "unloaded", "broken", "after-broken", "refused")

    @Test fun aPositionIsOnlyEverSavedToTheBookThePlayerHolds() {
        (streamed - listOf("broken", "refused")).forEach { held[it] = CountDownLatch(1) }
        start(lastPlayed = "last")

        // The app opens on a streamed book whose server is slow, and the user taps another meanwhile
        waitUntil("the player is there") { PlaybackManager.player != null }
        play("local")
        waitUntil("the tapped book plays") { isPlaying("local") }
        answer("last")
        assertEquals("the book restored at launch doesn't replace the tapped one", "local", loaded())
        assertEquals("local", PlaybackManager.currentItem.value?.uuid)

        // Another book on the slow server is tapped, and the one still playing is skipped forward
        play("slow")
        skipForward()
        val left = PlaybackManager.currentWholeBookMs() / 1000.0
        PlaybackManager.seekTo(0) // "Jump to start" on the player screen, which shows the loading book
        idle(300)
        assertEquals("the loading book keeps its place", 700.0, saved("slow"), 0.0)
        assertNull("and has no position in the player yet", PlaybackManager.loadedPositionSeconds())
        assertTrue("so the player screen keeps showing its saved one", PlaybackManager.isTransitioning.value)
        held.getValue("slow").countDown()
        waitUntil("it plays from its place") { isPlaying("slow") }
        idle(300)
        assertTrue("and the one before is saved where it was left, $left: ${saved("local")}", saved("local") >= left)
        PlaybackManager.pause()
        idle(300)
        assertTrue("${saved("slow")}", saved("slow") in 700.0..950.0)

        // The book playing ends while the next one, already tapped, loads
        play("ending")
        waitUntil("it plays") { isPlaying("ending") }
        play("next")
        waitUntil("it ends, and is finished") { runBlocking { app.repository.getItemById("ending")!!.isFinished } }
        idle(300)
        assertEquals("the tapped book stays the next one", "next", PlaybackManager.currentItem.value?.uuid)
        assertTrue("and still about to play", PlaybackManager.isPlaying.value)
        held.getValue("next").countDown()
        waitUntil("and plays") { isPlaying("next") }
        PlaybackManager.pause()

        // A slow book the user leaves for another one. A sync's last played book, silent, doesn't count as leaving it.
        play("left")
        PlaybackManager.syncLastPlayed(app.context, runBlocking { app.repository.getItemById("ending")!! })
        idle(300)
        assertEquals("the sync doesn't replace the tapped book", "left", PlaybackManager.currentItem.value?.uuid)
        play("local")
        waitUntil("the second book plays") { isPlaying("local") }
        answer("left")
        assertEquals("the book left behind doesn't take the player back", "local", loaded())
        assertEquals("local", PlaybackManager.currentItem.value?.uuid)

        // In the car a book is picked by its path. A row can be older than the library: its book is gone since.
        val listenedTo = PlaybackManager.currentWholeBookMs()
        pickInTheCar("gone.wav")
        idle(300)
        assertEquals("the book playing plays on", "local", loaded())
        assertTrue("from where it was", PlaybackManager.currentWholeBookMs() >= listenedTo)

        // A slow book picked there is left for another pick, then a slow one for none (its file is being deleted)
        pickInTheCar("left-in-car.m4b")
        waitUntil("it's the current one") { PlaybackManager.currentItem.value?.uuid == "left-in-car" }
        pickInTheCar("local.wav")
        waitUntil("the second one is") { PlaybackManager.currentItem.value?.uuid == "local" }
        answer("left-in-car")
        assertEquals("the first doesn't take the player back", "local", loaded())
        assertEquals("local", PlaybackManager.currentItem.value?.uuid)
        play("unloaded")
        PlaybackManager.stopAndUnloadCurrentItem(app.context)
        answer("unloaded")
        assertNull("${loaded()}", PlaybackManager.currentItem.value)
        play("local")
        waitUntil("the downloaded book plays") { isPlaying("local") }

        // The book playing fails while the next one, already tapped, loads
        play("broken")
        waitUntil("it's in the player") { loaded() == "broken" }
        play("after-broken")
        waitUntil("it fails") { PlaybackManager.player?.playerError != null }
        idle(300)
        assertNull("nothing is said about the next one", PlaybackManager.playbackError.value)
        assertTrue("which is still about to play", PlaybackManager.isPlaying.value)
        held.getValue("after-broken").countDown()
        waitUntil("and does") { isPlaying("after-broken") }

        // A volume whose books this phone hasn't got yet can't play: the one before stays, as it was
        play("local")
        waitUntil("the downloaded book plays") { isPlaying("local") }
        play("empty-volume")
        waitUntil("it says so") { PlaybackManager.playbackError.value != null }
        assertEquals("local", PlaybackManager.currentItem.value?.uuid)
        assertFalse(PlaybackManager.isTransitioning.value)
        PlaybackManager.clearPlaybackError()

        // So it does when a streamed book is refused without a subscription
        runBlocking { app.database.accountDao().deleteAccount() }
        play("refused")
        waitUntil("it says so") { PlaybackManager.playbackError.value != null }
        idle(300)
        assertEquals("local", PlaybackManager.currentItem.value?.uuid)
        assertTrue("the player still plays it, and says so", PlaybackManager.isPlaying.value)
        val before = saved("local")
        skipForward()
        assertEquals("the refused book keeps its place", 700.0, saved("refused"), 0.0)
        assertTrue("the one playing goes on being saved: $before to ${saved("local")}", saved("local") >= before + 25)
    }

    private fun play(uuid: String) = app.play(uuid)
    private fun pickInTheCar(path: String) = PlaybackManager.playItemByPath(app.context, path, showPlayer = false)
    private fun isPlaying(uuid: String) = app.isPlaying(uuid)
    private fun loaded() = app.loaded()
    private fun saved(uuid: String) = app.saved(uuid)
    private fun idle(ms: Long) = app.idle(ms)
    private fun waitUntil(what: String, condition: () -> Boolean) = app.waitUntil(what, condition)

    /** Skips the book in the player from its notification, and gives its save the time to land */
    private fun skipForward() {
        idle(300)
        PlaybackManager.player!!.run { seekTo(currentPosition + 30_000) }
        idle(1_000)
    }

    /** Lets the server answer about a book, and the app act on it */
    private fun answer(uuid: String) {
        held.getValue(uuid).countDown()
        idle(1_500)
    }

    private fun start(lastPlayed: String) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                val book = path.substringAfter("/api/items/", "").substringBefore('/')
                return when {
                    path == "/api/items/broken/file/1" -> MockResponse().setResponseCode(500)
                    path.endsWith("/file/1") -> MockResponse().setBody(Buffer().write(PlaybackTestApp.streamedSound))
                    book.isNotEmpty() -> {
                        held[book]?.await()
                        MockResponse().setBody(PlaybackTestApp.expandedItem(book))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        app.setUp(cloudUrl = server.url("/cloud/").toString())
        val url = server.url("/").toString()
        runBlocking {
            app.database.externalServerDao().insertServer(
                ExternalServerEntity(name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = url, token = "token")
            )
        }
        app.addDownloaded("local", at = 100.0, seconds = 40_000)
        app.addDownloaded("ending", at = 1.0, seconds = 4)
        runBlocking {
            app.database.libraryDao().insertItem(
                LibraryItemEntity(uuid = "empty-volume", title = "Volume", duration = 1_000.0, relativePath = "volume", type = ItemType.BOUND)
            )
        }
        streamed.forEach { app.addStreamed(it, at = 700.0, serverUrl = url) }
        app.start(lastPlayed)
    }
}
