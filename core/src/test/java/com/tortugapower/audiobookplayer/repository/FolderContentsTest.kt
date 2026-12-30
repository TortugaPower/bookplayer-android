package com.tortugapower.audiobookplayer.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import java.io.File

/**
 * A folder holds what is under its own path and nothing else, whatever characters its name has. `_` and `%` are
 * wildcards in SQL's LIKE: with it, deleting "My_Books" deleted the files of "My Books" too.
 */
@RunWith(RobolectricTestRunner::class)
class FolderContentsTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var repository: RoomLibraryRepository
    private val dao get() = db.libraryDao()
    private val processed get() = File(context.filesDir, "Processed")

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repository = RoomLibraryRepository(context, dao)
    }

    @After fun tearDown() {
        db.close()
        processed.deleteRecursively()
    }

    /** A folder and one book in it, file included, 60 seconds long. */
    private suspend fun seedFolder(name: String): LibraryItemEntity {
        val folder = LibraryItemEntity(uuid = name, title = name, relativePath = name, type = ItemType.FOLDER)
        dao.insertItem(folder)
        dao.insertItem(
            LibraryItemEntity(uuid = "$name book", title = "Book", relativePath = "$name/book.m4b", duration = 60.0, orderRank = 3, type = ItemType.BOOK)
        )
        File(processed, "$name/book.m4b").apply { parentFile!!.mkdirs(); writeText(name) }
        return folder
    }

    @Test fun `deleting a folder leaves the books of one with a similar name`() = runBlocking {
        val folder = seedFolder("My_Books")
        seedFolder("My Books")

        repository.deleteItemsWithFiles(context, listOf(folder))

        assertFalse(File(processed, "My_Books").exists())
        assertNull(dao.getItemById("My_Books book"))
        assertTrue(File(processed, "My Books/book.m4b").exists())
        assertNotNull(dao.getItemById("My Books book"))
    }

    @Test fun `every reading of a folder's contents is only that folder's`() = runBlocking {
        val names = listOf("My_Books", "My Books", "100%", "100 Classics", "Dune", "dune", "It's \"Ü\" [1]*?\\")
        names.forEach { seedFolder(it) }
        dao.insertItem(LibraryItemEntity(uuid = "sub", title = "Sub", relativePath = "100%/Sub", orderRank = 7, type = ItemType.FOLDER))
        dao.insertItem(LibraryItemEntity(uuid = "deep", title = "Deep", relativePath = "100%/Sub/deep.m4b", type = ItemType.BOOK))

        for (name in names) {
            val direct = if (name == "100%") listOf("$name book", "sub") else listOf("$name book")
            assertEquals(direct, dao.getItemsInPath(name).first().map { it.uuid })
            assertEquals(direct, dao.getItemsInPathSync(name).map { it.uuid })
            assertEquals(direct, dao.getItemsInPathWithResources(name).first().map { it.item.uuid })
            assertEquals(direct, dao.getItemsInPathSyncWithResources(name).map { it.item.uuid })
            assertEquals(direct.size, dao.getFolderChildrenSummary(name).count)
            assertEquals(if (name == "100%") 7 else 3, dao.getMaxPathOrderRank(name))
            assertEquals(direct - "$name book", dao.getFoldersInPath(name).first().map { it.uuid })
            assertEquals(if (name == "100%") direct + "deep" else direct, dao.getDescendantsOfPath(name).map { it.uuid })
        }
    }

    @Test fun `a file name matches only a book with that name`() = runBlocking {
        dao.insertItem(LibraryItemEntity(uuid = "dash", title = "Intro", relativePath = "Shelf/01-intro.mp3", type = ItemType.BOOK))

        assertNull(dao.getItemByFileName("01_intro.mp3"))
        assertFalse(dao.existsWithFileName("01_intro.mp3"))
        // Part of a name isn't the name.
        assertNull(dao.getItemByFileName("intro.mp3"))

        assertEquals("dash", dao.getItemByFileName("01-intro.mp3")?.uuid)
        assertTrue(dao.existsWithFileName("01-intro.mp3"))
        dao.insertItem(LibraryItemEntity(uuid = "root", title = "Root", relativePath = "root.mp3", type = ItemType.BOOK))
        assertEquals("root", dao.getItemByFileName("root.mp3")?.uuid)
    }
}
