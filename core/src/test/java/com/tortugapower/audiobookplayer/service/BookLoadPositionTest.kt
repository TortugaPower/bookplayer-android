package com.tortugapower.audiobookplayer.service

import android.app.Application
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSessionService
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.core.CoreContext
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.AccountEntity
import com.tortugapower.audiobookplayer.database.entities.AccountTier
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.logic.ExternalServiceUtils
import com.tortugapower.audiobookplayer.logic.PlaybackManager
import com.tortugapower.audiobookplayer.logic.PlaybackSettingsManager
import com.tortugapower.audiobookplayer.logic.StorageMonitor
import com.tortugapower.audiobookplayer.network.NetworkConstants
import com.tortugapower.audiobookplayer.repository.RoomLibraryRepository
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch

/**
 * A book on a slow server is the current one for seconds before the player has it, and the book before it plays on.
 * Its position was saved as the new book's, which lost where the user was. The app's own [PlaybackManager], session
 * service and ExoPlayer, with a media server that answers when the test says so.
 *
 * One test, in an SDK no other test of the player uses: [PlaybackManager] is one object for the process, and restores
 * the last book once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BookLoadPositionTest {

    class Service : MediaPlaybackService() {
        override fun createSessionActivity(): PendingIntent? = null
        override fun createSessionCallback(): BaseLibrarySessionCallback = object : BaseLibrarySessionCallback() {}
        override fun buildMediaButtonPreferences(): List<CommandButton> = emptyList()
    }

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val server = MockWebServer()

    /** The server's answers about a book, held until the test opens them */
    private val held = ConcurrentHashMap<String, CountDownLatch>()

    @After fun tearDown() {
        held.values.forEach { it.countDown() }
        server.shutdown()
    }

    private val streamed = listOf("last", "slow", "next", "left", "left-in-car", "unloaded", "refused")

    @Test fun aPositionIsOnlyEverSavedToTheBookThePlayerHolds() {
        (streamed - "refused").forEach { held[it] = CountDownLatch(1) }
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
        assertEquals("the loading book keeps its place", 700.0, saved("slow"), 0.0)
        assertNull("and has no position in the player yet", PlaybackManager.loadedPositionSeconds())
        assertTrue("so the player screen keeps showing its saved one", PlaybackManager.isTransitioning.value)
        held.getValue("slow").countDown()
        waitUntil("it plays from its place") { isPlaying("slow") }
        PlaybackManager.pause()
        idle(300)
        assertTrue("${saved("slow")}", saved("slow") in 700.0..950.0)

        // The book playing ends while the next one, already tapped, loads
        play("ending")
        waitUntil("it plays") { isPlaying("ending") }
        play("next")
        waitUntil("it ends, and is finished") { runBlocking { repository.getItemById("ending")!!.isFinished } }
        idle(300)
        assertEquals("the tapped book stays the next one", "next", PlaybackManager.currentItem.value?.uuid)
        held.getValue("next").countDown()
        waitUntil("and plays") { isPlaying("next") }
        PlaybackManager.pause()

        // A slow book the user leaves for another one. A sync's last played book, silent, doesn't count as leaving it.
        play("left")
        PlaybackManager.syncLastPlayed(context, runBlocking { repository.getItemById("ending")!! })
        idle(300)
        assertEquals("the sync doesn't replace the tapped book", "left", PlaybackManager.currentItem.value?.uuid)
        play("local")
        waitUntil("the second book plays") { isPlaying("local") }
        answer("left")
        assertEquals("the book left behind doesn't take the player back", "local", loaded())
        assertEquals("local", PlaybackManager.currentItem.value?.uuid)

        // The same, left for one picked in the car, then for none (its file is being deleted)
        play("left-in-car")
        runBlocking { PlaybackManager.resolveSessionMediaItems(context, "local.wav") }
        answer("left-in-car")
        assertEquals("local", PlaybackManager.currentItem.value?.uuid)
        play("unloaded")
        PlaybackManager.stopAndUnloadCurrentItem(context)
        answer("unloaded")
        assertNull("${loaded()}", PlaybackManager.currentItem.value)
        play("local")
        waitUntil("the downloaded book plays") { isPlaying("local") }

        // A streamed book is refused without a subscription, while the one before it plays on
        runBlocking { AppDatabase.getDatabase(context).accountDao().deleteAccount() }
        play("refused")
        waitUntil("it says so") { PlaybackManager.playbackError.value != null }
        val before = saved("local")
        skipForward()
        assertEquals("the refused book keeps its place", 700.0, saved("refused"), 0.0)
        assertNull("and has no position in the player", PlaybackManager.loadedPositionSeconds())
        assertTrue("the one playing goes on being saved: $before to ${saved("local")}", saved("local") >= before + 25)
    }

    // The user

    private fun play(uuid: String) = PlaybackManager.playItem(context, runBlocking { repository.getItemById(uuid)!! })

    /** Skips the book in the player, and gives its save the time to land */
    private fun skipForward() {
        idle(300)
        PlaybackManager.seekForward()
        idle(1_000)
    }

    /** Lets the server answer about a book, and the app act on it */
    private fun answer(uuid: String) {
        held.getValue(uuid).countDown()
        idle(1_500)
    }

    private fun loaded() = PlaybackManager.player?.currentMediaItem?.mediaId
    private fun isPlaying(uuid: String) = loaded() == uuid && PlaybackManager.player?.playbackState == Player.STATE_READY
    private fun saved(uuid: String) = runBlocking { repository.getItemById(uuid)!!.currentTime }

    /** The app's main thread and its clock, with the time its other threads need */
    private fun idle(ms: Long, until: () -> Boolean = { false }): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (until()) return true
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(10)
        }
        return until()
    }

    private fun waitUntil(what: String, condition: () -> Boolean) =
        assertTrue("$what (now ${loaded()}, ${PlaybackManager.playbackError.value})", idle(20_000, condition))

    // The app

    private val repository by lazy { RoomLibraryRepository(context, AppDatabase.getDatabase(context).libraryDao()) }

    private fun start(lastPlayed: String) = runBlocking {
        val sound = wavHeader(seconds = 1_000) + ByteArray(1_000 * 8_000)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                val book = path.substringAfter("/api/items/", "").substringBefore('/')
                return when {
                    path.endsWith("/file/1") -> MockResponse().setBody(Buffer().write(sound))
                    book.isNotEmpty() -> {
                        held[book]?.await()
                        MockResponse().setBody(
                            """{"id":"$book","media":{"tracks":[{"index":1,"ino":"1","contentUrl":"/api/items/$book/file/1",
                            "metadata":{"filename":"$book.wav"}}]}}"""
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        StorageMonitor.availableBytesProvider = { Long.MAX_VALUE } // Robolectric's disk is full, and nothing plays then
        CoreContext.init(context)
        NetworkConstants.configure(server.url("/cloud/").toString(), "key")

        val url = server.url("/").toString()
        val database = AppDatabase.getDatabase(context)
        database.externalServerDao().insertServer(
            ExternalServerEntity(name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = url, token = "token")
        )
        File(context.filesDir, "Processed").mkdirs()
        // Hours long: sound plays hundreds of times faster here. Its zeros take no space on the disk.
        RandomAccessFile(File(context.filesDir, "Processed/local.wav"), "rw").use {
            it.write(wavHeader(seconds = 40_000))
            it.setLength(44 + 40_000 * 8_000L)
        }
        File(context.filesDir, "Processed/ending.wav").writeBytes(wavHeader(seconds = 4) + ByteArray(4 * 8_000))
        database.accountDao().saveAccount(AccountEntity(id = "1", email = "a@example.com", apiToken = "token", tier = AccountTier.PRO))
        database.libraryDao().insertItem(book("local", at = 100.0, seconds = 40_000))
        database.libraryDao().insertItem(book("ending", at = 1.0, seconds = 4))
        streamed.forEach { uuid ->
            database.libraryDao().insertItem(book(uuid, at = 700.0))
            database.libraryDao().insertExternalResource(
                ExternalResourceEntity(
                    providerName = "audiobookshelf", providerId = uuid, syncStatus = "stream", libraryItemUuid = uuid,
                    hostId = ExternalServiceUtils.canonicalServerKey(url)
                )
            )
        }
        PlaybackSettingsManager.setLastItemUuid(context, lastPlayed)

        val component = ComponentName(context, Service::class.java)
        shadowOf(context.packageManager).run {
            addServiceIfNotPresent(component)
            listOf(MediaLibraryService.SERVICE_INTERFACE, MediaSessionService.SERVICE_INTERFACE)
                .forEach { addIntentFilterForService(component, IntentFilter(it)) }
        }
        val service = Robolectric.buildService(Service::class.java).create().get()
        shadowOf(context).setComponentNameAndServiceForBindService(
            component, service.onBind(Intent(MediaLibraryService.SERVICE_INTERFACE).setComponent(component))
        )
        PlaybackManager.initialize(context, repository, component)
    }

    private fun book(uuid: String, at: Double, seconds: Int = 1_000) = LibraryItemEntity(
        uuid = uuid, title = uuid, duration = seconds.toDouble(), currentTime = at, relativePath = "$uuid.wav", type = ItemType.BOOK
    )

    /** 8,000 one-byte samples a second */
    private fun wavHeader(seconds: Int): ByteArray {
        val size = seconds * 8_000
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8_000).putInt(8_000).putShort(1).putShort(8)
            .put("data".toByteArray()).putInt(size).array()
    }
}
