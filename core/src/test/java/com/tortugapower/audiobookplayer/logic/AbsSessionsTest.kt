package com.tortugapower.audiobookplayer.logic

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.network.SessionExpiredException
import com.tortugapower.audiobookplayer.network.SessionRefreshFailedException
import com.tortugapower.audiobookplayer.network.services.AbsRefresh
import com.tortugapower.audiobookplayer.network.services.AudiobookshelfService
import com.tortugapower.audiobookplayer.repository.ExternalLibraryRepository
import com.tortugapower.audiobookplayer.repository.TokenCipher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * AudiobookShelf 2.26+ sessions (iOS parity) against a fake ABS server: a token is refreshed only when it's about to
 * expire, one refresh per session however many callers, what each refresh answer does to the session, a 401 asked once
 * more, and headers built before a refresh getting the current token.
 */
class AbsSessionsTest {

    @get:Rule val folder = TemporaryFolder()

    private val server = MockWebServer()
    private val requests: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())

    /** What `/auth/refresh` answers; the default hands out the next pair */
    private var refreshAnswer: () -> MockResponse = { pair(jwt(USER, nowSeconds() + 3600), "refresh-2") }
    /** What `/api/libraries` answers, in turn */
    private val libraryAnswers = ArrayDeque<MockResponse>()

    private var now = 1_800_000_000_000L
    private fun nowSeconds() = now / 1000

    private lateinit var store: MemoryStore
    private lateinit var connection: ExternalServerEntity
    private lateinit var sessions: AbsSessions

    private class MemoryStore(var kept: Map<Long, AbsSession> = emptyMap()) : AbsSessionStore {
        val written = mutableListOf<Long>()
        val writes get() = written.size
        var failReads = false
        var failWrites = 0
        /** Entries kept that can't be opened */
        val unreadable = mutableSetOf<Long>()
        override suspend fun read(): Map<Long, AbsSession?> {
            if (failReads) throw IllegalStateException("unreadable")
            return kept + unreadable.associateWith { null }
        }
        override suspend fun write(serverId: Long, session: AbsSession?) {
            if (failWrites > 0) {
                failWrites--
                throw java.io.IOException("No space left on device")
            }
            written += serverId
            unreadable -= serverId
            kept = if (session == null) kept - serverId else kept + (serverId to session)
        }
    }

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return when (request.path) {
                    "/abs/auth/refresh" -> refreshAnswer()
                    "/abs/api/libraries" -> libraryAnswers.removeFirstOrNull() ?: MockResponse().setResponseCode(500)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        // A base path, as a server behind a reverse proxy has
        val url = server.url("/abs/").toString()
        connection = ExternalServerEntity(
            id = 7, name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = url, username = "gianni",
            token = "saved-at-sign-in", customHeaders = mapOf("CF-Access-Client-Id" to "cf"), userId = USER,
        )
        store = MemoryStore()
        sessions = AbsSessions(
            store = store,
            servers = { id -> connection.takeIf { it.id == id } },
            refresher = { u, r, h -> AudiobookshelfService().refreshSession(u, r, h) },
            now = { now },
        )
        AbsSessions.install(sessions)
    }

    @After fun tearDown() {
        AbsSessions.install(null)
        server.shutdown()
    }

    private fun signIn(access: String, refresh: String = "refresh-1") =
        runBlocking { sessions.signedIn(connection.id, connection.url, USER, access, refresh) }

    private fun refreshes() = requests.filter { it.path == "/abs/auth/refresh" }

    // MARK: - Tokens

    @Test fun `a token that's still good is sent as is`() = runBlocking {
        val good = jwt(USER, nowSeconds() + 3600)
        signIn(good)
        assertEquals(good, sessions.tokenFor(connection))
        assertTrue("no refresh for a token with an hour left", refreshes().isEmpty())
    }

    @Test fun `a token about to expire is refreshed first and the rotated pair is saved`() = runBlocking {
        signIn(jwt(USER, nowSeconds() + 4 * 60))
        val fresh = jwt(USER, nowSeconds() + 3600)
        refreshAnswer = { pair(fresh, "refresh-2") }

        assertEquals(fresh, sessions.tokenFor(connection))

        val refresh = refreshes().single()
        assertEquals("POST", refresh.method)
        assertEquals("refresh-1", refresh.getHeader("x-refresh-token"))
        assertEquals("the server's custom headers ride along", "cf", refresh.getHeader("CF-Access-Client-Id"))
        assertEquals(AbsSession(connection.url, USER, fresh, "refresh-2"), store.kept[connection.id])
    }

    /** A server issuing 2-minute tokens (ACCESS_TOKEN_EXPIRY=120): a new one isn't refreshed on every request */
    @Test fun `a short-lived token is refreshed in the last quarter of its life`() = runBlocking {
        val issued = nowSeconds()
        signIn(jwt(USER, issued + 120, iat = issued))
        assertNotNull(sessions.tokenFor(connection))
        assertTrue("a fresh 2-minute token is sent as is", refreshes().isEmpty())

        now += 100_000 // 20 s left
        sessions.tokenFor(connection)
        assertEquals(1, refreshes().size)
    }

    @Test fun `concurrent callers share one refresh`() = runBlocking {
        signIn(jwt(USER, nowSeconds() + 60))
        val fresh = jwt(USER, nowSeconds() + 3600)
        refreshAnswer = { pair(fresh, "refresh-2").setBodyDelay(300, TimeUnit.MILLISECONDS) }

        val tokens = (1..5).map { async(Dispatchers.Default) { sessions.tokenFor(connection) } }.awaitAll()

        assertEquals(List(5) { fresh }, tokens)
        assertEquals(1, refreshes().size)
    }

    @Test fun `a refresh the server refuses ends the session and keeps the old token`() = runBlocking {
        val old = jwt(USER, nowSeconds() + 60)
        signIn(old)
        refreshAnswer = { MockResponse().setResponseCode(401) }

        assertEquals("the request's own 401 then says sign in again", old, sessions.tokenFor(connection))
        assertNull(store.kept[connection.id])
    }

    @Test fun `a refresh that fails otherwise keeps the session for the next try`() = runBlocking {
        val old = jwt(USER, nowSeconds() + 60)
        signIn(old)
        refreshAnswer = { MockResponse().setResponseCode(502) }
        assertEquals(old, sessions.tokenFor(connection))
        assertEquals("refresh-1", store.kept[connection.id]?.refreshToken)

        now += AbsSessions.RETRY_PAUSE_MS
        server.shutdown()
        assertEquals(old, sessions.tokenFor(connection))
        assertEquals("unreachable keeps it too", "refresh-1", store.kept[connection.id]?.refreshToken)
    }

    /** While the server is down, requests don't each wait out a refresh of their own */
    @Test fun `no refresh is sent for a while after one failed`() = runBlocking {
        val old = jwt(USER, nowSeconds() + 60)
        signIn(old)
        refreshAnswer = { MockResponse().setResponseCode(502) }
        assertEquals(old, sessions.tokenFor(connection))
        assertEquals(old, sessions.tokenFor(connection))
        assertEquals("one refresh within the pause", 1, refreshes().size)

        now += AbsSessions.RETRY_PAUSE_MS
        val fresh = jwt(USER, nowSeconds() + 3600)
        refreshAnswer = { pair(fresh, "refresh-2") }
        assertEquals("tried again after it", fresh, sessions.tokenFor(connection))
        assertEquals(2, refreshes().size)
    }

    @Test fun `a re-auth isn't held back by its old session's failed refresh`() = runBlocking {
        signIn(jwt(USER, nowSeconds() + 60))
        refreshAnswer = { MockResponse().setResponseCode(502) }
        sessions.tokenFor(connection)

        signIn(jwt(USER, nowSeconds() + 60, "reauth"), "refresh-reauth")
        val fresh = jwt(USER, nowSeconds() + 3600)
        refreshAnswer = { pair(fresh, "refresh-2") }
        assertEquals(fresh, sessions.tokenFor(connection))
    }

    /** Not a signed-out session: a push or a download is retried later, as for a server that didn't answer */
    @Test fun `a 401 whose refresh failed is a retryable failure`() = runBlocking {
        val token = jwt(USER, nowSeconds() + 3600)
        signIn(token)
        refreshAnswer = { MockResponse().setResponseCode(503) }

        for (attempt in 1..2) {
            try {
                sessions.refreshedAfterRejection(connection, token)
                fail("expected the refresh failure")
            } catch (e: SessionRefreshFailedException) {
                assertTrue(e is java.io.IOException)
            }
        }
        assertEquals("the second within the pause sends none", 1, refreshes().size)
        assertEquals("the session stays", "refresh-1", store.kept[connection.id]?.refreshToken)
    }

    @Test fun `a refresh never saves over a session a re-auth replaced meanwhile`() = runBlocking {
        signIn(jwt(USER, nowSeconds() + 60))
        val reauthed = jwt(USER, nowSeconds() + 3600)
        val inFlight = CompletableDeferred<Unit>()
        val raced = AbsSessions(store, { connection }, { _, _, _ ->
            inFlight.await()
            AbsRefresh.Refreshed(jwt(USER, nowSeconds() + 3600, "late"), "refresh-late")
        }, now = { now })
        val call = async(Dispatchers.Default) { raced.tokenFor(connection) }
        // The re-auth lands while the refresh is out
        Thread.sleep(100)
        raced.signedIn(connection.id, connection.url, USER, reauthed, "refresh-reauth")
        inFlight.complete(Unit)

        assertEquals("the caller gets the re-auth's token", reauthed, call.await())
        assertEquals(AbsSession(connection.url, USER, reauthed, "refresh-reauth"), store.kept[connection.id])
    }

    /** The removal's logout carried the refresh token this refresh spent: the pair it got is ended on its own */
    @Test fun `a pair a refresh got after a removal is revoked`() = runBlocking {
        signIn(jwt(USER, nowSeconds() + 60))
        val late = jwt(USER, nowSeconds() + 3600, "late")
        val inFlight = CompletableDeferred<Unit>()
        val revoked = CompletableDeferred<Pair<String, String?>>()
        val raced = AbsSessions(store, { connection }, { _, _, _ ->
            inFlight.await()
            AbsRefresh.Refreshed(late, "refresh-late")
        }, now = { now }, revoker = { _, token, refreshToken, _ -> revoked.complete(token to refreshToken) })
        val call = async(Dispatchers.Default) { raced.tokenFor(connection) }
        Thread.sleep(100)
        raced.removed(connection.id)
        inFlight.complete(Unit)

        call.await()
        assertEquals(late to "refresh-late", withTimeout(5_000) { revoked.await() })
        assertNull("nothing stored", store.kept[connection.id])
    }

    @Test fun `a re-auth during a refresh the server refuses is what the waiting request gets`() = runBlocking {
        val rejected = jwt(USER, nowSeconds() + 3600)
        signIn(rejected)
        val reauthed = jwt(USER, nowSeconds() + 3600, "reauth")
        val inFlight = CompletableDeferred<Unit>()
        val raced = AbsSessions(store, { connection }, { _, _, _ ->
            inFlight.await()
            AbsRefresh.Ended
        }, now = { now })
        val call = async(Dispatchers.Default) { raced.refreshedAfterRejection(connection, rejected) }
        Thread.sleep(100)
        raced.signedIn(connection.id, connection.url, USER, reauthed, "refresh-reauth")
        inFlight.complete(Unit)

        assertEquals("not signed out", reauthed, call.await())
        assertEquals("refresh-reauth", store.kept[connection.id]?.refreshToken)
    }

    @Test fun `a re-auth during a refresh that fails is what the waiting request gets, and isn't paused`() = runBlocking {
        val rejected = jwt(USER, nowSeconds() + 3600)
        signIn(rejected)
        val reauthed = jwt(USER, nowSeconds() + 60, "reauth")
        val inFlight = CompletableDeferred<Unit>()
        var answer: AbsRefresh = AbsRefresh.Failed
        val raced = AbsSessions(store, { connection }, { _, _, _ ->
            inFlight.await()
            answer
        }, now = { now })
        val call = async(Dispatchers.Default) { raced.refreshedAfterRejection(connection, rejected) }
        Thread.sleep(100)
        raced.signedIn(connection.id, connection.url, USER, reauthed, "refresh-reauth")
        inFlight.complete(Unit)

        assertEquals("not a failure", reauthed, call.await())
        val fresh = jwt(USER, nowSeconds() + 3600, "fresh")
        answer = AbsRefresh.Refreshed(fresh, "refresh-2")
        assertEquals("the new session's refresh runs at once", fresh, raced.tokenFor(connection))
    }

    /** A lookup's timeout or a cover scrolled away cancels its caller: the rotated pair is stored all the same */
    @Test fun `a caller cancelled mid-refresh still has the rotated pair stored`() = runBlocking {
        val stale = jwt(USER, nowSeconds() + 60)
        signIn(stale)
        val fresh = jwt(USER, nowSeconds() + 3600)
        val answer = CompletableDeferred<Unit>()
        val slow = AbsSessions(store, { connection }, { _, _, _ ->
            answer.await()
            AbsRefresh.Refreshed(fresh, "refresh-2")
        }, now = { now })

        val caller = async(Dispatchers.Default) { slow.tokenFor(connection) }
        Thread.sleep(100)
        caller.cancel()
        answer.complete(Unit)

        // The next caller joins the refresh still running, or finds its result stored
        assertEquals(fresh, slow.tokenFor(connection))
        assertEquals(AbsSession(connection.url, USER, fresh, "refresh-2"), store.kept[connection.id])
    }

    /** The old refresh token is spent once the server rotated it: a full disk must not leave it the one in use */
    @Test fun `a rotated pair that couldn't be saved is used and saved later`() = runBlocking {
        signIn(jwt(USER, nowSeconds() + 60))
        val fresh = jwt(USER, nowSeconds() + 3600)
        refreshAnswer = { pair(fresh, "refresh-2") }
        store.failWrites = 1

        assertEquals(fresh, sessions.tokenFor(connection))
        assertEquals("not saved yet", "refresh-1", store.kept[connection.id]?.refreshToken)
        assertEquals("no second refresh with the spent token", fresh, sessions.tokenFor(connection))
        assertEquals(1, refreshes().size)
        assertEquals("saved on the next read", "refresh-2", store.kept[connection.id]?.refreshToken)
    }

    @Test fun `a connection without a session keeps its legacy token`() = runBlocking {
        signIn(jwt(USER, nowSeconds() + 3600))
        // A re-auth against a server that returns no refresh token (older than 2.26.0)
        sessions.signedIn(connection.id, connection.url, USER, "legacy-token", null)
        assertNull("no refresh token, no session", store.kept[connection.id])
        assertEquals("saved-at-sign-in", sessions.tokenFor(connection))
        assertNull(sessions.refreshedAfterRejection(connection, "saved-at-sign-in"))
    }

    // MARK: - A request answered 401

    @Test fun `a request answered 401 is refreshed and asked once more`() = runBlocking {
        signIn(jwt(USER, nowSeconds() + 3600))
        val fresh = jwt(USER, nowSeconds() + 3600, "fresh")
        refreshAnswer = { pair(fresh, "refresh-2") }
        libraryAnswers += MockResponse().setResponseCode(401)
        libraryAnswers += MockResponse().setBody("""{"libraries":[{"id":"lib","name":"Books","mediaType":"book"}]}""")

        val libraries = ExternalLibraryRepository().getLibraries(connection)

        assertEquals(listOf("lib"), libraries.map { it.id })
        assertEquals(listOf("/abs/api/libraries", "/abs/auth/refresh", "/abs/api/libraries"), requests.map { it.path })
        assertEquals("Bearer $fresh", requests.last().getHeader("Authorization"))
    }

    @Test fun `a session the server ended still says sign in again`() = runBlocking {
        signIn(jwt(USER, nowSeconds() + 3600))
        refreshAnswer = { MockResponse().setResponseCode(401) }
        libraryAnswers += MockResponse().setResponseCode(401)

        try {
            ExternalLibraryRepository().getLibraries(connection)
            fail("expected the session-expired error")
        } catch (e: SessionExpiredException) {
            // the existing sign-in-again handling
        }
        assertEquals("asked once, refreshed once, never again", listOf("/abs/api/libraries", "/abs/auth/refresh"), requests.map { it.path })
        assertNull(store.kept[connection.id])
    }

    /** What an earlier version saved for a 3.0.0 sign-in (no legacy `token` in the answer): sign in again, not an empty library */
    @Test fun `a connection saved without a token asks to sign in again`() = runBlocking {
        val tokenless = connection.copy(token = null)
        for (installed in listOf(sessions, null)) {
            AbsSessions.install(installed)
            try {
                ExternalLibraryRepository().getLibraries(tokenless)
                fail("expected the session-expired error")
            } catch (e: SessionExpiredException) {
                // the existing sign-in-again handling
            }
        }
        assertTrue("nothing is asked without a token", requests.isEmpty())
    }

    @Test fun `a 401 after another caller refreshed uses the newer token without refreshing again`() = runBlocking {
        val rejected = jwt(USER, nowSeconds() + 3600, "old")
        val newer = jwt(USER, nowSeconds() + 3600, "newer")
        signIn(newer)
        assertEquals(newer, sessions.refreshedAfterRejection(connection, rejected))
        assertTrue(refreshes().isEmpty())
    }

    // MARK: - Headers built earlier

    @Test fun `stale headers for a chapter or a download get the session's current token`() = runBlocking {
        val stale = jwt(USER, nowSeconds() - 600)
        val current = jwt(USER, nowSeconds() + 3600)
        signIn(current)
        val headers = mapOf("Authorization" to "Bearer $stale", "CF-Access-Client-Id" to "cf")

        val fresh = sessions.currentHeaders("${connection.url}api/items/li_1/file/123", headers)

        assertEquals(mapOf("Authorization" to "Bearer $current", "CF-Access-Client-Id" to "cf"), fresh)
    }

    /** The player's stream answered 401 before the clock said the token expired: refreshed, and sent again */
    @Test fun `a stream's rejected headers come back with a refreshed token`() = runBlocking {
        val rejected = jwt(USER, nowSeconds() + 3600)
        signIn(rejected)
        val fresh = jwt(USER, nowSeconds() + 3600, "fresh")
        refreshAnswer = { pair(fresh, "refresh-2") }
        val url = "${connection.url}api/items/li_1/file/123"
        val headers = mapOf("Authorization" to "Bearer $rejected", "CF-Access-Client-Id" to "cf")

        assertEquals(mapOf("Authorization" to "Bearer $fresh", "CF-Access-Client-Id" to "cf"), sessions.headersAfterRejection(url, headers))
        assertEquals(1, refreshes().size)

        refreshAnswer = { MockResponse().setResponseCode(401) }
        assertNull("a session the server ended: the 401 stands", sessions.headersAfterRejection(url, mapOf("Authorization" to "Bearer $fresh")))
        assertNull("a legacy token isn't a session's", sessions.headersAfterRejection(url, mapOf("Authorization" to "Bearer legacy")))
    }

    @Test fun `other servers, other users and legacy tokens are left alone`() = runBlocking {
        signIn(jwt(USER, nowSeconds() + 3600))
        val stale = mapOf("Authorization" to "Bearer ${jwt(USER, nowSeconds() - 600)}")
        assertSame(stale, sessions.currentHeaders("https://elsewhere.example.com/abs/api/items/x", stale))
        assertSame("the same host outside the base path", stale, sessions.currentHeaders(server.url("/other/").toString(), stale))
        val otherUser = mapOf("Authorization" to "Bearer ${jwt("someone-else", nowSeconds() - 600)}")
        assertSame(otherUser, sessions.currentHeaders("${connection.url}api/items/x", otherUser))
        val legacy = mapOf("Authorization" to "Bearer legacy-token")
        assertSame(legacy, sessions.currentHeaders("${connection.url}api/items/x", legacy))
        val jellyfin = mapOf("Authorization" to "MediaBrowser Token=\"abc\"")
        assertSame(jellyfin, sessions.currentHeaders("${connection.url}Items/x", jellyfin))
    }

    // MARK: - Storage

    @Test fun `sessions that can't be read are never saved over`() = runBlocking {
        store.kept = mapOf(connection.id to AbsSession(connection.url, USER, "a", "r"))
        store.failReads = true

        sessions.signedIn(connection.id, connection.url, USER, jwt(USER, nowSeconds() + 3600), "r2")
        sessions.removed(connection.id)

        assertEquals(0, store.writes)
        assertEquals("r", store.kept[connection.id]?.refreshToken)
    }

    /** A lost key or a damaged entry holds back only its own connection, and its next sign-in replaces it */
    @Test fun `an entry that can't be opened is replaced by a sign-in and leaves the others alone`() = runBlocking {
        val other = AbsSession("https://other.example.com/", USER, jwt(USER, nowSeconds() + 3600), "other-refresh")
        store.kept = mapOf(9L to other)
        store.unreadable += connection.id

        assertEquals("its legacy token, as with no session", connection.token, sessions.tokenFor(connection))
        assertEquals(other, sessions.session(9L))

        val access = jwt(USER, nowSeconds() + 3600)
        assertNull("nothing to end on the server", sessions.signedIn(connection.id, connection.url, USER, access, "refresh-new"))
        assertEquals(AbsSession(connection.url, USER, access, "refresh-new"), store.kept[connection.id])
        assertEquals(access, sessions.tokenFor(connection))
        assertEquals("only the signed-in connection is written", listOf(connection.id), store.written)
        assertEquals(other, store.kept[9L])
    }

    @Test fun `removing a connection deletes its entry that can't be opened`() = runBlocking {
        store.unreadable += connection.id
        assertNull(sessions.removed(connection.id))
        assertTrue(store.unreadable.isEmpty())
        assertEquals(listOf(connection.id), store.written)
    }

    @Test fun `a re-auth returns the session it replaced and a removal the one it removed`() = runBlocking {
        signIn(jwt(USER, nowSeconds() + 3600), "refresh-1")
        val replaced = sessions.signedIn(connection.id, connection.url, USER, jwt(USER, nowSeconds() + 3600, "b"), "refresh-2")
        assertEquals("refresh-1", replaced?.refreshToken)
        assertEquals("refresh-2", sessions.removed(connection.id)?.refreshToken)
        assertTrue(store.kept.isEmpty())
    }

    @Test fun `the DataStore keeps sessions sealed and tells an unreadable value from none`() = runBlocking {
        var opens = true
        val cipher = object : TokenCipher {
            override fun encrypt(plaintext: String) = "sealed:" + plaintext.reversed()
            override fun decrypt(stored: String) = if (opens) stored.removePrefix("sealed:").reversed() else ""
        }
        val scope = CoroutineScope(Dispatchers.IO + Job())
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { folder.newFile("abs.preferences_pb").also { it.delete() } }
        val disk = DataStoreAbsSessionStore(dataStore, cipher)
        assertEquals(emptyMap<Long, AbsSession>(), disk.read())

        val three = AbsSession("https://abs.example.com/", USER, "access", "refresh")
        val four = AbsSession("https://abs.example.com/", "usr_2", "access-2", "refresh-2")
        disk.write(3L, three)
        disk.write(4L, four)
        assertEquals(mapOf(3L to three, 4L to four), disk.read())

        opens = false
        assertEquals("kept, but not openable: not the same as none", mapOf(3L to null, 4L to null), disk.read())

        opens = true
        disk.write(4L, null)
        assertEquals(mapOf(3L to three), disk.read())
        scope.cancel()
    }

    /** OkHttp keeps every header but Authorization across a redirect to another host: the refresh token stays home */
    @Test fun `a refresh token never follows a redirect to another host`() = runBlocking {
        val elsewhere = MockWebServer()
        elsewhere.start()
        try {
            refreshAnswer = { MockResponse().setResponseCode(307).setHeader("Location", elsewhere.url("/login").toString()) }
            elsewhere.enqueue(MockResponse().setResponseCode(401))

            val outcome = AudiobookshelfService().refreshSession(connection.url, "refresh-1", null)

            assertEquals("the login host's 401 doesn't end the session", AbsRefresh.Failed, outcome)

            assertEquals("sent to the server itself", "refresh-1", refreshes().single().getHeader("x-refresh-token"))
            assertNull("not to the host it redirected to", elsewhere.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("x-refresh-token"))
        } finally {
            elsewhere.shutdown()
        }
    }

    @Test fun `jwt claims are read without a signature check`() {
        val token = jwt(USER, 1_900_000_000)
        assertEquals(1_900_000_000_000L, Jwt.expiresAtMs(token))
        assertEquals(USER, Jwt.userId(token))
        assertNull(Jwt.expiresAtMs("legacy-token"))
        assertNull(Jwt.userId("a.b.c"))
        assertFalse(Jwt.userId("x.${b64("""{"type":"access"}""")}.y") != null)
    }

    companion object {
        private const val USER = "usr_1"

        private fun b64(json: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())

        /** An ABS access token: `userId`, `type` and `exp` (the signature isn't checked) */
        fun jwt(userId: String, exp: Long, nonce: String = "", iat: Long? = null) =
            "${b64("""{"alg":"HS256","typ":"JWT"}""")}.${b64("""{"userId":"$userId","type":"access","exp":$exp,${iat?.let { "\"iat\":$it," } ?: ""}"n":"$nonce"}""")}.sig"

        private fun pair(access: String, refresh: String) =
            MockResponse().setBody("""{"user":{"id":"$USER","username":"gianni","accessToken":"$access","refreshToken":"$refresh"}}""")
    }
}
