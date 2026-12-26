package com.tortugapower.audiobookplayer.logic

import android.media.MediaMetadataRetriever
import java.io.File

/** Display fields for newly imported files only. Keep the actual filename for storage and sync. */
internal data class LocalBookMetadata(
    val title: String,
    val author: String? = null,
    val duration: Double = 0.0,
) {
    companion object {
        fun read(file: File): LocalBookMetadata {
            val fallback = file.nameWithoutExtension
            return try {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    fromTags(fallback, retriever::extractMetadata)
                } finally {
                    retriever.release()
                }
            } catch (_: Exception) {
                LocalBookMetadata(fallback)
            }
        }

        // A bad optional tag must not discard the duration or other usable fields.
        internal fun fromTags(fallback: String, read: (Int) -> String?): LocalBookMetadata {
            fun tag(key: Int): String? = try {
                read(key)?.trim()?.takeIf { it.isNotEmpty() }
            } catch (_: Exception) {
                null
            }

            return LocalBookMetadata(
                title = tag(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: fallback,
                author = tag(MediaMetadataRetriever.METADATA_KEY_AUTHOR)
                    ?: tag(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?: tag(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                duration = (tag(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0,
            )
        }
    }
}
