package com.tortugapower.audiobookplayer.logic

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.logic.ExternalServerSaver.SignIn
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.TokenCipher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pins the persistence half of sign-in against a real in-memory Room: fresh rows insert, the same
 * account replaces its row keeping id / library choice / stable id, a moved server updates the
 * re-auth origin row, and only AudiobookShelf reports a stale token to revoke.
 */
@RunWith(RobolectricTestRunner::class)
class ExternalServerSaverTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var repository: ExternalServerRepository

    /** The Keystore isn't available on the JVM; a pass-through cipher keeps the test on the repository's real code path. */
    private object PlainCipher : TokenCipher {
        override fun encrypt(plaintext: String) = plaintext
        override fun decrypt(stored: String) = stored
    }

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repository = ExternalServerRepository(db.externalServerDao(), PlainCipher)
    }

    @After fun tearDown() = db.close()

    private fun signIn(
        type: ExternalServiceType = ExternalServiceType.AUDIOBOOKSHELF,
        url: String = "https://abs.example.com",
        username: String? = "gianni",
        token: String? = "tok-1",
        userId: String? = "u1",
        stableId: String? = "srv-1",
        replacingId: Long? = null,
        headers: Map<String, String>? = null,
    ) = SignIn(type, "Home", url, username, token, headers, stableId, userId, replacingId)

    private fun rows() = runBlocking { repository.allServers.first() }

    @Test fun `a new server inserts and comes back with its id`() = runBlocking {
        val result = ExternalServerSaver.save(repository, signIn(headers = mapOf("CF-Access-Client-Id" to "abc")))
        assertNotEquals(0L, result.server.id)
        assertNull(result.staleTokenToRevoke)
        val stored = rows().single()
        assertEquals(result.server.id, stored.id)
        assertEquals("u1", stored.userId)
        assertEquals(mapOf("CF-Access-Client-Id" to "abc"), stored.customHeaders)
    }

    @Test fun `re-auth of the same account replaces the row and keeps id, library and stable id`() = runBlocking {
        val first = ExternalServerSaver.save(repository, signIn(token = "old")).server
        repository.updateServer(first.copy(selectedLibraryId = "lib-7"))

        val result = ExternalServerSaver.save(repository, signIn(token = "new", stableId = null))

        val stored = rows().single()
        assertEquals(first.id, stored.id)
        assertEquals("new", stored.token)
        assertEquals("lib-7", stored.selectedLibraryId)
        assertEquals("a failed info call must not wipe a captured stable id", "srv-1", stored.stableId)
        assertEquals("old", result.staleTokenToRevoke?.token)
    }

    @Test fun `a different account on the same server forks`() = runBlocking {
        ExternalServerSaver.save(repository, signIn())
        ExternalServerSaver.save(repository, signIn(username = "other", userId = "u2"))
        assertEquals(2, rows().size)
    }

    @Test fun `a moved server updates the origin row instead of orphaning it`() = runBlocking {
        val origin = ExternalServerSaver.save(repository, signIn(url = "https://old.example.com")).server

        ExternalServerSaver.save(repository, signIn(url = "https://moved.example.com", replacingId = origin.id))

        val stored = rows().single()
        assertEquals(origin.id, stored.id)
        assertEquals("https://moved.example.com", stored.url)
    }

    @Test fun `jellyfin never reports a stale token to revoke on re-auth`() = runBlocking {
        ExternalServerSaver.save(repository, signIn(type = ExternalServiceType.JELLYFIN, token = "old"))
        val result = ExternalServerSaver.save(repository, signIn(type = ExternalServiceType.JELLYFIN, token = "new"))
        assertNull(result.staleTokenToRevoke)
        assertEquals("new", rows().single().token)
    }

    @Test fun `an unchanged token is not reported for revocation`() = runBlocking {
        ExternalServerSaver.save(repository, signIn(token = "same"))
        val result = ExternalServerSaver.save(repository, signIn(token = "same"))
        assertNull(result.staleTokenToRevoke)
    }

    // MARK: - AudiobookShelf sessions (2.26+)

    private class MemoryStore : AbsSessionStore {
        var kept: Map<Long, AbsSession> = emptyMap()
        override suspend fun read(): Map<Long, AbsSession?> = kept
        override suspend fun write(serverId: Long, session: AbsSession?) {
            kept = if (session == null) kept - serverId else kept + (serverId to session)
        }
    }

    private fun sessions(store: AbsSessionStore) =
        AbsSessions(store, servers = { null }, refresher = { _, _, _ -> error("no refresh here") })

    @Test fun `a sign-in with a refresh token keeps its session apart from the row`() = runBlocking {
        val store = MemoryStore()
        val saved = ExternalServerSaver.save(repository, signIn(token = "access-1").copy(refreshToken = "refresh-1"), sessions(store)).server
        assertEquals(AbsSession("https://abs.example.com", "u1", "access-1", "refresh-1"), store.kept[saved.id])
        assertEquals("the row keeps the token it signed in with", "access-1", rows().single().token)
    }

    @Test fun `a re-auth ends the session it replaced with that session's tokens`() = runBlocking {
        val store = MemoryStore()
        val sessions = sessions(store)
        val first = ExternalServerSaver.save(repository, signIn(token = "access-1").copy(refreshToken = "refresh-1"), sessions).server
        // Refreshed since: the session holds a newer pair than the row
        store.kept = mapOf(first.id to AbsSession("https://abs.example.com", "u1", "access-2", "refresh-2"))
        val fresh = sessions(store)

        val result = ExternalServerSaver.save(repository, signIn(token = "access-3").copy(refreshToken = "refresh-3"), fresh)

        assertEquals("access-2", result.staleTokenToRevoke?.token)
        assertEquals("refresh-2", result.staleRefreshToken)
        assertEquals("refresh-3", store.kept[first.id]?.refreshToken)
    }

    @Test fun `a removal deletes the session and the row, and hands back the session's tokens to end`() = runBlocking {
        val store = MemoryStore()
        val sessions = sessions(store)
        val saved = ExternalServerSaver.save(repository, signIn(token = "access-1").copy(refreshToken = "refresh-1"), sessions).server
        store.kept = mapOf(saved.id to AbsSession("https://abs.example.com", "u1", "access-2", "refresh-2"))

        val removal = ExternalServerSaver.delete(repository, saved, sessions(store))

        assertTrue(rows().isEmpty())
        assertTrue(store.kept.isEmpty())
        assertEquals("access-2", removal.server.token)
        assertEquals("refresh-2", removal.refreshToken)
    }

    @Test fun `a sign-in without a refresh token leaves no session`() = runBlocking {
        val store = MemoryStore()
        val sessions = sessions(store)
        val first = ExternalServerSaver.save(repository, signIn(token = "access-1").copy(refreshToken = "refresh-1"), sessions).server
        val result = ExternalServerSaver.save(repository, signIn(token = "legacy"), sessions)
        assertNull(store.kept[first.id])
        assertEquals("refresh-1", result.staleRefreshToken)
    }

    @Test fun `blank usernames are stored as null`() = runBlocking {
        val saved = ExternalServerSaver.save(repository, signIn(username = "  ")).server
        assertNull(saved.username)
        assertNull(rows().single().username)
    }

    @Test fun `legacy rows without a user id are still matched by username`() = runBlocking {
        db.externalServerDao().insertServer(
            ExternalServerEntity(name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://abs.example.com", username = "gianni", token = "old")
        )
        ExternalServerSaver.save(repository, signIn(token = "new"))
        val stored = rows().single()
        assertEquals("new", stored.token)
        assertEquals("the account id is captured on the way through", "u1", stored.userId)
    }
}
