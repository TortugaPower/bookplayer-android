package com.tortugapower.audiobookplayer.service

import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/** A book of a Jellyfin server saved at an address at home and at one outside, with the real player ([PlaybackTestApp]) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], instrumentedPackages = ["jellyfin.addresses"]) // its own PlaybackManager (PlaybackTestApp)
class JellyfinAddressesTest {
    private val app = PlaybackTestApp()
    private val server = MockWebServer()

    /** The address it answers at from where the phone is. Another device is at the other one. */
    @Volatile private var at = "home"
    private val files = Collections.synchronizedList(mutableListOf<RecordedRequest>())

    @After fun tearDown() = server.shutdown()

    @Test fun playedAgainAfterLeavingHomeItGoesOnFromOutside() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                if (path.endsWith("/Items/book/Download")) files += request
                return when {
                    !path.startsWith("/$at/") -> MockResponse().setResponseCode(404)
                    path.endsWith("/System/Info/Public") -> MockResponse().setBody("""{"Id":"guid"}""")
                    else -> MockResponse().setBody(Buffer().write(PlaybackTestApp.streamedSound))
                }
            }
        }
        server.start()
        app.setUp(cloudUrl = server.url("/cloud/").toString())
        runBlocking {
            for (name in listOf("home", "outside")) {
                app.database.externalServerDao().insertServer(
                    ExternalServerEntity(
                        name = name, type = ExternalServiceType.JELLYFIN, url = server.url("/$name").toString(),
                        token = "token", stableId = "guid", userId = "u1",
                    )
                )
            }
            app.database.libraryDao().insertItemWithExternalResource(
                LibraryItemEntity(uuid = "book", title = "book", duration = 1_000.0, currentTime = 700.0, relativePath = "book.wav", type = ItemType.BOOK),
                ExternalResourceEntity(providerName = "jellyfin", providerId = "book", syncStatus = "stream", libraryItemUuid = "book", hostId = "guid"),
            )
        }
        app.start(lastPlayed = null)

        app.play("book")
        app.waitUntil("it plays") { app.isPlaying("book") }
        assertEquals("/home/Items/book/Download", files.last().path)

        at = "outside"
        app.service.real.run { stop(); prepare() } // its stream breaks off
        app.waitUntil("it fails") { app.service.real.playerError != null }
        app.idle(300)
        PlaybackManager.play()
        app.waitUntil("it plays from outside") { files.last().path == "/outside/Items/book/Download" && app.isPlaying("book") }
    }
}
