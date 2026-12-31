package com.tortugapower.audiobookplayer.logic

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.network.ConnectionResult
import com.tortugapower.audiobookplayer.network.ExternalLibraryInfo
import com.tortugapower.audiobookplayer.network.ExternalService
import com.tortugapower.audiobookplayer.network.LibraryResult
import com.tortugapower.audiobookplayer.network.ProbeResult
import com.tortugapower.audiobookplayer.network.SessionExpiredException
import com.tortugapower.audiobookplayer.network.SharedSignInCapable
import com.tortugapower.audiobookplayer.network.StreamFile
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.TokenCipher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pins how media-server books find what to play: an AudiobookShelf book plays its server item's single
 * file, a streamed volume's books share ONE lookup of the volume's item and each takes its own file, and
 * Jellyfin keeps its one URL per item. URLs carry no token (auth rides the headers).
 */
@RunWith(RobolectricTestRunner::class)
class MediaServerStreamsTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var servers: ExternalServerRepository
    private lateinit var sessions: MediaServerSessions
    private val absUrl = "https://abs.example.com/sub"

    private val cipher = object : TokenCipher {
        override fun encrypt(plaintext: String) = "ENC($plaintext)"
        override fun decrypt(stored: String) = stored.removePrefix("ENC(").removeSuffix(")")
    }

    /** Serves canned files per ABS item id and counts the lookups. */
    private inner class FakeService(private val type: ExternalServiceType) : ExternalService, SharedSignInCapable {
        val files = mutableMapOf<String, List<StreamFile>>()
        val lookups: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        var rejectToken = false
        var stall = false
        var unreachable = false
        var answerError: Exception? = null
        /** What a server at this address answers instead, for a test with several */
        val at = mutableMapOf<String, suspend () -> List<StreamFile>>()

        override suspend fun getStreamFiles(url: String, token: String, itemId: String, headers: Map<String, String>?): List<StreamFile>? {
            if (type == ExternalServiceType.JELLYFIN) return null
            at[url]?.let { lookups += url; return it() }
            lookups += itemId
            if (stall) awaitCancellation()
            if (unreachable) throw java.net.ConnectException("Failed to connect")
            if (rejectToken) throw SessionExpiredException()
            answerError?.let { throw it }
            return files[itemId].orEmpty()
        }

        /** The id of the server at an address, and who was asked for theirs, with which headers */
        val idAt = mutableMapOf<String, suspend () -> String?>()
        val idsAsked: MutableList<Pair<String, Map<String, String>?>> = java.util.Collections.synchronizedList(mutableListOf())

        override suspend fun serverIdAt(url: String, headers: Map<String, String>?): String? {
            idsAsked += url to headers
            return idAt.getValue(url)()
        }

        override suspend fun userIdFor(url: String, token: String, headers: Map<String, String>?): String? = error("unused")
        override suspend fun probe(url: String, headers: Map<String, String>?): ProbeResult = error("unused")
        override suspend fun connect(url: String, username: String?, password: String?, headers: Map<String, String>?): ConnectionResult = error("unused")
        override suspend fun getLibraries(url: String, token: String, headers: Map<String, String>?): List<ExternalLibraryInfo> = error("unused")
        override suspend fun getLibrary(url: String, token: String, startIndex: Int, limit: Int, headers: Map<String, String>?, libraryId: String?): LibraryResult = error("unused")
        override suspend fun getFileExtensions(url: String, token: String, ids: List<String>, headers: Map<String, String>?): Map<String, String> = error("unused")
        override suspend fun getStreamUrl(url: String, token: String, item: LibraryItemEntity): String = error("unused")
        override suspend fun getThumbnailUrl(url: String, token: String, item: LibraryItemEntity): String? = error("unused")
        override suspend fun revokeToken(server: ExternalServerEntity) = Unit
    }

    private val abs = FakeService(ExternalServiceType.AUDIOBOOKSHELF)
    private val jellyfin = FakeService(ExternalServiceType.JELLYFIN)
    private fun serviceFor(type: ExternalServiceType): ExternalService =
        if (type == ExternalServiceType.JELLYFIN) jellyfin else abs

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        servers = ExternalServerRepository(db.externalServerDao(), cipher)
        sessions = MediaServerSessions(servers)
        runBlocking {
            servers.saveServer(ExternalServerEntity(name = "abs", type = ExternalServiceType.AUDIOBOOKSHELF, url = absUrl, token = "tok"))
            servers.saveServer(ExternalServerEntity(name = "jf", type = ExternalServiceType.JELLYFIN, url = "https://jf.example.com", token = "jf-tok", stableId = "jf-guid"))
        }
    }

    @After fun tearDown() = db.close()

    private fun file(itemId: String, ino: String, name: String) = StreamFile("api/items/$itemId/file/$ino", name, 60.0)

    private suspend fun insert(item: LibraryItemEntity, providerName: String? = null, providerId: String? = null, hostId: String? = null) {
        if (providerName == null) {
            db.libraryDao().insertItem(item)
        } else {
            db.libraryDao().insertItemWithExternalResource(
                item,
                ExternalResourceEntity(
                    providerName = providerName, providerId = providerId!!,
                    syncStatus = ExternalResourceEntity.STATUS_STREAM, libraryItemUuid = item.uuid, hostId = hostId,
                ),
            )
        }
    }

    /** The item as the repository hands it out: with its own links loaded. */
    private suspend fun loaded(uuid: String): LibraryItemEntity {
        val row = db.libraryDao().getItemByIdWithResources(uuid)!!
        return row.item.also { it.externalResources = row.externalResources }
    }

    private suspend fun lookUp(vararg uuids: String) =
        MediaServerStreams.lookUp(uuids.map { loaded(it) }, db.libraryDao(), sessions, ::serviceFor)

    private val absHost = ExternalServiceUtils.canonicalServerKey(absUrl)

    @Test fun `a single-file book plays its file, relative to the saved URL and without a token`() = runBlocking {
        insert(LibraryItemEntity(uuid = "b1", title = "Charlie", relativePath = "Charlie.m4b", type = ItemType.BOOK), "audiobookshelf", "abs-1", absHost)
        abs.files["abs-1"] = listOf(file("abs-1", "470", "Charlie.m4b"))

        val lookup = lookUp("b1")

        assertEquals(mapOf("b1" to "https://abs.example.com/sub/api/items/abs-1/file/470"), lookup.urls)
        assertFalse(lookup.sessionExpired)
        assertTrue(lookup.noFile.isEmpty())
    }

    @Test fun `a multi-file item imported as one book has no file of its own to play`() = runBlocking {
        insert(LibraryItemEntity(uuid = "b1", title = "Foxtrot", relativePath = "Foxtrot.mp3", type = ItemType.BOOK), "audiobookshelf", "abs-2", absHost)
        abs.files["abs-2"] = listOf(file("abs-2", "1", "01.mp3"), file("abs-2", "2", "02.mp3"))

        val lookup = lookUp("b1")

        assertTrue(lookup.urls.isEmpty())
        // The server answered: asking again won't give it a file.
        assertEquals(setOf("b1"), lookup.noFile)
    }

    @Test fun `an item the server no longer has has no file`() = runBlocking {
        insert(LibraryItemEntity(uuid = "b1", title = "Charlie", relativePath = "Charlie.m4b", type = ItemType.BOOK), "audiobookshelf", "abs-gone", absHost)

        assertEquals(setOf("b1"), lookUp("b1").noFile)
    }

    @Test fun `a streamed volume's books share one lookup and each plays its own file`() = runBlocking {
        insert(LibraryItemEntity(uuid = "vol", title = "Foxtrot", relativePath = "Foxtrot", type = ItemType.BOUND), "audiobookshelf", "abs-3", absHost)
        VirtualImportManager.volumeChildFileNames(listOf("Disc 1/01.mp3", "Disc 2/01.mp3")).forEachIndexed { i, name ->
            insert(LibraryItemEntity(uuid = "c$i", title = name, relativePath = "Foxtrot/$name", originalFileName = name, orderRank = i, type = ItemType.BOOK))
        }
        // Server order differs from the children's: matching goes by name, not position.
        abs.files["abs-3"] = listOf(file("abs-3", "22", "Disc 2/01.mp3"), file("abs-3", "11", "Disc 1/01.mp3"))

        val lookup = lookUp("c0", "c1")

        assertEquals(listOf("abs-3"), abs.lookups)
        assertEquals("https://abs.example.com/sub/api/items/abs-3/file/11", lookup.urls["c0"])
        assertEquals("https://abs.example.com/sub/api/items/abs-3/file/22", lookup.urls["c1"])
    }

    // Two paths that flatten to one name: the later book was imported with a suffix, and finds its file by it
    // even when the server item gained a file (so position means nothing).
    @Test fun `a book named with a collision suffix still finds its file by name`() = runBlocking {
        insert(LibraryItemEntity(uuid = "vol", title = "Foxtrot", relativePath = "Foxtrot", type = ItemType.BOUND), "audiobookshelf", "abs-7", absHost)
        insert(LibraryItemEntity(uuid = "c0", title = "Part - 01", relativePath = "Foxtrot/Part - 01.mp3", originalFileName = "Part - 01.mp3", orderRank = 0, type = ItemType.BOOK))
        insert(LibraryItemEntity(uuid = "c1", title = "Part - 01-2", relativePath = "Foxtrot/Part - 01-2.mp3", originalFileName = "Part - 01-2.mp3", orderRank = 1, type = ItemType.BOOK))
        abs.files["abs-7"] = listOf(file("abs-7", "1", "Part/01.mp3"), file("abs-7", "2", "Part - 01.mp3"), file("abs-7", "3", "Part/02.mp3"))

        val lookup = lookUp("c0", "c1")

        assertEquals("https://abs.example.com/sub/api/items/abs-7/file/1", lookup.urls["c0"])
        assertEquals("https://abs.example.com/sub/api/items/abs-7/file/2", lookup.urls["c1"])
    }

    @Test fun `a volume asked for itself costs no lookup`() = runBlocking {
        insert(LibraryItemEntity(uuid = "vol", title = "Foxtrot", relativePath = "Foxtrot", type = ItemType.BOUND), "audiobookshelf", "abs-3", absHost)
        abs.files["abs-3"] = listOf(file("abs-3", "11", "01.mp3"), file("abs-3", "22", "02.mp3"))

        assertTrue(lookUp("vol").urls.isEmpty())
        assertTrue(abs.lookups.isEmpty())
    }

    @Test fun `a book whose name matches no file takes the file at its position`() = runBlocking {
        insert(LibraryItemEntity(uuid = "vol", title = "Foxtrot", relativePath = "Foxtrot", type = ItemType.BOUND), "audiobookshelf", "abs-4", absHost)
        insert(LibraryItemEntity(uuid = "c0", title = "a", relativePath = "Foxtrot/renamed-a.mp3", originalFileName = "renamed-a.mp3", orderRank = 0, type = ItemType.BOOK))
        insert(LibraryItemEntity(uuid = "c1", title = "b", relativePath = "Foxtrot/renamed-b.mp3", originalFileName = "renamed-b.mp3", orderRank = 1, type = ItemType.BOOK))
        abs.files["abs-4"] = listOf(file("abs-4", "1", "01.mp3"), file("abs-4", "2", "02.mp3"))

        assertEquals("https://abs.example.com/sub/api/items/abs-4/file/2", lookUp("c1").urls["c1"])

        // With a file count that no longer matches the volume, position means nothing.
        abs.files["abs-4"] = listOf(file("abs-4", "1", "01.mp3"))
        assertTrue(lookUp("c1").urls.isEmpty())
    }

    /** Counts the volume reads a lookup makes. */
    private class CountingDao(private val dao: com.tortugapower.audiobookplayer.database.dao.LibraryDao) :
        com.tortugapower.audiobookplayer.database.dao.LibraryDao by dao {
        var parentReads = 0
        var siblingReads = 0
        override suspend fun getItemByPathWithResources(path: String) = dao.getItemByPathWithResources(path).also { parentReads++ }
        override suspend fun getItemsInPathSync(path: String) = dao.getItemsInPathSync(path).also { siblingReads++ }
    }

    @Test fun `a volume's books read their volume and siblings once per lookup`() = runBlocking {
        insert(LibraryItemEntity(uuid = "vol", title = "Foxtrot", relativePath = "Foxtrot", type = ItemType.BOUND), "audiobookshelf", "abs-6", absHost)
        (0..2).forEach { i ->
            // Renamed books: every one falls back to its position.
            insert(LibraryItemEntity(uuid = "c$i", title = "$i", relativePath = "Foxtrot/renamed-$i.mp3", originalFileName = "renamed-$i.mp3", orderRank = i, type = ItemType.BOOK))
        }
        abs.files["abs-6"] = (0..2).map { file("abs-6", "$it", "0$it.mp3") }
        val dao = CountingDao(db.libraryDao())

        val lookup = MediaServerStreams.lookUp(listOf("c0", "c1", "c2").map { loaded(it) }, dao, sessions, ::serviceFor)

        assertEquals(3, lookup.urls.size)
        assertEquals(1, dao.parentReads)
        assertEquals(1, dao.siblingReads)
    }

    // Every play of a volume asks for its books: a plain cloud volume (no server link) must not cost a read per book.
    @Test fun `a volume with no server link is read once per lookup too`() = runBlocking {
        insert(LibraryItemEntity(uuid = "vol", title = "Golf", relativePath = "Golf", type = ItemType.BOUND))
        (0..2).forEach { i ->
            insert(LibraryItemEntity(uuid = "c$i", title = "$i", relativePath = "Golf/0$i.mp3", orderRank = i, type = ItemType.BOOK))
        }
        val dao = CountingDao(db.libraryDao())

        val lookup = MediaServerStreams.lookUp(listOf("c0", "c1", "c2").map { loaded(it) }, dao, sessions, ::serviceFor)

        assertTrue(lookup.urls.isEmpty())
        assertEquals(1, dao.parentReads)
    }

    @Test fun `books in a plain folder don't borrow the folder's link`() = runBlocking {
        insert(LibraryItemEntity(uuid = "dir", title = "Foxtrot", relativePath = "Foxtrot", type = ItemType.FOLDER), "audiobookshelf", "abs-5", absHost)
        insert(LibraryItemEntity(uuid = "c0", title = "01", relativePath = "Foxtrot/01.mp3", originalFileName = "01.mp3", type = ItemType.BOOK))
        abs.files["abs-5"] = listOf(file("abs-5", "1", "01.mp3"))

        assertTrue(lookUp("c0").urls.isEmpty())
        assertTrue(abs.lookups.isEmpty())
    }

    @Test fun `Jellyfin keeps its one URL per item, with no lookup`() = runBlocking {
        insert(LibraryItemEntity(uuid = "j1", title = "Jelly", relativePath = "Jelly.m4b", type = ItemType.BOOK), "jellyfin", "jf-9", "jf-guid")

        assertEquals(mapOf("j1" to "https://jf.example.com/Items/jf-9/Download"), lookUp("j1").urls)
        assertTrue("saved at one address, it isn't asked whether it's there", jellyfin.idsAsked.isEmpty())
    }

    // The lookup sits on the playback path: a server that doesn't answer must not hold it up.
    @Test fun `a server that doesn't answer in time gives no URL`() = runBlocking {
        insert(LibraryItemEntity(uuid = "b1", title = "Charlie", relativePath = "Charlie.m4b", type = ItemType.BOOK), "audiobookshelf", "abs-1", absHost)
        insert(LibraryItemEntity(uuid = "j1", title = "Jelly", relativePath = "Jelly.m4b", type = ItemType.BOOK), "jellyfin", "jf-9", "jf-guid")
        abs.stall = true

        val items = listOf(loaded("b1"), loaded("j1"))
        // Without its own limit the lookup would wait forever: fail instead of hanging.
        val lookup = withTimeout(5_000) {
            MediaServerStreams.lookUp(items, db.libraryDao(), sessions, ::serviceFor, timeoutMs = 50)
        }

        // The stalled server is skipped, the other still answers.
        assertEquals(mapOf("j1" to "https://jf.example.com/Items/jf-9/Download"), lookup.urls)
        assertFalse(lookup.sessionExpired)
        // A lookup that failed says nothing about the file, and asking later may work.
        assertTrue(lookup.noFile.isEmpty())
        assertEquals(setOf("b1"), lookup.unreachable)
    }

    // A folder of single books is one lookup per book: a server that's down costs one wait, not one per book.
    @Test fun `a server that can't be reached is asked once per lookup`() = runBlocking {
        insert(LibraryItemEntity(uuid = "b1", title = "Charlie", relativePath = "Charlie.m4b", type = ItemType.BOOK), "audiobookshelf", "abs-1", absHost)
        insert(LibraryItemEntity(uuid = "b2", title = "Delta", relativePath = "Delta.m4b", type = ItemType.BOOK), "audiobookshelf", "abs-2", absHost)

        abs.stall = true
        val items = listOf(loaded("b1"), loaded("b2"))
        val stalled = MediaServerStreams.lookUp(items, db.libraryDao(), sessions, ::serviceFor, timeoutMs = 50)
        assertTrue(stalled.urls.isEmpty())
        assertEquals(listOf("abs-1"), abs.lookups)
        // The book never asked for is as unreachable as the one that was.
        assertEquals(setOf("b1", "b2"), stalled.unreachable)

        abs.stall = false
        abs.unreachable = true
        abs.lookups.clear()
        val lookup = lookUp("b1", "b2")
        assertTrue(lookup.urls.isEmpty())
        assertTrue(lookup.noFile.isEmpty())
        assertEquals(setOf("b1", "b2"), lookup.unreachable)
        assertEquals(listOf("abs-1"), abs.lookups)
    }

    // A server that answered, if with an error (a proxy in front of a home server that's off) or a page that
    // isn't JSON (its login page: an IOException from the converter), was reached.
    @Test fun `a server that answers with an error isn't unreachable`() = runBlocking {
        insert(LibraryItemEntity(uuid = "b1", title = "Charlie", relativePath = "Charlie.m4b", type = ItemType.BOOK), "audiobookshelf", "abs-1", absHost)
        for (error in listOf(Exception("Audiobookshelf API error fetching item: 502"), com.google.gson.stream.MalformedJsonException("<html>"))) {
            abs.answerError = error

            val lookup = lookUp("b1")

            assertTrue(lookup.urls.isEmpty())
            assertTrue(lookup.noFile.isEmpty())
            assertTrue("$error", lookup.unreachable.isEmpty())
            assertFalse(lookup.sessionExpired)
        }
    }

    @Test fun `a rejected token is reported as an expired session`() = runBlocking {
        insert(LibraryItemEntity(uuid = "b1", title = "Charlie", relativePath = "Charlie.m4b", type = ItemType.BOOK), "audiobookshelf", "abs-1", absHost)
        insert(LibraryItemEntity(uuid = "b2", title = "Delta", relativePath = "Delta.m4b", type = ItemType.BOOK), "audiobookshelf", "abs-2", absHost)
        abs.rejectToken = true

        val lookup = lookUp("b1", "b2")

        assertEquals("the server to sign in to", 1L, lookup.expiredServerId)
        assertTrue(lookup.urls.isEmpty())
        assertTrue(lookup.noFile.isEmpty())
        assertTrue(lookup.unreachable.isEmpty())
        // The token is the server's, not the item's: the second book isn't asked for.
        assertEquals(listOf("abs-1"), abs.lookups)
    }

    // --- a book of no saved address (iOS's MediaServerStreamsTests) ---

    /** `b1` was added at [address], and the servers in [answers], by address, are signed in to here instead of "abs" */
    private suspend fun lookUpAt(
        address: String?,
        vararg answers: Pair<String, suspend () -> List<StreamFile>>,
        users: Map<String, String> = emptyMap(),
        timeoutMs: Long = 5_000,
    ): MediaServerStreams.Lookup {
        db.clearAllTables()
        abs.at.clear()
        abs.lookups.clear()
        insert(LibraryItemEntity(uuid = "b1", title = "Charlie", relativePath = "Charlie.m4b", type = ItemType.BOOK), "audiobookshelf", "abs-1", address)
        answers.forEachIndexed { i, (url, answer) ->
            servers.saveServer(ExternalServerEntity(id = i + 1L, name = url, type = ExternalServiceType.AUDIOBOOKSHELF, url = url, token = "t", userId = users[url] ?: "user of $url"))
            abs.at[url] = answer
        }
        return MediaServerStreams.lookUp(listOf(loaded("b1")), db.libraryDao(), sessions, ::serviceFor, timeoutMs)
    }

    private val home = "http://192.168.1.10:13378"
    private val moved = "https://moved.example.com"
    private val friend = "https://friend.example.com"
    private val hasIt: suspend () -> List<StreamFile> = { listOf(file("abs-1", "470", "Charlie.m4b")) }
    private val hasNot: suspend () -> List<StreamFile> = { emptyList() }
    private val isAway: suspend () -> List<StreamFile> = { throw java.net.ConnectException("Failed to connect") }
    private val isOver: suspend () -> List<StreamFile> = { throw SessionExpiredException() }

    /** Its server moved, or it was added at another of its addresses. 1.1.3 to 1.2.x stored no address at all */
    @Test fun `a book of no saved address is asked for on every server`() = runBlocking {
        // Found, the others are let go: not before they're all asked
        val hasItOnceAllAreAsked: suspend () -> List<StreamFile> = {
            while (friend !in abs.lookups) kotlinx.coroutines.delay(5)
            hasIt()
        }
        for (address in listOf(home, "server-settings", null)) {
            val lookup = lookUpAt(address, friend to hasNot, moved to hasItOnceAllAreAsked)

            assertEquals(mapOf("b1" to "$moved/api/items/abs-1/file/470"), lookup.urls)
            assertEquals(setOf(friend, moved), abs.lookups.toSet())
            assertTrue(lookup.serverMissing.isEmpty())
        }
    }

    @Test fun `a book found doesn't wait for the other servers`() = runBlocking {
        val lookup = withTimeout(4_000) { lookUpAt(home, friend to { awaitCancellation() }, moved to hasIt, timeoutMs = 60_000) }

        assertEquals(setOf("b1"), lookup.urls.keys)
    }

    /** Which one to say: a server that couldn't tell may be the one that has it */
    @Test fun `a book found on no server says what to do`() = runBlocking {
        assertEquals(setOf("b1"), lookUpAt(home).serverMissing)
        assertEquals(setOf("b1"), lookUpAt(home, friend to hasNot, moved to hasNot).serverMissing)
        assertEquals("not one to ask again for", emptySet<String>(), lookUpAt(home, friend to hasNot).noFile)

        val away = lookUpAt(home, friend to hasNot, moved to isAway)
        assertEquals("it may be that one", emptySet<String>(), away.serverMissing)
        assertEquals("a download can't wait for a server that may not have it", emptySet<String>(), away.unreachable)
        assertEquals("its own, it waits for", setOf("b1"), lookUpAt(home, home to isAway).unreachable)
        val over = lookUpAt(home, friend to isAway, moved to isOver)
        assertEquals(2L to emptySet<String>(), over.expiredServerId to over.serverMissing)
    }

    /** Saved here at its home address and at the one for outside: the book was added at home, and we're out */
    @Test fun `the same server is asked at its other address`() = runBlocking {
        val lookup = lookUpAt(home, home to isAway, moved to hasIt, friend to hasIt, users = mapOf(home to "u1", moved to "u1"))

        assertEquals(mapOf("b1" to "$moved/api/items/abs-1/file/470"), lookup.urls)
        assertFalse("the book's server is known", friend in abs.lookups)
        assertTrue("asked for the book, and nothing else", abs.idsAsked.isEmpty())
    }

    @Test fun `a book its own server no longer has is asked for nowhere else`() = runBlocking {
        val lookup = lookUpAt(home, home to hasNot, friend to hasIt)

        assertEquals(setOf("b1") to emptySet<String>(), lookup.noFile to lookup.serverMissing)
        assertEquals(listOf(home), abs.lookups)

        // Its other address says so for the dead one: a download doesn't wait for that one
        val gone = lookUpAt(home, home to isAway, moved to hasNot, users = mapOf(home to "u1", moved to "u1"))
        assertEquals(setOf("b1") to emptySet<String>(), gone.noFile to gone.unreachable)
        // A proxy left behind at the address it moved from can answer 404 to anything
        val there = lookUpAt(home, home to hasNot, moved to { kotlinx.coroutines.delay(50); hasIt() }, users = mapOf(home to "u1", moved to "u1"))
        assertEquals(mapOf("b1" to "$moved/api/items/abs-1/file/470"), there.urls)
    }

    /** Its item ids come from the files' paths: two servers can share one */
    @Test fun `a Jellyfin book of no saved server is never asked for`() = runBlocking {
        insert(LibraryItemEntity(uuid = "j1", title = "Jelly", relativePath = "Jelly.m4b", type = ItemType.BOOK), "jellyfin", "jf-9", "another-guid")

        val lookup = lookUp("j1")

        assertEquals(emptyMap<String, String>() to setOf("j1"), lookup.urls to lookup.serverMissing)
    }

    // --- a Jellyfin server saved at several addresses ---

    private val jfHome = "http://192.168.1.10:8096"
    private val jfOutside = "https://jf.example.com"
    private val itself: suspend () -> String? = { "JF-GUID" }
    private val somebodyElse: suspend () -> String? = { "another-guid" }
    private val nobody: suspend () -> String? = { null }
    private val silent: suspend () -> String? = { awaitCancellation() }

    /** Its token names the user and the address */
    private fun jellyfinRow(url: String, user: String = "u1") = ExternalServerEntity(
        name = "jf", type = ExternalServiceType.JELLYFIN, url = url, token = "$user at $url", stableId = "jf-guid", userId = user,
        customHeaders = mapOf("X-Proxy-Key" to url),
    )

    /** "j1" and on are on the Jellyfin saved as [rows], in that order, each address answering as [answers] say */
    private suspend fun lookUpJellyfin(
        rows: List<ExternalServerEntity>,
        vararg answers: Pair<String, suspend () -> String?>,
        books: Int = 1,
        timeoutMs: Long = 5_000,
    ): MediaServerStreams.Lookup {
        db.clearAllTables()
        jellyfin.idAt.clear()
        jellyfin.idAt += answers
        jellyfin.idsAsked.clear()
        rows.forEach { servers.saveServer(it) }
        val uuids = (1..books).map { "j$it" }
        uuids.forEach { insert(LibraryItemEntity(uuid = it, title = it, relativePath = "$it.m4b", type = ItemType.BOOK), "jellyfin", it, "jf-guid") }
        return MediaServerStreams.lookUp(uuids.map { loaded(it) }, db.libraryDao(), sessions, ::serviceFor, timeoutMs)
    }

    private suspend fun tokenFor(url: String) = sessions.headersFor(url)!!["Authorization"]

    @Test fun `a Jellyfin book plays from the address that answers, with that one's headers and token`() = runBlocking {
        val rows = listOf(jellyfinRow(jfHome), jellyfinRow(jfOutside))

        val away = withTimeout(4_000) { lookUpJellyfin(rows, jfHome to silent, jfOutside to itself, timeoutMs = 60_000) }

        val url = "$jfOutside/Items/j1/Download"
        assertEquals(MediaServerStreams.Lookup(mapOf("j1" to url), expiredServerId = null, noFile = emptySet()), away)
        assertEquals("each asked with its own headers", rows.map { it.url to it.customHeaders }.toSet(), jellyfin.idsAsked.toSet())
        assertEquals("MediaBrowser Token=\"u1 at $jfOutside\"", tokenFor(url))
        assertEquals(jfOutside, sessions.headersFor(url)!!["X-Proxy-Key"])

        assertEquals("$jfHome/Items/j1/Download", lookUpJellyfin(rows, jfHome to itself, jfOutside to nobody).urls["j1"])
    }

    /** On another network 192.168.1.10 is somebody else's, and quicker to answer */
    @Test fun `another server at a Jellyfin address is ignored`() = runBlocking {
        val lookup = lookUpJellyfin(
            listOf(jellyfinRow(jfHome), jellyfinRow(jfOutside)),
            jfHome to somebodyElse, jfOutside to { kotlinx.coroutines.delay(50); itself() },
        )

        assertEquals("$jfOutside/Items/j1/Download", lookup.urls["j1"])
    }

    @Test fun `another user's sign-in is never used for a Jellyfin book`() = runBlocking {
        val (home, theirs) = jellyfinRow(jfHome) to jellyfinRow(jfOutside, user = "u2")

        val alone = lookUpJellyfin(listOf(home, theirs), jfHome to nobody, jfOutside to itself)
        assertEquals("$jfHome/Items/j1/Download", alone.urls["j1"])
        assertTrue("one address of theirs, as if it were the only row", jellyfin.idsAsked.isEmpty())

        // Both are signed in to at the address outside, the other user first
        val lookup = lookUpJellyfin(listOf(home, theirs, jellyfinRow(jfOutside)), jfHome to nobody, jfOutside to itself)
        assertEquals("$jfOutside/Items/j1/Download", lookup.urls["j1"])
        assertEquals("MediaBrowser Token=\"u1 at $jfOutside\"", tokenFor(lookup.urls.getValue("j1")))
    }

    /** The request to the first one then fails as it does for a server with one address: the same alerts, the same retries */
    @Test fun `a Jellyfin server that answers nowhere is looked for at its first address`() = runBlocking {
        val rows = listOf(jellyfinRow(jfHome), jellyfinRow(jfOutside))
        val asOne = lookUpJellyfin(rows.take(1))
        assertEquals("$jfHome/Items/j1/Download", asOne.urls["j1"])

        assertEquals(asOne, lookUpJellyfin(rows, jfHome to somebodyElse, jfOutside to nobody))
        assertEquals(asOne, withTimeout(4_000) { lookUpJellyfin(rows, jfHome to silent, jfOutside to silent, timeoutMs = 50) })
    }

    @Test fun `a folder of Jellyfin books asks each address once`() = runBlocking {
        val rows = listOf(jellyfinRow(jfHome), jellyfinRow(jfOutside))
        for ((outside, address) in listOf(itself to jfOutside, silent to jfHome)) {
            val lookup = lookUpJellyfin(rows, jfHome to silent, jfOutside to outside, books = 20, timeoutMs = 200)

            assertEquals((1..20).associate { "j$it" to "$address/Items/j$it/Download" }, lookup.urls)
            assertEquals(listOf(jfHome, jfOutside), jellyfin.idsAsked.map { it.first }.sorted())
        }
    }

    /**
     * A streamed book (its own link or its volume's, streaming or downloaded since) uploads only after a
     * download; a book downloaded from the media-server browser keeps a `synced` link and is a plain book
     */
    @Test fun isStreamed_coversStreamedBooksAndVolumeChildren_notBrowserDownloads() = runBlocking {
        val dao = db.libraryDao()
        suspend fun book(uuid: String, path: String, status: String?, provider: String = "jellyfin", type: ItemType = ItemType.BOOK) {
            dao.insertItem(LibraryItemEntity(uuid = uuid, title = uuid, relativePath = path, type = type))
            if (status != null) {
                dao.insertExternalResource(ExternalResourceEntity(providerName = provider, providerId = "p-$uuid", syncStatus = status, libraryItemUuid = uuid))
            }
        }
        book("streaming", "Streaming.m4b", ExternalResourceEntity.STATUS_STREAM)
        book("downloaded", "Downloaded.m4b", ExternalResourceEntity.STATUS_DOWNLOADED, provider = "audiobookshelf")
        book("import", "Import.m4b", ExternalResourceEntity.STATUS_SYNCED)
        book("hardcover", "Hardcover.m4b", ExternalResourceEntity.STATUS_STREAM, provider = "hardcover")
        book("plain", "Plain.m4b", null)
        book("volume", "Volume", ExternalResourceEntity.STATUS_STREAM, provider = "audiobookshelf", type = ItemType.BOUND)
        book("child", "Volume/Disc 1 - 01.mp3", null)

        assertTrue(MediaServerStreams.isStreamed("streaming", dao))
        assertTrue(MediaServerStreams.isStreamed("downloaded", dao))
        assertTrue("a volume's book streams through its volume", MediaServerStreams.isStreamed("child", dao))
        assertFalse("a browser download is a plain local book", MediaServerStreams.isStreamed("import", dao))
        assertFalse(MediaServerStreams.isStreamed("hardcover", dao))
        assertFalse(MediaServerStreams.isStreamed("plain", dao))
        assertFalse(MediaServerStreams.isStreamed("missing", dao))
    }
}
