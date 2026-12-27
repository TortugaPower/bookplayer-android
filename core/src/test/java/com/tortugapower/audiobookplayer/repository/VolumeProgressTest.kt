package com.tortugapower.audiobookplayer.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.logic.ContentsListing
import com.tortugapower.audiobookplayer.logic.FetchContentsProcessor
import com.tortugapower.audiobookplayer.logic.SyncTaskFactory
import com.tortugapower.audiobookplayer.model.ContentsResponse
import com.tortugapower.audiobookplayer.model.SyncableItem
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.Response

/**
 * A volume plays as one book: its position, progress and finished flag are saved on its own row, and playing it leaves
 * its files as they were. Nothing that adds its files up may replace them, or the next play sends the wrong position to
 * every device.
 */
@RunWith(RobolectricTestRunner::class)
class VolumeProgressTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var repository: RoomLibraryRepository

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repository = RoomLibraryRepository(context, db.libraryDao(), hardcoverConnectedProvider = { false })
    }

    @After fun tearDown() = db.close()

    private suspend fun volume() = db.libraryDao().getItemById("volume")!!

    /** Dune, 10 h in two files, heard up to 5 h */
    private suspend fun insertHalfHeardVolume(path: String = "Dune") {
        db.libraryDao().insertItem(
            LibraryItemEntity(
                uuid = "volume", title = "Dune", author = "Frank Herbert", relativePath = path, type = ItemType.BOUND,
                duration = 36_000.0, currentTime = 18_000.0, percentCompleted = 0.5
            )
        )
        insertBook("file-1", "$path/1.mp3")
        insertBook("file-2", "$path/2.mp3")
    }

    private suspend fun insertBook(uuid: String, path: String, currentTime: Double = 0.0, isFinished: Boolean = false) =
        db.libraryDao().insertItem(
            LibraryItemEntity(
                uuid = uuid, title = uuid, relativePath = path, type = ItemType.BOOK, duration = 18_000.0,
                currentTime = currentTime, isFinished = isFinished
            )
        )

    private fun assertHalfHeard(volume: LibraryItemEntity) {
        assertEquals(18_000.0, volume.currentTime, 0.0)
        assertEquals(0.5, volume.percentCompleted, 0.0)
        assertEquals("Frank Herbert", volume.author)
    }

    private fun listed(uuid: String, path: String, type: ItemType, duration: Double) = SyncableItem(
        uuid = uuid, relativePath = path, title = path, details = "", originalFileName = path, duration = duration,
        currentTime = 0.0, percentCompleted = 0.0, isFinished = false, orderRank = 0, type = type.ordinal,
        remoteURL = null, artworkURL = null, speed = null, lastPlayDateTimestamp = null,
    )

    /** A phone just signed in lists the volume, then its files, through the fetch the listing queued */
    @Test fun `a volume new to this phone keeps its position and author once its files are listed`() = runBlocking {
        val tasks = RoomSyncTaskRepository(db.syncTaskDao())
        val library = ContentsResponse(
            listOf(
                listed("volume", "Dune", ItemType.BOUND, 36_000.0)
                    .copy(details = "Frank Herbert", currentTime = 18_000.0, percentCompleted = 50.0)
            ), null
        )
        val files = ContentsResponse((1..2).map { listed("file-$it", "Dune/$it.mp3", ItemType.BOOK, 18_000.0) }, null)

        ContentsListing.apply(context, db.libraryDao(), tasks, null, "", library, canDelete = false)
        val fetch = db.syncTaskDao().getAllTasksSync().single { it.jobType == SyncTaskFactory.JOB_FETCH_CONTENTS }
        val processor = FetchContentsProcessor(
            context, tasks, canDeleteListings = { false }, getContents = { Response.success(files) }, libraryDao = { db.libraryDao() },
        )
        assertTrue(processor.process(fetch))

        assertEquals(2, db.libraryDao().getItemsInPathSync("Dune").size)
        assertHalfHeard(volume())
    }

    /** From Search, one of its files can be played on its own */
    @Test fun `playing one of its files leaves the volume where it was`() = runBlocking {
        insertHalfHeardVolume()

        repository.savePlaybackProgress("file-1", 200.0, reachedEnd = false)

        assertEquals(200.0, db.libraryDao().getItemById("file-1")!!.currentTime, 0.0)
        assertHalfHeard(volume())
    }

    /** Heard part-way, its files still make up its length, and its count when nobody typed an author */
    @Test fun `its length and a missing author come from its files`() = runBlocking {
        db.libraryDao().insertItem(
            LibraryItemEntity(uuid = "volume", title = "Dune", author = "", relativePath = "Dune", type = ItemType.BOUND, currentTime = 60.0)
        )
        insertBook("file-1", "Dune/1.mp3")
        insertBook("file-2", "Dune/2.mp3")

        repository.refreshParentMetadata("Dune/1.mp3")

        assertEquals(36_000.0, volume().duration, 0.0)
        assertEquals("2", volume().author)
        assertEquals(60.0, volume().currentTime, 0.0)
    }

    /** What Mark as finished in the library goes through: a volume as one, never its files */
    @Test fun `a folder stands for its books and volumes`() = runBlocking {
        db.libraryDao().insertItem(LibraryItemEntity(uuid = "folder", title = "Shelf", relativePath = "Shelf", type = ItemType.FOLDER))
        db.libraryDao().insertItem(LibraryItemEntity(uuid = "inner", title = "Inner", relativePath = "Shelf/Inner", type = ItemType.FOLDER))
        insertBook("book", "Shelf/Inner/book.mp3")
        insertBook("lookalike", "Shelf/Dune 2.mp3")
        insertHalfHeardVolume("Shelf/Dune")

        suspend fun playable(uuid: String) = repository.getPlayableItems(db.libraryDao().getItemById(uuid)!!).map { it.uuid }.toSet()

        assertEquals(setOf("book", "lookalike", "volume"), playable("folder"))
        assertEquals(setOf("volume"), playable("volume"))
        assertEquals(setOf("book"), playable("book"))
    }

    /** The folder holding a volume counts it by its own progress */
    @Test fun `finishing a volume finishes the folder it fills, and undoing it keeps its place`() = runBlocking {
        db.libraryDao().insertItem(LibraryItemEntity(uuid = "folder", title = "Shelf", relativePath = "Shelf", type = ItemType.FOLDER))
        insertHalfHeardVolume("Shelf/Dune")

        repository.updateItemFinished(volume().copy(isFinished = true))
        assertTrue(volume().isFinished)
        assertTrue(db.libraryDao().getItemById("folder")!!.isFinished)

        repository.updateItemFinished(volume().copy(isFinished = false))
        assertHalfHeard(volume())
        assertEquals(0.5, db.libraryDao().getItemById("folder")!!.percentCompleted, 0.0)
    }

    /** One of its files, found in Search, marked by mistake */
    @Test fun `finishing one of its files and undoing it leaves the volume alone`() = runBlocking {
        insertHalfHeardVolume()
        val file = db.libraryDao().getItemById("file-1")!!

        repository.updateItemFinished(file.copy(isFinished = true))
        assertHalfHeard(volume())

        repository.updateItemFinished(file.copy(isFinished = false))
        assertHalfHeard(volume())
    }

    /** Made from files heard part-way, it starts where they were left */
    @Test fun `a volume made from files starts where they were left`() = runBlocking {
        insertBook("file-1", "1.mp3", currentTime = 18_000.0)
        insertBook("file-2", "2.mp3", currentTime = 9_000.0)

        repository.combineToVolume(context, db.libraryDao().getRootItemsSync(), "Dune")

        val made = db.libraryDao().getItemByPath("Dune")!!
        assertEquals(ItemType.BOUND, made.type)
        assertEquals(27_000.0, made.currentTime, 0.0)
        assertEquals(0.75, made.percentCompleted, 0.0)
        assertEquals("2", made.author)
    }

    /** Finishing a book keeps its position, so one heard elsewhere and marked here sits at 0 */
    @Test fun `a file marked finished before its end counts whole in the volume made from it`() = runBlocking {
        insertBook("file-1", "1.mp3", isFinished = true)
        insertBook("file-2", "2.mp3", currentTime = 9_000.0)

        repository.combineToVolume(context, db.libraryDao().getRootItemsSync(), "Dune")

        val made = db.libraryDao().getItemByPath("Dune")!!
        assertEquals(27_000.0, made.currentTime, 0.0)
        assertEquals(false, made.isFinished)
    }
}
