package com.tortugapower.audiobookplayer.logic

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.model.ExternalLibraryItem
import com.tortugapower.audiobookplayer.network.StreamFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * A staged stream import keeps the files the server reported for an item made of several, so accepting it
 * creates a volume (one book per file, the media-server link on the volume) instead of one book.
 */
@RunWith(RobolectricTestRunner::class)
class ImportManagerStreamTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dao get() = AppDatabase.getDatabase(context).libraryDao()

    @Before fun setUp() {
        runBlocking(kotlinx.coroutines.Dispatchers.IO) { AppDatabase.getDatabase(context).clearAllTables() }
    }

    @After fun tearDown() {
        ImportManager.clearImport()
        ImportManager.clearImportCompletion()
    }

    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        }
        fail("timed out")
    }

    @Test fun `a stream import of several files is accepted as a volume`() {
        val item = ExternalLibraryItem(
            entity = LibraryItemEntity(uuid = "abs-1", title = "Foxtrot", author = "Author", originalFileName = "Foxtrot.mp3", type = ItemType.BOOK),
            streamFiles = listOf(
                StreamFile("api/items/abs-1/file/1", "01 - Part 1.mp3", 60.0),
                StreamFile("api/items/abs-1/file/2", "02 - Part 2.mp3", 60.0),
            ),
        )

        ImportManager.startStreamImport(context, listOf(item), "audiobookshelf", "https://abs.example.com", 0)
        awaitUntil { ImportManager.importedFiles.isNotEmpty() }
        ImportManager.acceptImport(context, null)
        // The import's end, not the volume's row: a test that ends first leaves the import's lock held for the next ones
        awaitUntil { ImportManager.importCompletion != null && !ImportManager.isImporting }

        val volume = runBlocking { dao.getItemByPathWithResources("Foxtrot") }!!
        assertEquals(ItemType.BOUND, volume.item.type)
        assertEquals(listOf("abs-1"), volume.externalResources.map { it.providerId })
        assertEquals(ExternalResourceEntity.STATUS_STREAM, volume.externalResources.single().syncStatus)
        val books = runBlocking { dao.getItemsInPathSync("Foxtrot") }.sortedBy { it.orderRank }
        assertEquals(listOf("Foxtrot/01 - Part 1.mp3", "Foxtrot/02 - Part 2.mp3"), books.map { it.relativePath })
    }

    // iOS parity: a stream import lands in the folder being browsed and gets the placement prompt.
    @Test fun `a stream import inside a folder lands there and is placed by the prompt`() {
        runBlocking { dao.insertItem(LibraryItemEntity(uuid = "shelf", title = "Shelf", relativePath = "Shelf", type = ItemType.FOLDER)) }
        val item = ExternalLibraryItem(
            entity = LibraryItemEntity(uuid = "abs-9", title = "Golf", author = "Author", originalFileName = "Golf.m4b", type = ItemType.BOOK),
        )

        ImportManager.startStreamImport(context, listOf(item), "audiobookshelf", "https://abs.example.com", 0)
        awaitUntil { ImportManager.importedFiles.isNotEmpty() }
        ImportManager.acceptImport(context, "Shelf")
        awaitUntil { ImportManager.importCompletion != null && !ImportManager.isImporting }

        val completion = ImportManager.importCompletion!!
        assertEquals("Shelf", completion.basePath)
        assertEquals(listOf("Shelf/Golf.m4b"), completion.items.map { it.relativePath })
    }

    // What follows a title's last dot isn't an extension, and a name can't hold a slash.
    @Test fun `the prompt suggests the whole title as a folder's name`() {
        val item = ExternalLibraryItem(
            entity = LibraryItemEntity(uuid = "abs-9", title = "Dr. Golf / Mr. Hotel", originalFileName = "Golf.m4b", type = ItemType.BOOK),
        )

        ImportManager.startStreamImport(context, listOf(item), "audiobookshelf", "https://abs.example.com", 0)
        awaitUntil { ImportManager.importedFiles.isNotEmpty() }
        ImportManager.acceptImport(context, null)
        awaitUntil { ImportManager.importCompletion != null && !ImportManager.isImporting }

        assertEquals("Dr. Golf - Mr. Hotel", ImportManager.importCompletion!!.suggestedName)
    }

    // An item already in the library wasn't imported, so there's nothing to place: only the new one is.
    @Test fun `a stream import prompts only for the items it created, not one already in the library`() {
        runBlocking {
            dao.insertItemWithExternalResource(
                LibraryItemEntity(uuid = "have", title = "Golf", relativePath = "Golf.m4b", type = ItemType.BOOK),
                ExternalResourceEntity(providerName = "audiobookshelf", providerId = "abs-9", syncStatus = ExternalResourceEntity.STATUS_STREAM, libraryItemUuid = "have"),
            )
        }
        val other = ExternalLibraryItem(entity = LibraryItemEntity(uuid = "abs-10", title = "Hotel", originalFileName = "Hotel.m4b", type = ItemType.BOOK))
        val again = ExternalLibraryItem(entity = LibraryItemEntity(uuid = "abs-9", title = "Golf", originalFileName = "Golf.m4b", type = ItemType.BOOK))

        ImportManager.startStreamImport(context, listOf(again, other), "audiobookshelf", "https://abs.example.com", 0)
        awaitUntil { ImportManager.importedFiles.isNotEmpty() }
        ImportManager.acceptImport(context, null)
        awaitUntil { ImportManager.importCompletion != null && !ImportManager.isImporting }

        assertEquals(listOf("Hotel.m4b"), ImportManager.importCompletion!!.items.map { it.relativePath })
    }

    // iOS parity: one import is matched with Hardcover together, so items that all match one book are told apart.
    @Test fun `an import queues one Hardcover match for all its items`() {
        runBlocking {
            HardcoverSettingsManager.setToken(context, "hc-token")
            HardcoverSettingsManager.setAutoMatchBooks(context, true)
        }
        try {
            val items = listOf("abs-21" to "Juliet", "abs-22" to "Kilo").map { (id, title) ->
                ExternalLibraryItem(entity = LibraryItemEntity(uuid = id, title = title, originalFileName = "$title.m4b", type = ItemType.BOOK))
            }

            ImportManager.startStreamImport(context, items, "audiobookshelf", "https://abs.example.com", 0)
            awaitUntil { ImportManager.importedFiles.size == 2 }
            ImportManager.acceptImport(context, null)
            awaitUntil { ImportManager.importCompletion != null && !ImportManager.isImporting }

            val created = ImportManager.importCompletion!!.items.map { it.uuid }.toSet()
            val tasks = runBlocking(kotlinx.coroutines.Dispatchers.IO) { AppDatabase.getDatabase(context).syncTaskDao().getAllTasksSync() }
                .filter { it.jobType == SyncTaskFactory.JOB_HARDCOVER_AUTO_MATCH }
            assertEquals(1, tasks.size)
            val payload = com.google.gson.Gson().fromJson(tasks.single().payload, Map::class.java)
            assertEquals(created, (payload["itemUuids"] as List<*>).toSet())
            assertEquals("Juliet (+1)", payload["title"])
        } finally {
            runBlocking {
                HardcoverSettingsManager.setToken(context, "")
                HardcoverSettingsManager.setAutoMatchBooks(context, false)
            }
        }
    }
}
