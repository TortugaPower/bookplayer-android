package com.tortugapower.audiobookplayer.ui.screens.settings

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.repository.RoomLibraryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import java.io.File

/** Settings > Recently Removed > Restore makes a new library book, with what an import reads from the file. */
@RunWith(RobolectricTestRunner::class)
class RestoreBackupFileTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dao get() = AppDatabase.getDatabase(context).libraryDao()

    @Before fun cleanTables() {
        runBlocking(Dispatchers.IO) { AppDatabase.getDatabase(context).clearAllTables() }
    }

    @After fun deleteFiles() {
        File(context.filesDir, "BPBackup").deleteRecursively()
        File(context.filesDir, "Processed").deleteRecursively()
    }

    @Test fun `a restored book takes its title, author and duration from the file's tags`() = runBlocking(Dispatchers.IO) {
        val file = File(context.filesDir, "BPBackup/file 7.m4b").apply { parentFile!!.mkdirs(); writeText("a") }
        ShadowMediaMetadataRetriever.addMetadata(file.absolutePath, MediaMetadataRetriever.METADATA_KEY_TITLE, "Golf")
        ShadowMediaMetadataRetriever.addMetadata(file.absolutePath, MediaMetadataRetriever.METADATA_KEY_ARTIST, "Writer")
        ShadowMediaMetadataRetriever.addMetadata(file.absolutePath, MediaMetadataRetriever.METADATA_KEY_DURATION, "93000")

        restoreBackupFile(context, file, RoomLibraryRepository(context, dao))

        val book = dao.getItemByPath("file 7.m4b")!!
        assertEquals("Golf", book.title)
        assertEquals("Writer", book.author)
        assertEquals(93.0, book.duration, 0.0)
        assertEquals("file 7.m4b", book.originalFileName)
        assertTrue(File(context.filesDir, "Processed/file 7.m4b").exists())
    }
}
