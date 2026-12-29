package com.tortugapower.audiobookplayer.service

import android.content.Intent
import android.media.AudioManager
import android.view.KeyEvent
import androidx.media3.common.Player
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.logic.PlaybackManager
import com.tortugapower.audiobookplayer.logic.PlaybackSettingsManager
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
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The real player ([PlaybackTestApp]) with a media server that answers about a book when the test says so. "local" is
 * downloaded, every book in [start]'s list is on the server, at 700 s.
 *
 * A test asks whether the player was told to play, not whether it sounds: Robolectric's sound can stop for good.
 */
abstract class BookLoadRig {
    protected val app = PlaybackTestApp()
    protected val player = PlaybackManager

    private val server = MockWebServer()
    private val held = ConcurrentHashMap<String, CountDownLatch>()

    /** How long the server takes to start sending a book's file, in ms: a bad connection */
    @Volatile protected var fileDelay = 0L
    private val asked = ConcurrentHashMap<String, AtomicInteger>()

    /** Books whose file the server refuses, and ones whose session on it is over */
    protected val refused: MutableSet<String> = ConcurrentHashMap.newKeySet()
    protected val signedOut: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** What the cloud has of a book: its place, and when it was last played (in ms) */
    protected class CloudPlay(val at: Double, val playedAt: Long, val finished: Boolean = false)

    protected val cloud: MutableMap<String, CloudPlay> = ConcurrentHashMap()

    @After fun tearDown() {
        held.values.forEach { it.countDown() }
        server.shutdown()
    }

    /** [atOnce]: what the user does before the app's controller is connected to its player */
    protected fun start(lastPlayed: String?, streamed: List<String>, atOnce: () -> Unit = {}, books: () -> Unit = {}) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                val book = path.substringAfter("/api/items/", "").substringBefore('/')
                    .ifEmpty { request.requestUrl!!.queryParameter("relativePath").orEmpty().substringBefore('/') }
                if (path.endsWith("/file/1")) {
                    return if (book in refused) MockResponse().setResponseCode(403)
                    else MockResponse().setBody(Buffer().write(PlaybackTestApp.streamedSound))
                        .setHeadersDelay(fileDelay, TimeUnit.MILLISECONDS)
                }
                request.requestUrl!!.queryParameter("uuid")?.let { uuid ->
                    asked.getOrPut("cloud:$uuid") { AtomicInteger() }.incrementAndGet()
                    held["cloud:$uuid"]?.await()
                    cloud[uuid]?.let { return MockResponse().setBody(cloudListing(uuid, it)) }
                }
                asked.getOrPut(book) { AtomicInteger() }.incrementAndGet()
                held[book]?.await()
                return when {
                    book in signedOut -> MockResponse().setResponseCode(401)
                    path.startsWith("/api/items/") && book in streamed -> MockResponse().setBody(PlaybackTestApp.expandedItem(book))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        app.setUp(cloudUrl = server.url("/cloud/").toString())
        val url = server.url("/").toString()
        runBlocking {
            app.database.externalServerDao().insertServer(
                ExternalServerEntity(id = 1, name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = url, token = "token")
            )
        }
        app.addDownloaded("local", at = 100.0, seconds = 40_000)
        streamed.forEach { app.addStreamed(it, at = 700.0, serverUrl = url) }
        books()
        app.start(lastPlayed)
        atOnce()
        app.waitUntil("the player is there") { player.player != null }
    }

    private fun cloudListing(uuid: String, play: CloudPlay) =
        """{"content":[{"uuid":"$uuid","relativePath":"$uuid","title":"$uuid","details":"","originalFileName":"$uuid","duration":1000,
        "currentTime":${play.at},"percentCompleted":50,"isFinished":${play.finished},"orderRank":0,"type":2,
        "lastPlayDateTimestamp":${play.playedAt / 1000},"url":"${server.url("/api/items/$uuid/file/1")}"}]}"""

    /** A volume whose files this phone hasn't got: the cloud is asked for them, and has none */
    protected fun addEmptyVolume(uuid: String) = runBlocking {
        app.database.libraryDao().insertItem(
            LibraryItemEntity(uuid = uuid, title = uuid, duration = 1_000.0, relativePath = uuid, type = ItemType.BOUND)
        )
    }

