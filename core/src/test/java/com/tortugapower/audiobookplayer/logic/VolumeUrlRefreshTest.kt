package com.tortugapower.audiobookplayer.logic

import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.model.ContentsResponse
import com.tortugapower.audiobookplayer.model.SyncableItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins where a not-downloaded volume's books play from: a saved media server first, the BookPlayer cloud
 * copy only for books no server streams, and a failed cloud listing never stops a server from playing.
 */
class VolumeUrlRefreshTest {

    private val books = listOf(
        LibraryItemEntity(uuid = "c1", title = "01", relativePath = "Vol/01.mp3", type = ItemType.BOOK),
        LibraryItemEntity(uuid = "c2", title = "02", relativePath = "Vol/02.mp3", type = ItemType.BOOK),
    )

    private fun remote(uuid: String, url: String?, artwork: String? = null) = SyncableItem(
        uuid = uuid, relativePath = "Vol/0${uuid.last()}.mp3", title = uuid, details = "", originalFileName = "",
        duration = 60.0, currentTime = 0.0, percentCompleted = 0.0, isFinished = false, orderRank = 0,
        type = ItemType.BOOK.ordinal, remoteURL = url, artworkURL = artwork, speed = null, lastPlayDateTimestamp = null,
    )

    private val volume = remote("vol", url = null).copy(relativePath = "Vol", type = ItemType.BOUND.ordinal)

    private fun cloud(vararg items: SyncableItem) = ContentsResponse(content = items.toList(), lastItemPlayed = null)

    /** A book's stored links: what saveLinks gets, never the whole book */
    private data class Links(val uuid: String, val remoteURL: String, val artworkURL: String?)

    private class Calls {
        val saved = mutableListOf<Links>()
        val streamedAsked = mutableListOf<List<String>>()
        val order = mutableListOf<String>()
    }

    private fun refresh(
        calls: Calls,
        contents: suspend () -> ContentsResponse?,
        streamed: Set<String>,
    ) = VolumeUrlRefresh(
        // As the API answers: a volume's books for its path with a slash, the volume itself without one
        fetchContents = { path -> if (path == "Vol/") contents() else cloud(volume) },
        insertMissing = { _, _ -> calls.order += "insert" },
        booksIn = { calls.order += "read"; books.map { it.copy() } },
        saveStreams = { asked -> calls.streamedAsked += asked.map { it.uuid }; streamed },
        saveLinks = { uuid, url, artwork -> calls.saved += Links(uuid, url, artwork) },
    )

    @Test fun `a LAN volume still plays when the cloud listing fails`() = runBlocking {
        val calls = Calls()

        refresh(calls, { throw java.io.IOException("cloud unreachable") }, streamed = setOf("c1", "c2")).refresh("Vol")

        assertEquals(listOf(listOf("c1", "c2")), calls.streamedAsked)
        assertTrue(calls.saved.isEmpty())
    }

    @Test fun `a cloud URL never replaces a streamed book's URL`() = runBlocking {
        val calls = Calls()

        refresh(calls, { cloud(remote("c1", "https://s3/c1"), remote("c2", "https://s3/c2")) }, streamed = setOf("c1")).refresh("Vol")

        assertEquals(listOf(Links("c2", "https://s3/c2", null)), calls.saved)
    }

    /** A listing's cover is stored with the book's link; without one, null keeps the stored cover (updateLinks) */
    @Test fun `a book's cover is stored only when the listing has one`() = runBlocking {
        val calls = Calls()

        refresh(calls, { cloud(remote("c1", "https://s3/c1", artwork = "https://s3/c1-cover"), remote("c2", "https://s3/c2", artwork = "")) }, streamed = emptySet())
            .refresh("Vol")

        assertEquals(listOf(Links("c1", "https://s3/c1", "https://s3/c1-cover"), Links("c2", "https://s3/c2", null)), calls.saved)
    }

    @Test fun `missing books are inserted before the volume's books are read`() = runBlocking {
        val calls = Calls()

        refresh(calls, { cloud(remote("c1", "https://s3/c1")) }, streamed = emptySet()).refresh("Vol")

        assertEquals(listOf("insert", "read"), calls.order)
    }
}
