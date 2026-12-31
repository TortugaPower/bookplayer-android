package com.tortugapower.audiobookplayer.logic

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.network.SessionExpiredException
import com.tortugapower.audiobookplayer.network.services.JellyfinService
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

/**
 * Pins the one source of a media server's token: renewed before it expires, once however many ask, saved as soon as
 * the server answers, and "sign in again" only when the server said the session is over.
 */
@RunWith(RobolectricTestRunner::class)
class MediaServerSessionsTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var servers: ExternalServerRepository
    private lateinit var sessions: MediaServerSessions
    private val web = MockWebServer()
    private val good = jwt("first", expiresInMinutes = 60)
    private val expiring = jwt("first", expiresInMinutes = 4)
    private val abs = AbsTestServer(accessToken = good, refreshToken = "r1")

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        servers = ExternalServerRepository(db.externalServerDao(), PlainCipher)
        sessions = MediaServerSessions(servers)
        web.dispatcher = abs
        web.start()
    }

    @After fun tearDown() {
        web.shutdown()
        db.close()
    }

    private suspend fun save(
        token: String,
        refreshToken: String? = "r1",
        url: String = web.url("/").toString(),
        type: ExternalServiceType = ExternalServiceType.AUDIOBOOKSHELF,
    ) = servers.saveServer(ExternalServerEntity(name = "Home", type = type, url = url, token = token, refreshToken = refreshToken))

    /** Sends one request the way the services do, and returns the token it went through with */
    private suspend fun send(id: Long): String = sessions.send(id) { server ->
        val request = Request.Builder().url(web.url("/api/libraries")).header("Authorization", "Bearer ${server.token}").build()
        OkHttpClient().newCall(request).execute().use { if (it.code == 401) throw SessionExpiredException() }
        server.token!!
    }

    private suspend fun expired(id: Long): SessionExpiredException? =
        try { send(id); null } catch (e: SessionExpiredException) { e }

    @Test fun `a token with time left goes out as it is`() = runBlocking {
        assertEquals(good, send(save(good)))
        assertTrue(abs.refreshes.isEmpty())
    }

    @Test fun `a token about to expire is renewed before it's used, and the new pair saved`() = runBlocking {
        val id = save(expiring)

        val sent = send(id)

        assertEquals(abs.accessToken, sent)
        assertEquals("r1", abs.refreshes.single().getHeader("x-refresh-token"))
        val saved = servers.getServerById(id)!!
        assertEquals(abs.accessToken, saved.token)
        assertEquals("r1+", saved.refreshToken)
        assertEquals("nothing went out with the old one", 1, abs.seen("/api/libraries").size)
    }

    // A refresh token works once: a second refresh with it could end the session.
    @Test fun `callers share one refresh`() = runBlocking {
        val id = save(expiring)
        abs.refreshDelayMs = 200

        val tokens = List(8) { async(kotlinx.coroutines.Dispatchers.IO) { send(id) } }.awaitAll()

        assertEquals(setOf(abs.accessToken), tokens.toSet())
        assertEquals(1, abs.refreshes.size)
    }

    // Playback gives a lookup 5 s; the server has already replaced the pair by then.
    @Test fun `a caller that stops waiting doesn't end the refresh`() = runBlocking {
        val id = save(expiring)
        abs.refreshDelayMs = 300

        assertNull(withTimeoutOrNull(50) { send(id) })

        withTimeout(5_000) { while (servers.getServerById(id)!!.refreshToken != "r1+") delay(20) }
        assertEquals(abs.accessToken, send(id))
        assertEquals(1, abs.refreshes.size)
    }

    // The server's clock can be ahead of the phone's.
    @Test fun `a refused token is replaced and the request sent once more`() = runBlocking {
        val id = save(jwt("refused", expiresInMinutes = 60))

        val sent = send(id)

        assertEquals(abs.accessToken, sent)
        assertEquals(2, abs.seen("/api/libraries").size)
        assertEquals(1, abs.refreshes.size)
    }

    @Test fun `a request refused twice isn't sent a third time`() = runBlocking {
        val id = save(good)
        abs.answer = { MockResponse().setResponseCode(401) }

        assertNotNull(expired(id))

        assertEquals(2, abs.seen("/api/libraries").size)
        assertEquals("the session itself is fine", "r1+", servers.getServerById(id)!!.refreshToken)
    }

    @Test fun `only a refresh the server refuses ends the session`() = runBlocking {
        val id = save(jwt("old", expiresInMinutes = -60))
        abs.refreshStatus = 401

        assertEquals(id, expired(id)!!.serverId)
        assertNull(servers.getServerById(id)!!.refreshToken)
        // Known from then on without asking
        assertNotNull(expired(id))
        assertEquals(1, web.requestCount)
    }

    @Test fun `a server that's failing keeps the session for later`() = runBlocking {
        val id = save(jwt("old", expiresInMinutes = -60))
        abs.refreshStatus = 503

        val error = runCatching { send(id) }.exceptionOrNull()

        assertTrue("$error", error is IOException && error !is SessionExpiredException)
        abs.refreshStatus = 200
        val sent = send(id)
        assertEquals(abs.accessToken, sent)
    }

    @Test fun `a token still good for a few minutes goes out when it can't be renewed`() = runBlocking {
        val id = save(expiring)
        abs.alsoGood += expiring
        abs.refreshStatus = 503

        assertEquals(expiring, send(id))
    }

    @Test fun `a sign-in made during a refresh stands`() = runBlocking {
        val id = save(expiring)
        val fresh = jwt("signed-in-again", expiresInMinutes = 60)
        abs.alsoGood += fresh
        abs.onRefresh = { runBlocking { servers.updateServer(id) { it.copy(token = fresh, refreshToken = "other") } } }

        assertEquals(fresh, send(id))

        assertEquals("other", servers.getServerById(id)!!.refreshToken)
    }

    @Test fun `a server removed during a refresh doesn't come back`() = runBlocking {
        val id = save(expiring)
        abs.onRefresh = { runBlocking { servers.deleteServer(servers.getServerById(id)!!) } }

        assertFalse(runCatching { send(id) }.exceptionOrNull() is SessionExpiredException)

        assertNull(servers.getServerById(id))
    }

    // A server from before 2.26.0, updated to 3.0.0.
    @Test fun `a refused token with no session asks to sign in`() = runBlocking {
        val id = save("legacy", refreshToken = null)

        assertNotNull(expired(id))

        assertTrue(abs.refreshes.isEmpty())
        abs.accessToken = "legacy"
        assertEquals("one that never expires goes out as it is", "legacy", send(id))
    }

    // MARK: - a Jellyfin server saved at several addresses

    /** A row of the Jellyfin that's at [address] too, which [abs] stands in for: only [AbsTestServer.accessToken] is good */
    private suspend fun saveJellyfin(address: String, token: String, userId: String = "u1") = servers.saveServer(
        ExternalServerEntity(name = address, type = ExternalServiceType.JELLYFIN, url = web.url("/$address").toString(), token = token, stableId = "guid", userId = userId)
    )

    private suspend fun tokens() = servers.allServers.first().associate { it.name to it.token }

    /** Signing in again at one address ended the sign-in of the others */
    @Test fun `a refused Jellyfin token is replaced by the other address's, in that row only`() = runBlocking {
        abs.accessToken = "new"
        val home = saveJellyfin("home", "old")
        saveJellyfin("outside", "new")
        saveJellyfin("tunnel", "old")

        assertEquals("new", send(home))

        assertEquals(mapOf("home" to "new", "outside" to "new", "tunnel" to "old"), tokens())
        assertEquals(2, web.requestCount)
        send(home)
        assertEquals("known from then on", 3, web.requestCount)
    }

    /** A copy of the server on another machine has its id, and its users', but not its later sign-ins. Or it's another device */
    @Test fun `a refused Jellyfin token whose replacement is refused too is a session that's over`() = runBlocking {
        val copy = saveJellyfin("copy", "old")
        saveJellyfin("home", "new")

        assertNotNull(expired(copy))

        assertEquals(2, web.requestCount)
        assertEquals("each keeps its own: it may be good elsewhere", mapOf("copy" to "old", "home" to "new"), tokens())
    }

    @Test fun `a refused Jellyfin token with no other to try is a session that's over`() = runBlocking {
        abs.accessToken = "new"
        val home = saveJellyfin("home", "old")
        saveJellyfin("outside", "old")
        saveJellyfin("theirs", "new", userId = "u2")

        assertEquals(home, expired(home)!!.serverId)

        assertEquals(1, web.requestCount)
        assertEquals(mapOf("home" to "old", "outside" to "old", "theirs" to "new"), tokens())
    }

    /** AudiobookShelf's rows each have a session of their own */
    @Test fun `an AudiobookShelf's refused token isn't replaced by its other address's`() = runBlocking {
        val home = save("legacy", refreshToken = null)
        val outside = save(good, url = web.url("/outside").toString())
        for (id in listOf(home, outside)) servers.updateServer(id) { it.copy(userId = "u1") }

        assertEquals(home, expired(home)!!.serverId)

        assertEquals("legacy", servers.getServerById(home)!!.token)
    }

    /** Jellyfin keeps a user out at the hours a parent set, and an access proxy anybody, with a good token */
    @Test fun `a Jellyfin 403 doesn't cost the row its token`() = runBlocking {
        val home = saveJellyfin("home", "good")
        saveJellyfin("outside", "old")
        web.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) = MockResponse().setResponseCode(403)
        }

        val error = runCatching { sessions.send(home) { JellyfinService().getLibraries(it.url, it.token!!) } }.exceptionOrNull()

        assertEquals("said as ever", home, (error as SessionExpiredException).serverId)
        assertEquals("good", tokens()["home"])
        assertEquals(1, web.requestCount)
    }

    // ABS ends the session of a refresh_token cookie before the header's: with two accounts, the other one's.
    @Test fun `signing out ends the session by its refresh token and sends no cookie`() = runBlocking {
        val id = save(expiring)
        send(id)

        sessions.end(servers.getServerById(id)!!)

        withTimeout(5_000) { while (abs.seen("/logout").isEmpty()) delay(20) }
        val logout = abs.seen("/logout").single()
        assertEquals("r1+", logout.getHeader("x-refresh-token"))
        assertEquals("Bearer ${abs.accessToken}", logout.getHeader("Authorization"))
        assertTrue(abs.requests.none { it.getHeader("Cookie") != null })
    }

    /** An access proxy whose key ran out redirects to its own login host */
    @Test fun `a refresh that's redirected keeps the refresh token on the server, and the session`() = runBlocking {
        val proxy = MockWebServer().apply { enqueue(MockResponse().setResponseCode(401)); start() }
        web.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                MockResponse().setResponseCode(307).setHeader("Location", proxy.url("/login"))
        }
        val id = save(jwt("over", expiresInMinutes = -5))

        val error = runCatching { send(id) }.exceptionOrNull()

        assertTrue("$error", error is IOException && error !is SessionExpiredException)
        assertNull(proxy.takeRequest().getHeader("x-refresh-token"))
        assertEquals("r1", servers.getServerById(id)!!.refreshToken)
        proxy.shutdown()
    }

    /** Requests go out on OkHttp's threads, where anything but an IOException closes the app */
    @Test fun `a pair that can't be saved, on a full disk, is a failure for now`() = runBlocking {
        val over = save(jwt("over", expiresInMinutes = -5))
        val good = save(expiring, refreshToken = "r2")
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER full BEFORE UPDATE ON external_servers BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END"
        )

        val error = runCatching { send(over) }.exceptionOrNull()

        assertTrue("$error", error is IOException && error !is SessionExpiredException)
        abs.refreshToken = "r2"
        abs.alsoGood += expiring
        assertEquals("a token that's still good is used", expiring, send(good))
    }

    @Test fun `opening the app renews the sessions nothing used for a day`() = runBlocking {
        val unused = save(jwt("unused", expiresInMinutes = -23 * 60, issuedMinutesAgo = 25 * 60))
        val used = save(jwt("used", expiresInMinutes = 30, issuedMinutesAgo = 30), refreshToken = "r2")
        val legacy = save("legacy", refreshToken = null)

        sessions.renewUnused()

        withTimeout(5_000) { while (servers.getServerById(unused)!!.refreshToken != "r1+") delay(20) }
        assertEquals(1, web.requestCount)
        assertEquals("r2", servers.getServerById(used)!!.refreshToken)
        assertEquals("legacy", servers.getServerById(legacy)!!.token)
    }

    @Test fun `a URL finds the saved server it's on`() = runBlocking {
        // Behind one address, whichever was saved last
        val shelf = save("abs", null, "https://home.example.com/abs")
        val jellyfin = save("jf", null, "https://home.example.com", ExternalServiceType.JELLYFIN)

        assertEquals(shelf, sessions.serverFor("https://home.example.com/abs/api/items/1/file/2")!!.id)
        assertEquals(jellyfin, sessions.serverFor("https://home.example.com/Items/1/Download")!!.id)
        assertNull(sessions.serverFor("https://bucket.s3.amazonaws.com/book.m4b?X-Amz-Signature=s"))
        assertNull(sessions.headersFor("https://bucket.s3.amazonaws.com/book.m4b"))
        assertEquals("MediaBrowser Token=\"jf\"", sessions.headersFor("https://home.example.com/Items/1/Download")!!["Authorization"])
    }

    // MARK: - authorizeSavedServers

    private val client by lazy { OkHttpClient.Builder().authorizeSavedServers { sessions }.build() }

    private fun get(url: String, serverId: Long?) =
        client.newCall(Request.Builder().url(url).tag(SavedServer::class.java, serverId?.let(::SavedServer)).build()).execute()

    @Test fun `a tagged request gets the server's headers as it's sent, and another token after a 401`() = runBlocking {
        val id = save(jwt("refused", expiresInMinutes = 60))
        servers.updateServer(id) { it.copy(customHeaders = mapOf("CF-Access-Client-Id" to "cf")) }

        get(web.url("/cover").toString(), id).use { assertEquals("ok", it.body!!.string()) }

        val covers = abs.seen("/cover")
        assertEquals(2, covers.size)
        assertEquals("Bearer ${abs.accessToken}", covers.last().getHeader("Authorization"))
        assertEquals("cf", covers.last().getHeader("CF-Access-Client-Id"))
    }

    @Test fun `a tagged request to a session that's over fails as one`() = runBlocking {
        val id = save(jwt("old", expiresInMinutes = -60))
        abs.refreshStatus = 401

        val error = runCatching { get(web.url("/cover").toString(), id) }.exceptionOrNull()

        assertEquals(id, (error as SessionExpiredException).serverId)
        assertTrue(abs.seen("/cover").isEmpty())
    }

    @Test fun `other requests go out bare`() {
        get(web.url("/anything").toString(), serverId = null).close()
        assertNull(abs.seen("/anything").single().getHeader("Authorization"))
    }
}
