package com.tortugapower.audiobookplayer.database

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.dao.LibraryDao
import com.tortugapower.audiobookplayer.database.entities.BookmarkEntity
import com.tortugapower.audiobookplayer.database.entities.ChapterEntity
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * In-memory Room integration tests for the DAO query semantics that couldn't be unit-tested from :app
 * (they're SQL, not Kotlin) — now that the DAO lives in the testable :core module. Runs under Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: LibraryDao

    @Before fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build()
        dao = db.libraryDao()
    }

    @After fun tearDown() = db.close()

    private fun item(
        uuid: String, title: String, author: String?, path: String,
        type: ItemType = ItemType.BOOK, lastPlay: Long? = null
    ) = LibraryItemEntity(
        uuid = uuid, title = title, author = author, duration = 0.0, currentTime = 0.0,
        percentCompleted = 0.0, relativePath = path, remoteURL = null, artworkURL = null,
        originalFileName = null, orderRank = 0, isFinished = false, lastPlayDate = lastPlay,
        parentFolderUuid = null, type = type
    )

    @Test fun searchAllBooks_matchesTitleOrAuthor_includesBound_excludesFolder_newestFirst() = runBlocking {
        dao.insertItem(item("1", "Dune", "Frank Herbert", "Dune.m4b", lastPlay = 100))
        dao.insertItem(item("2", "Foundation", "Isaac Dune", "Foundation.m4b", lastPlay = 300)) // author matches
        dao.insertItem(item("3", "Dune Saga", "Herbert", "DuneSaga", ItemType.BOUND, lastPlay = 200)) // bound, title matches
        dao.insertItem(item("4", "Dune Folder", null, "DuneFolder", ItemType.FOLDER, lastPlay = 400)) // folder, excluded
        dao.insertItem(item("5", "Neuromancer", "Gibson", "Neuro.m4b", lastPlay = 500)) // no match

        val result = dao.searchAllBooksSync("dune", 50)

        // title OR author match, FOLDER excluded, BOUND included, ordered by lastPlayDate DESC.
        assertEquals(listOf("2", "3", "1"), result.map { it.uuid })
    }

    /** A fresh link is stored alone: a position saved while it was looked up stays, and a cover changes only when given */
    @Test fun updateLinks_setsOnlyTheLinks() = runBlocking {
        dao.insertItem(
            item("1", "Dune", "Frank Herbert", "Dune.m4b")
                .copy(currentTime = 42.0, remoteURL = "https://s3/expired", artworkURL = "https://s3/cover-old")
        )

        dao.updateLinks("1", "https://s3/fresh", artworkURL = null)

        dao.getItemById("1")!!.let { stored ->
            assertEquals("https://s3/fresh", stored.remoteURL)
            assertEquals("kept: the listing had no cover", "https://s3/cover-old", stored.artworkURL)
            assertEquals(42.0, stored.currentTime, 0.0)
        }
        dao.updateLinks("1", "https://s3/fresher", "https://s3/cover-new")
        assertEquals("https://s3/cover-new", dao.getItemById("1")!!.artworkURL)
    }

    /** A targeted write: a speed change can't undo a progress or confirmation written meanwhile */
    @Test fun updateItemSpeed_setsOnlyTheSpeed() = runBlocking {
        dao.insertItem(item("1", "Dune", "Frank Herbert", "Dune.m4b").copy(currentTime = 42.0, serverKnown = true))

        dao.updateItemSpeed("1", 1.75)

        val stored = dao.getItemById("1")!!
        assertEquals(1.75, stored.speed!!, 0.0)
        assertEquals(42.0, stored.currentTime, 0.0)
        assertEquals(true, stored.serverKnown)
    }

    @Test fun searchAllBooks_respectsLimit() = runBlocking {
        repeat(5) { i -> dao.insertItem(item("b$i", "Book Dune $i", null, "b$i.m4b", lastPlay = i.toLong())) }
        assertEquals(2, dao.searchAllBooksSync("dune", 2).size)
    }

    @Test fun getRecentPlayed_onlyPlayedBooksAndBound_newestFirst() = runBlocking {
        dao.insertItem(item("1", "A", null, "A.m4b", lastPlay = 100))
        dao.insertItem(item("2", "B", null, "B", ItemType.BOUND, lastPlay = 300))
        dao.insertItem(item("3", "C never played", null, "C.m4b", lastPlay = null)) // excluded (no lastPlayDate)
        dao.insertItem(item("4", "D folder", null, "D", ItemType.FOLDER, lastPlay = 999)) // excluded (folder)

        val recent = dao.getRecentPlayedItemsSync(50)
        assertEquals(listOf("2", "1"), recent.map { it.uuid })
    }

    // The home-screen widget's list. A volume plays as one book, so it's listed and its files never are.
    @Test fun getRecentUnfinished_listsAVolumeAndNotItsFiles() = runBlocking {
        dao.insertItem(item("volume", "Dune", "2", "Dune", ItemType.BOUND, lastPlay = 300))
        dao.insertItem(item("file-1", "Part 1", null, "Dune/1.mp3", lastPlay = 400)) // played before it was in the volume
        dao.insertItem(item("file-2", "Part 2", null, "Dune/2.mp3"))
        dao.insertItem(item("folder", "Shelf", "2", "Shelf", ItemType.FOLDER, lastPlay = 500))
        dao.insertItem(item("book", "Emma", null, "Shelf/Emma.m4b", lastPlay = 200))
        dao.insertItem(item("nested", "Ivanhoe", "1", "Shelf/Ivanhoe", ItemType.BOUND, lastPlay = 100))
        dao.insertItem(item("nested-file", "Ivanhoe 1", null, "Shelf/Ivanhoe/1.mp3", lastPlay = 600))
        dao.insertItem(item("lookalike", "Dune 2", null, "Dune 2.mp3")) // its path only starts like the volume's

        assertEquals(listOf("volume", "book", "nested", "lookalike"), dao.getRecentUnfinishedSync(10).map { it.uuid })
        assertEquals(listOf("volume", "book"), dao.getRecentUnfinishedSync(2).map { it.uuid })
    }

    @Test fun getRecentUnfinished_leavesOutAFinishedVolumeAndItsFiles() = runBlocking {
        dao.insertItem(item("volume", "Dune", "2", "Dune", ItemType.BOUND, lastPlay = 300).copy(isFinished = true))
        dao.insertItem(item("file-1", "Part 1", null, "Dune/1.mp3", lastPlay = 400))
        dao.insertItem(item("book", "Emma", null, "Emma.m4b"))

        assertEquals(listOf("book"), dao.getRecentUnfinishedSync(10).map { it.uuid })
    }

    // --- chapters written for a book that is gone (Sentry ANDROID-BOOKPLAYER-15) ---

    private fun chapter(bookUuid: String, index: Int) =
        ChapterEntity(bookUuid = bookUuid, title = "Chapter ${index + 1}", start = index * 100.0, duration = 100.0, index = index)

    @Test fun replaceChaptersForBook_skipsWhenTheBookIsGone() = runBlocking {
        // No library_items row for this uuid: the FOREIGN KEY would fail the insert. The DAO must
        // notice inside the transaction and write nothing rather than throw.
        dao.replaceChaptersForBook("deleted-book", listOf(chapter("deleted-book", 0), chapter("deleted-book", 1)))

        assertEquals(0, dao.getChaptersForBook("deleted-book").first().size)
    }

    @Test fun replaceChaptersForBook_replacesForAnExistingBook() = runBlocking {
        dao.insertItem(item("b1", "Dune", "Frank Herbert", "Dune.m4b"))
        dao.replaceChaptersForBook("b1", listOf(chapter("b1", 0)))
        dao.replaceChaptersForBook("b1", listOf(chapter("b1", 0), chapter("b1", 1), chapter("b1", 2)))

        assertEquals(3, dao.getChaptersForBook("b1").first().size)
    }

    @Test fun insertBookmarkIfBookExists_skipsWhenTheBookIsGone() = runBlocking {
        // No library_items row for this uuid: the FOREIGN KEY would fail the insert. The DAO must
        // notice inside the transaction and write nothing rather than throw (ANDROID-BOOKPLAYER-23).
        val id = dao.insertBookmarkIfBookExists(BookmarkEntity(bookUuid = "deleted-book", time = 12.0))

        assertNull(id)
        assertEquals(0, dao.getBookmarksForBook("deleted-book").first().size)
    }

    @Test fun insertBookmarkIfBookExists_insertsForAnExistingBook() = runBlocking {
        dao.insertItem(item("b1", "Dune", "Frank Herbert", "Dune.m4b"))
        val id = dao.insertBookmarkIfBookExists(BookmarkEntity(bookUuid = "b1", time = 12.0))

        assertNotNull(id)
        assertEquals(listOf(12.0), dao.getBookmarksForBook("b1").first().map { it.time })
    }

    // ---- Reads for the missing-items pass ----

    @Test fun getAllUuids_returnsEveryItemsUuid() = runBlocking {
        dao.insertItem(item("b1", "Dune", null, "Dune.m4b"))
        dao.insertItem(item("f1", "Shelf", null, "Shelf", ItemType.FOLDER))
        dao.insertItem(item("", "Odd", null, "Odd.m4b"))

        assertEquals(setOf("b1", "f1"), dao.getAllUuids().toSet())
    }

    // ---- What the server has confirmed ----

    /** More uuids than a statement can bind, in chunks; and back to unconfirmed */
    @Test fun setServerKnown_flagsEveryUuidGiven_andClearsThem() = runBlocking {
        val uuids = (1..1_200).map { "b$it" }
        uuids.forEach { dao.insertItem(item(it, it, null, "$it.m4b")) }
        dao.insertItem(item("local", "Local", null, "Local.m4b"))

        dao.setServerKnown(uuids, known = true)
        assertEquals(1_200, uuids.count { dao.getItemById(it)!!.serverKnown })
        assertEquals(false, dao.getItemById("local")!!.serverKnown)

        dao.setServerKnown(listOf("b1", "b2"), known = false)
        assertEquals(false, dao.getItemById("b1")!!.serverKnown)
        assertEquals(true, dao.getItemById("b3")!!.serverKnown)

        dao.clearServerKnown()
        assertEquals(0, uuids.count { dao.getItemById(it)!!.serverKnown })
    }

    /** A uuid migration keeps what the server confirmed */
    @Test fun migrateItemUuid_keepsServerKnown() = runBlocking {
        dao.insertItem(item("local-1", "Book", null, "Book.m4b").copy(serverKnown = true))

        assertEquals(true, dao.migrateItemUuid("local-1", "server-1"))
        assertEquals(true, dao.getItemById("server-1")!!.serverKnown)
    }

    @Test fun getItemsByIdsWithResources_loadsTheItemsAndTheirLinks() = runBlocking {
        dao.insertItemWithExternalResource(
            item("b1", "Dune", null, "Dune.m4b"),
            com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity(
                providerName = "jellyfin", providerId = "jf-1", syncStatus = "stream", libraryItemUuid = "b1",
            ),
        )
        dao.insertItem(item("b2", "Emma", null, "Emma.m4b"))
        dao.insertItem(item("b3", "Faust", null, "Faust.m4b"))

        val rows = dao.getItemsByIdsWithResources(listOf("b1", "b2", "gone")).associateBy { it.item.uuid }

        assertEquals(setOf("b1", "b2"), rows.keys)
        assertEquals(listOf("jf-1"), rows.getValue("b1").externalResources.map { it.providerId })
        assertEquals(emptyList<String>(), rows.getValue("b2").externalResources.map { it.providerId })
    }

    @Test fun getUserBookmarksForBooks_onlyTheUsersOwn_byTime() = runBlocking {
        dao.insertItem(item("b1", "Dune", null, "Dune.m4b"))
        dao.insertItem(item("b2", "Emma", null, "Emma.m4b"))
        dao.insertBookmark(BookmarkEntity(bookUuid = "b1", time = 30.0))
        dao.insertBookmark(BookmarkEntity(bookUuid = "b2", time = 10.0))
        dao.insertBookmark(BookmarkEntity(bookUuid = "b1", time = 20.0, type = com.tortugapower.audiobookplayer.database.entities.BookmarkType.PLAY))

        val bookmarks = dao.getUserBookmarksForBooks(listOf("b1", "b2"))

        assertEquals(listOf("b2" to 10.0, "b1" to 30.0), bookmarks.map { it.bookUuid to it.time })
    }
}
