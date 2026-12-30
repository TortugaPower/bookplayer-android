package com.tortugapower.audiobookplayer.logic

import android.media.MediaMetadataRetriever
import java.io.File

/** What a new library book takes from its audio file's tags. The file's own name stays the stored one. */
internal data class LocalBookMetadata(
    val title: String,
    val author: String? = null,
    val duration: Double = 0.0,
) {
    companion object {
        /**
         * The tags iOS reads, in its order (`AudioMetadataService`): a file with no title takes its album. With
         * neither, its name without the extension. The album artist as the last author is Android only (decided
         * 2026-12-30): iOS says "Unknown Author" there.
         */
        fun read(file: File): LocalBookMetadata {
            val fallback = file.nameWithoutExtension
            return try {
                val retriever = MediaMetadataRetriever()
                fun tag(key: Int): String? = retriever.extractMetadata(key)?.trim()?.takeIf { it.isNotEmpty() }
                try {
                    retriever.setDataSource(file.absolutePath)
                    LocalBookMetadata(
                        title = tag(MediaMetadataRetriever.METADATA_KEY_TITLE)
                            ?: tag(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                            ?: fallback,
                        author = tag(MediaMetadataRetriever.METADATA_KEY_AUTHOR)
                            ?: tag(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                            ?: tag(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                        duration = (tag(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0,
                    )
                } finally {
                    retriever.release()
                }
            } catch (_: Exception) {
                LocalBookMetadata(fallback)
            }
        }
    }
}
