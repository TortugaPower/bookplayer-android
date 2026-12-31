package com.tortugapower.audiobookplayer.logic

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pins the stable hostId contract in [ExternalServiceUtils.serverForResource]:
 * `hostId := stableId ?: canonicalServerKey(url)`, matched per provider type — stable-id first
 * (case-insensitive), canonical URL key second, and NO other fallback (null feeds the
 * connect-your-server prompt). The removed first-of-type fallback is what silently bound
 * synced-down books to the wrong (or no) server across devices.
 */
@RunWith(RobolectricTestRunner::class)
class ServerResolutionTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var servers: ExternalServerRepository

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        servers = ExternalServerRepository(db.externalServerDao())
    }

    @After fun tearDown() = db.close()

    private fun resource(providerName: String, hostId: String?, syncStatus: String = ExternalResourceEntity.STATUS_STREAM) = ExternalResourceEntity(
        providerName = providerName, providerId = "item-1",
        syncStatus = syncStatus,
        libraryItemUuid = "uuid-1", hostId = hostId,
    )

    private suspend fun save(
        type: ExternalServiceType, url: String, stableId: String?, name: String = "srv"
    ): ExternalServerEntity {
        val entity = ExternalServerEntity(name = name, type = type, url = url, stableId = stableId)
        servers.saveServer(entity)
        return servers.allServers.first().find { it.name == name }!!
    }

    @Test fun `matches by stable id case-insensitively`() = runBlocking {
        save(ExternalServiceType.JELLYFIN, "https://jf.example.com", "ABC-DEF-123")
        val hit = ExternalServiceUtils.serverForResource(servers, resource("jellyfin", "abc-def-123"))
        assertEquals("ABC-DEF-123", hit?.stableId)
    }

    // ABS has no instance id, so two ABS servers on one device are told apart by URL alone.
    @Test fun `two abs servers each resolve their own url-keyed imports`() = runBlocking {
        val home = save(ExternalServiceType.AUDIOBOOKSHELF, "http://10.0.2.2:58378", stableId = null, name = "home")
        val family = save(ExternalServiceType.AUDIOBOOKSHELF, "http://10.0.2.2:58379/", stableId = null, name = "family")
        for (server in listOf(home, family)) {
            val hit = ExternalServiceUtils.serverForResource(
                servers, resource("audiobookshelf", ExternalServiceUtils.stableHostId(server))
            )
            assertEquals(server.id, hit?.id)
        }
    }

    // Imports from 1.1.3 until the fix carry "server-settings", the same value on every ABS server.
    // It names no server, so it resolves to none — even with a single ABS server saved.
    @Test fun `the old abs settings id resolves to no server`() = runBlocking {
        save(ExternalServiceType.AUDIOBOOKSHELF, "https://abs.example.com", stableId = null)
        assertNull(ExternalServiceUtils.serverForResource(servers, resource("audiobookshelf", "server-settings")))
    }

    @Test fun `falls back to canonical url key for guid-less servers`() = runBlocking {
        // Device A imported against this server before it ever reported a GUID: hostId is the
        // canonical key. Device B saved the same URL with a trailing slash and default port.
        save(ExternalServiceType.JELLYFIN, "https://jf.example.com:443/", stableId = null)
        val hit = ExternalServiceUtils.serverForResource(
            servers, resource("jellyfin", "https://jf.example.com")
        )
        assertEquals(ExternalServiceType.JELLYFIN, hit?.type)
    }

    @Test fun `provider type filters candidates before matching`() = runBlocking {
        // Pathological collision: same stableId on servers of both types — the resource's
        // provider decides which is eligible.
        save(ExternalServiceType.JELLYFIN, "https://jf.example.com", "shared-guid", name = "jf")
        save(ExternalServiceType.AUDIOBOOKSHELF, "https://abs.example.com", "shared-guid", name = "abs")
        val hit = ExternalServiceUtils.serverForResource(servers, resource("audiobookshelf", "shared-guid"))
        assertEquals(ExternalServiceType.AUDIOBOOKSHELF, hit?.type)
    }

    @Test fun `no first-of-type fallback - unknown hostId resolves null`() = runBlocking {
        save(ExternalServiceType.AUDIOBOOKSHELF, "https://abs.example.com", "real-guid")
        assertNull(ExternalServiceUtils.serverForResource(servers, resource("audiobookshelf", "other-guid")))
        // Legacy rowid-shaped hostIds are equally unresolvable by design.
        assertNull(ExternalServiceUtils.serverForResource(servers, resource("audiobookshelf", "1")))
        assertNull(ExternalServiceUtils.serverForResource(servers, resource("audiobookshelf", null)))
    }

    @Test fun `stableHostId helper prefers guid over canonical key`() {
        val withGuid = ExternalServerEntity(
            name = "s", type = ExternalServiceType.JELLYFIN, url = "https://jf.example.com/", stableId = "guid-1"
        )
        assertEquals("guid-1", ExternalServiceUtils.stableHostId(withGuid))
        val withoutGuid = withGuid.copy(stableId = null)
        assertEquals("https://jf.example.com", ExternalServiceUtils.stableHostId(withoutGuid))
    }

    // --- the servers to ask for a book ---

    /** Its first saved row, and that server's other addresses with the same user signed in: anybody else's is another account */
    @Test fun `a Jellyfin book's servers are its own at each address of the same user`() {
        fun row(id: Long, stableId: String?, userId: String?, username: String?, type: ExternalServiceType = ExternalServiceType.JELLYFIN) =
            ExternalServerEntity(id = id, name = "s", type = type, url = "https://$id.example.com", stableId = stableId, userId = userId, username = username)
        fun asked(hostId: String, vararg rows: ExternalServerEntity) =
            ExternalServiceUtils.candidates(rows.toList(), ExternalServiceType.JELLYFIN, hostId).map { it.id }
        val home = row(1, "GUID", "u1", "Gianni")

        assertEquals(listOf(1L, 3L), asked("guid", home, row(2, "guid", "u2", "gianni"), row(3, "guid", "u1", "renamed")))
        assertEquals("saved before the app kept user ids", listOf(1L, 2L), asked("guid", home, row(2, "guid", null, " gianni "), row(3, "guid", null, "ana")))
        assertEquals("another server", listOf(1L), asked("guid", home, row(2, "other", "u1", "Gianni"), row(3, null, "u1", "Gianni")))
        assertEquals("another service", listOf(1L), asked("guid", home, row(2, "guid", "u1", "Gianni", ExternalServiceType.AUDIOBOOKSHELF)))
        // Without an id nothing says which other rows are the same server
        assertEquals(listOf(1L), asked("https://1.example.com", home.copy(stableId = null), row(2, null, "u1", "Gianni")))
        assertEquals("a book that carries its address", listOf(2L, 1L), asked("https://2.example.com", home, row(2, "guid", "u1", "Gianni")))
        assertEquals("never a guess", emptyList<Long>(), asked("another", home))
    }

    // --- the connect-your-server prompt decision ---

    private val home = "http://192.168.1.10:13378"

    private fun prompt(
        resource: ExternalResourceEntity, hasLocalFile: Boolean = false, hasRemoteUrl: Boolean = false, connectionLost: Boolean = false,
        serverMissing: Boolean = true,
    ) = ExternalServiceUtils.missingServerPrompt(serverMissing, listOf(resource), hasLocalFile, hasRemoteUrl, connectionLost)

    @Test fun `prompt fires only when connecting the server would play the book`() = runBlocking {
        val streamed = resource("audiobookshelf", home)
        assertEquals(ExternalServiceUtils.MissingServer(ExternalServiceType.AUDIOBOOKSHELF, home, "uuid-1"), prompt(streamed))
        // Local audio present -> never prompt, playback has a source.
        assertNull(prompt(streamed, hasLocalFile = true))
        // Hardcover-only resources are not media servers -> not this prompt's case.
        assertNull(prompt(resource("hardcover", null)))
        // Downloaded from the server's browser: linked to it, but never streamed from it.
        assertNull(prompt(resource("audiobookshelf", home, ExternalResourceEntity.STATUS_SYNCED)))
        // Stored by 1.1.3 to 1.2.x for every ABS server: signed in to, its server is asked for the book.
        assertEquals(null, prompt(resource("audiobookshelf", "server-settings"))?.address)
        assertEquals(ExternalServiceType.AUDIOBOOKSHELF, prompt(resource("audiobookshelf", "server-settings"))?.type)
        // Its server is here, or couldn't be asked -> no prompt.
        assertNull(prompt(streamed, serverMissing = false))
    }

    /** The API signs a link for every PRO book, whether or not its file was ever uploaded */
    @Test fun `a signed link counts as a cloud copy only when there can be a file behind it`() = runBlocking {
        val streamed = resource("audiobookshelf", home)
        assertEquals(home, prompt(streamed, hasRemoteUrl = true)?.address)
        // It failed for lack of a connection: the file may be there (a volume's link stays 'stream' after its upload).
        assertNull(prompt(streamed, hasRemoteUrl = true, connectionLost = true))
        val downloaded = resource("audiobookshelf", home, ExternalResourceEntity.STATUS_DOWNLOADED)
        assertNull(prompt(downloaded, hasRemoteUrl = true))
        assertEquals("on LITE nothing was uploaded", home, prompt(downloaded)?.address)
    }

    // The dialog names the server to add when the hostId is an address; an id means nothing to the
    // user, so the generic copy stays.
    @Test fun `prompt carries the address only for address hostIds`() = runBlocking {
        suspend fun addressFor(providerName: String, hostId: String) = prompt(resource(providerName, hostId))?.address

        assertEquals("http://10.0.2.2:58379", addressFor("audiobookshelf", "http://10.0.2.2:58379"))
        // Jellyfin books carry an address when the server never reported its id.
        assertEquals("https://jf.example.com:8920", addressFor("jellyfin", "https://jf.example.com:8920"))
        val withId = prompt(resource("jellyfin", "82f33a82610b4869879615f9c6cb1ece"))
        assertEquals(ExternalServiceType.JELLYFIN, withId?.type)
        assertNull(withId?.address)
    }

    // --- which one to connect ---

    /** Its server moved since the book was added: with one on the account, it's most likely that one */
    @Test fun `connecting starts at the book's server, or the account's only AudiobookShelf`() {
        fun offered(url: String, type: ExternalServiceType = ExternalServiceType.AUDIOBOOKSHELF, stableId: String? = null) =
            ExternalServerEntity(name = url, type = type, url = url, stableId = stableId)
        fun connect(hostId: String?, vararg servers: ExternalServerEntity, type: ExternalServiceType = ExternalServiceType.AUDIOBOOKSHELF) =
            ExternalServiceUtils.serverToConnect(servers.toList(), type, hostId)?.url
        val (moved, other) = offered("https://moved") to offered("https://other")
        val jellyfin = offered("https://jf", ExternalServiceType.JELLYFIN, "guid")

        assertEquals(home, connect(home, moved, offered(home)))
        assertEquals("https://moved", connect(home, moved, jellyfin))
        assertNull("which of the two isn't known", connect(home, moved, other))
        assertEquals("https://jf", connect("guid", jellyfin, type = ExternalServiceType.JELLYFIN))
        assertNull("its books carry its id", connect("another", jellyfin, type = ExternalServiceType.JELLYFIN))
    }
}