    /** A downloaded volume, its files played as one book */
    protected fun addVolume(uuid: String, files: Int, seconds: Int) {
        runBlocking {
            app.database.libraryDao().insertItem(
                LibraryItemEntity(uuid = uuid, title = uuid, duration = 1.0 * files * seconds, relativePath = uuid, type = ItemType.BOUND)
            )
        }
        File(app.context.filesDir, "Processed/$uuid").mkdirs()
        repeat(files) {
            app.addDownloaded("$uuid/$it", at = 0.0, seconds = seconds)
            runBlocking { app.database.libraryDao().setOrderRank(uuid = "$uuid/$it", rank = it) }
        }
    }

    /** Where the player is told to go while [block] runs, in its files' own times */
    protected fun placesDuring(block: () -> Unit): List<Long> {
        val places = mutableListOf<Long>()
        val listener = object : Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                places += newPosition.mediaItemIndex * FILE + newPosition.positionMs
            }
        }
        app.service.real.addListener(listener)
        block()
        app.service.real.removeListener(listener)
        return places
    }

    /** Off, a book that ends stays: Robolectric's sound can bring a short one there in seconds */
    protected fun autoplay(on: Boolean) {
        runBlocking { PlaybackSettingsManager.setAutoplayLibrary(app.context, on) }
        app.idle(200)
    }

    protected fun smartRewind(on: Boolean) {
        runBlocking { PlaybackSettingsManager.setSmartRewind(app.context, on) }
        app.idle(200)
    }

    protected fun row(uuid: String) = runBlocking { app.repository.getItemById(uuid)!! }
    protected fun timesAsked(uuid: String) = asked[uuid]?.get() ?: 0

    /** Whether the player was told to play, and what it holds */
    protected fun toldToPlay() = app.service.real.playWhenReady
    protected fun loadedToPlay(uuid: String) = app.loaded() == uuid && toldToPlay()

    /** "local" in the player */
    protected fun listenTo(playing: Boolean) {
        app.play("local")
        app.waitUntil("the downloaded book plays") { loadedToPlay("local") }
        if (!playing) player.pause()
        player.setShowPlayer(false)
        app.idle(300)
    }

    /** Taps [uuid] in the library, its server not answering yet */
    protected fun tapSlow(uuid: String) {
        held[uuid] = CountDownLatch(1)
        app.play(uuid)
        app.waitUntil("its server is asked") { timesAsked(uuid) > 0 }
        app.idle(200)
        assertTrue("$uuid is about to play", player.isPlaying.value && player.currentItem.value?.uuid == uuid)
        assertFalse("the book before is silent", toldToPlay())
    }

    protected fun hold(uuid: String) {
        held[uuid] = CountDownLatch(1)
    }

    protected fun letAnswer(uuid: String) = held.getValue(uuid).countDown()

    /** Lets the server answer about a book, and the app act on it */
    protected fun answer(uuid: String) {
        letAnswer(uuid)
        app.idle(1_500)
    }

    /** Waits for the book to be heard. On a new sound track: Robolectric's can stop for good after a jump. */
    protected fun waitUntilHeard() {
        app.service.real.run { stop(); prepare() }
        app.waitUntil("it's heard") { app.service.real.isPlaying }
        app.idle(100)
    }

    /** The book in the player plays to its end, without waiting for its sound to get there */
    protected fun playToTheEnd() {
        app.waitUntil("its length is known") { app.service.real.duration > 0 }
        app.service.real.run { seekTo(duration); play() }
    }

    protected fun assertLoadedPaused(what: String, uuid: String) {
        assertEquals("$what: loaded", uuid, app.loaded())
        assertFalse("$what: paused", player.isPlaying.value || toldToPlay())
        assertNull("$what: nothing said", player.playbackError.value)
        assertFalse("$what: the player screen stays closed", player.showPlayerScreen.value)
    }

    /** One press of a headset's or a wheel's key */
    protected fun press(keyCode: Int = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
        val key = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
        app.service.onStartCommand(Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, key), 0, 1)
        app.pass(500) // it can be the first of two
    }

    protected fun unplugHeadphones() {
        app.context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        app.idle(300)
    }

    /** Another app takes the sound, for good or for a moment */
    protected fun loseTheSound(change: Int = AudioManager.AUDIOFOCUS_LOSS) {
        val request = shadowOf(app.context.getSystemService(AudioManager::class.java)).lastAudioFocusRequest.audioFocusRequest
        val listener = request.javaClass.getMethod("getOnAudioFocusChangeListener").invoke(request) as AudioManager.OnAudioFocusChangeListener
        listener.onAudioFocusChange(change)
        app.idle(300)
    }

    protected companion object {
        /** [placesDuring]'s step from one file of a volume to the next */
        const val FILE = 1_000_000_000L
    }
}
