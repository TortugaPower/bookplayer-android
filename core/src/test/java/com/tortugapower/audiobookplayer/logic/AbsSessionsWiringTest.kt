package com.tortugapower.audiobookplayer.logic

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.TokenCipher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Requests built ahead of time get the session's current token: a queued download's headers, and the headers the player
 * registered when the book loaded (chapters and stream sources read them an hour later).
 */
@RunWith(RobolectricTestRunner::class)
class AbsSessionsWiringTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var repository: ExternalServerRepository
    private lateinit var server: ExternalServerEntity
    private val now = 1_800_000_000_000L
    private val current = AbsSessionsTest.jwt("usr_1", now / 1000 + 3600, "current")
    private val stale = AbsSessionsTest.jwt("usr_1", now / 1000 - 600, "stale")

    private object PlainCipher : TokenCipher {
        override fun encrypt(plaintext: String) = plaintext
        override fun decrypt(stored: String) = stored
    }

    private class MemoryStore : AbsSessionStore {
        var kept: Map<Long, AbsSession> = emptyMap()
        override suspend fun read(): Map<Long, AbsSession?> = kept
        override suspend fun write(serverId: Long, session: AbsSession?) {
            kept = if (session == null) kept - serverId else kept + (serverId to session)
        }
    }

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repository = ExternalServerRepository(db.externalServerDao(), PlainCipher)
        val row = ExternalServerEntity(
            name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://abs.example.com/abs/", token = stale, userId = "usr_1",
        )
        server = row.copy(id = repository.saveServer(row))
        val sessions = AbsSessions(MemoryStore(), servers = { repository.getServerById(it) }, refresher = { _, _, _ -> error("no refresh here") }, now = { now })
        sessions.signedIn(server.id, server.url, "usr_1", current, "refresh-1")
        AbsSessions.install(sessions)
    }

    @After fun tearDown() {
        AbsSessions.install(null)
        db.close()
    }

    @Test fun `a queued download gets the session's current token, not the row's`() = runBlocking {
        val resource = ExternalResourceEntity(
            providerName = "audiobookshelf", providerId = "li_1", syncStatus = "stream", processedFile = false,
            libraryItemUuid = "book", hostId = ExternalServiceUtils.canonicalServerKey(server.url),
        )
        val headers = ExternalServiceUtils.downloadHeadersFor(repository, resource, "https://abs.example.com/abs/api/items/li_1/file/12")
        assertEquals("Bearer $current", headers?.get("Authorization"))
    }

    @Test fun `the player's headers registered at load get the current token`() {
        val uri = Uri.parse("https://abs.example.com/abs/api/items/li_1/file/12")
        PlaybackManager.registerHeadersForUri(uri, mapOf("Authorization" to "Bearer $stale"))
        assertEquals("Bearer $current", PlaybackManager.getHeadersForUri(uri)?.get("Authorization"))
    }

    @Test fun `another server's headers are untouched`() {
        val uri = Uri.parse("https://other.example.com/api/items/li_1/file/12")
        PlaybackManager.registerHeadersForUri(uri, mapOf("Authorization" to "Bearer $stale"))
        assertEquals("Bearer $stale", PlaybackManager.getHeadersForUri(uri)?.get("Authorization"))
    }
}
