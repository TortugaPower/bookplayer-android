package com.tortugapower.audiobookplayer.logic

import android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM
import android.media.MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST
import android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST
import android.media.MediaMetadataRetriever.METADATA_KEY_AUTHOR
import android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
import android.media.MediaMetadataRetriever.METADATA_KEY_TITLE
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import java.io.File

@RunWith(RobolectricTestRunner::class)
class LocalBookMetadataTest {

    private fun read(name: String, vararg tags: Pair<Int, String>): LocalBookMetadata {
        val file = File("/books/$name")
        for ((key, value) in tags) ShadowMediaMetadataRetriever.addMetadata(file.absolutePath, key, value)
        return LocalBookMetadata.read(file)
    }

    @Test
    fun readsUnicodeTitleAndPrefersAuthorToArtist() {
        assertEquals(
            LocalBookMetadata("Название книги", "Автор", 1.54),
            read(
                "file.m4b",
                METADATA_KEY_TITLE to "  Название книги  ",
                METADATA_KEY_ALBUM to "Album",
                METADATA_KEY_AUTHOR to "Автор",
                METADATA_KEY_ARTIST to "Narrator",
                METADATA_KEY_DURATION to "1540",
            ),
        )
    }

    @Test
    fun fallsBackToArtistThenAlbumArtist() {
        assertEquals("Writer", read("artist.m4b", METADATA_KEY_ARTIST to "Writer", METADATA_KEY_ALBUMARTIST to "Album artist").author)
        assertEquals("Album artist", read("album-artist.m4b", METADATA_KEY_ARTIST to "   ", METADATA_KEY_ALBUMARTIST to "Album artist").author)
    }

    @Test
    fun aFileWithoutATitleTakesItsAlbum() {
        assertEquals("Album", read("book.m4b", METADATA_KEY_TITLE to " ", METADATA_KEY_ALBUM to "Album").title)
    }

    @Test
    fun untaggedFilesRetainFilenameFallbackAndDuration() {
        assertEquals(
            LocalBookMetadata("chapter.01", duration = 93.0),
            read("chapter.01.mp3", METADATA_KEY_TITLE to " ", METADATA_KEY_DURATION to "93000"),
        )
    }

    @Test
    fun aFileThatCantBeReadKeepsItsName() {
        ShadowMediaMetadataRetriever.addException(DataSource.toDataSource("/books/broken.m4b"), IllegalArgumentException())
        assertEquals(LocalBookMetadata("broken"), LocalBookMetadata.read(File("/books/broken.m4b")))
    }
}
