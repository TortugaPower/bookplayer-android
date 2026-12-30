package com.tortugapower.audiobookplayer.service

import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.logic.PlaybackManager
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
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
import java.util.Collections

/** When a book that doesn't play asks the user to sign in, again or for the first time, with the real player ([PlaybackTestApp]) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class ExpiredStreamTest {
    private val app = PlaybackTestApp()
    private val server = MockWebServer()
    private val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())

    @Volatile private var signedIn = false

    /** The books of "Home", whose session is over: nothing it's asked gets another answer than 401 */
    private val expired = listOf("at-launch", "tapped", "in-the-cloud-only-by-name", "cloud-unreachable", "added-before-it-moved")

    /** The books of a server that isn't set up here */
    private val elsewhere = listOf("on-another-phone", "cloud-unreachable-elsewhere")

    @After fun tearDown() = server.shutdown()

    @Test fun onlyABookTheSessionKeepsFromPlayingAsksToSignIn() {
        start(lastPlayed = "at-launch")

        // The app opens on a book whose session is over: nothing was played, so nothing is said
        app.waitUntil("it fails") { file("at-launch") != null }
        app.idle(5_000)
        assertNull(PlaybackManager.expiredStream.value)
        assertNull(PlaybackManager.playbackError.value)

        // They sign in from Media Servers, move back in the book, and press play: it's loaded again, chapters included
        signedIn = true
        PlaybackManager.seekTo(500_000)
        app.idle(500)
        PlaybackManager.play()
        app.waitUntil("it plays") { app.isPlaying("at-launch") }
        assertNull(PlaybackManager.expiredStream.value)
        assertTrue("${app.saved("at-launch")}", app.saved("at-launch") in 500.0..699.0)
        assertFalse("the player screen stays closed", PlaybackManager.showPlayerScreen.value)
        app.waitUntil("its chapters are looked for") { chapterReads("at-launch") > 0 }
        signedIn = false

        // Tapped, it's said once, naming the server and the book
        assertEquals(listOf("1 tapped"), alertsAfterPlaying("tapped"))

        // The cloud signs a link even for a file it doesn't have: signing in still helps…
        assertEquals(listOf("1 in-the-cloud-only-by-name"), alertsAfterPlaying("in-the-cloud-only-by-name"))
        // …but not when the phone couldn't reach the cloud
        assertEquals(listOf("error"), alertsAfterPlaying("cloud-unreachable"))

        // A file this user may not open isn't the sign-in either
        assertEquals(listOf("error"), alertsAfterPlaying("forbidden"))

        // Added on another phone, whose server isn't set up on this one: the cloud's link for it has no file either
        assertEquals(listOf("connect https://elsewhere.example.com for on-another-phone"), alertsAfterPlaying("on-another-phone"))
        // …unless the phone couldn't reach the cloud: it may have one then, as a volume's files do after an upload
        assertEquals(listOf("error"), alertsAfterPlaying("cloud-unreachable-elsewhere"))

        // Added before Home moved, so at another address. While its session is over, it's the sign-in that's missing…
        assertEquals(listOf("1 added-before-it-moved"), alertsAfterPlaying("added-before-it-moved"))
        // …and signed in again, it plays from there. Seen as it starts: the sound runs ahead, and it may be over in a moment
        signedIn = true
        app.play("added-before-it-moved")
        app.waitUntil("it plays") { app.isPlaying("added-before-it-moved") }
        assertNull(PlaybackManager.expiredStream.value)
        assertNull(PlaybackManager.missingExternalServer.value)
        assertTrue(file("added-before-it-moved")!!.path!!.startsWith("/home/"))
    }

    /** Everything said for one tap, each closed as soon as it's up, as someone quick does */
    private fun alertsAfterPlaying(uuid: String): List<String> {
        val alerts = mutableListOf<String>()
        app.play(uuid)
        app.idle(6_000) {
            PlaybackManager.expiredStream.value?.let { alerts += "${it.serverId} ${it.bookUuid}"; PlaybackManager.clearExpiredStream() }
            PlaybackManager.missingExternalServer.value?.let {
                alerts += "connect ${it.address} for ${it.bookUuid}"
                PlaybackManager.clearMissingExternalServer()
            }
            PlaybackManager.playbackError.value?.let { alerts += "error"; PlaybackManager.clearPlaybackError() }
            false
        }
        return alerts
    }

    /** The chapters are read in pieces with both ends given; the player asks for the file from a point on */
    private fun chapterReads(uuid: String) = synchronized(requests) {
        requests.count { "/$uuid/file" in it.path!! && it.getHeader("Range").orEmpty().matches(Regex("bytes=\\d+-\\d+")) }
    }

    /** The request for a book's file, from its server or the cloud */
    private fun file(uuid: String) = synchronized(requests) { requests.lastOrNull { "/$uuid" in it.path!! && "file" in it.path!! } }

    private fun start(lastPlayed: String) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.requestUrl!!.encodedPath
                val book = path.substringAfter("/api/items/", "").substringBefore('/')
                return when {
                    path.startsWith("/cloud/file/cloud-unreachable") -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    path == "/v1/library" -> cloudLink(request.requestUrl!!.queryParameter("relativePath")!!.removeSuffix(".m4b"))
                    path.startsWith("/home/") && book in expired && !signedIn -> MockResponse().setResponseCode(401)
                    book in elsewhere -> MockResponse().setResponseCode(404)
                    path.endsWith("/file/1") && book == "forbidden" -> MockResponse().setResponseCode(403)
                    path.endsWith("/file/1") -> MockResponse().setBody(Buffer().write(PlaybackTestApp.streamedSound))
                    book.isNotEmpty() -> MockResponse().setBody(PlaybackTestApp.expandedItem(book))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        app.setUp(cloudUrl = server.url("/cloud/").toString())
        val home = server.url("/home/").toString()
        runBlocking {
            app.database.externalServerDao().insertServer(
                ExternalServerEntity(id = 1, name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = home, token = "token")
            )
        }
        (expired + "forbidden" - "added-before-it-moved").forEach { app.addStreamed(it, at = 700.0, serverUrl = home, played = true) }
        (elsewhere + "added-before-it-moved").forEach { app.addStreamed(it, at = 700.0, serverUrl = "https://elsewhere.example.com") }
        app.start(lastPlayed)
    }

    private fun cloudLink(book: String) =
        if (book !in listOf("at-launch", "in-the-cloud-only-by-name", "cloud-unreachable", "on-another-phone", "cloud-unreachable-elsewhere")) MockResponse().setResponseCode(404)
        else MockResponse().setBody(
            """{"content":[{"uuid":"$book","relativePath":"$book.m4b","title":"$book","url":"${server.url("/cloud/file/$book")}"}]}"""
        )
}
