package com.tortugapower.audiobookplayer.logic

import android.media.MediaMetadataRetriever.*
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalBookMetadataTest {
    @Test
    fun readsUnicodeTitleAndPrefersAuthorToArtist() {
        val tags = mapOf(
            METADATA_KEY_TITLE to "  Название книги  ",
            METADATA_KEY_AUTHOR to "Автор",
            METADATA_KEY_ARTIST to "Narrator",
            METADATA_KEY_DURATION to "1540",
        )
        assertEquals(
            LocalBookMetadata("Название книги", "Автор", 1.54),
            LocalBookMetadata.fromTags("file", tags::get),
        )
    }

    @Test
    fun fallsBackToArtistThenAlbumArtistEvenWhenAuthorIsUnreadable() {
        val tags = mutableMapOf(
            METADATA_KEY_ARTIST to "Writer",
            METADATA_KEY_ALBUMARTIST to "Album artist",
        )
        fun read() = LocalBookMetadata.fromTags("file") {
            if (it == METADATA_KEY_AUTHOR) error("unreadable tag")
            tags[it]
        }
        assertEquals("Writer", read().author)
        tags[METADATA_KEY_ARTIST] = "   "
        assertEquals("Album artist", read().author)
    }

    @Test
    fun untaggedFilesRetainFilenameFallbackAndDuration() {
        val tags = mapOf(METADATA_KEY_TITLE to " ", METADATA_KEY_DURATION to "93000")
        assertEquals(LocalBookMetadata("chapter.01", duration = 93.0), LocalBookMetadata.fromTags("chapter.01", tags::get))
        assertEquals(LocalBookMetadata("file"), LocalBookMetadata.fromTags("file") { null })
    }
}
