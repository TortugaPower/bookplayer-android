package com.tortugapower.audiobookplayer.logic

import android.util.Log
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.model.ContentsResponse
import kotlinx.coroutines.CancellationException

/**
 * Where a not-downloaded volume's books play from, media server first: a book a saved Jellyfin/ABS server
 * streams keeps that URL, and the BookPlayer cloud copy fills only the rest. Extracted from
 * [PlaybackManager]'s URL refresh so the order and its fallbacks can be unit-tested without the singleton.
 */
internal class VolumeUrlRefresh(
    /** The cloud listing at a path, with signed URLs. Null or a throw when it isn't available. */
    private val fetchContents: suspend (path: String) -> ContentsResponse?,
    /** Inserts the books the listing has and the library doesn't (an offloaded volume's never-fetched books). */
    private val insertMissing: suspend (volumePath: String, contents: ContentsResponse) -> Unit,
    private val booksIn: suspend (volumePath: String) -> List<LibraryItemEntity>,
    /** Saves the media-server URL of each not-downloaded book a saved server streams; returns their uuids. */
    private val saveStreams: suspend (books: List<LibraryItemEntity>) -> Set<String>,
    /** Stores a book's new links, as [BookUrlRefresh] does (`LibraryDao.updateLinks`) */
    private val saveLinks: suspend (uuid: String, remoteURL: String, artworkURL: String?) -> Unit,
    private val isDownloaded: (LibraryItemEntity) -> Boolean,
) {
    /**
     * Refreshes the URLs of the volume at [volumePath]. Returns whether the cloud copy covers every
     * not-downloaded book no media server streams.
     */
    suspend fun refresh(volumePath: String): Boolean {
        // A failed cloud listing must not stop the media-server step: a LAN server still plays.
        val contents = try {
            // The slash asks for the volume's books: without it the API answers with the volume itself
            fetchContents("$volumePath/")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("VolumeUrlRefresh", "❌ Failed to fetch bound item contents: ${e.message}")
            null
        }
        contents?.let { insertMissing(volumePath, it) }
        val books = booksIn(volumePath)
        val streamed = saveStreams(books)
        val cloudFilled = mutableSetOf<String>()
        contents?.content?.forEach { remote ->
            val book = books.find { it.uuid == remote.uuid || it.relativePath == remote.relativePath }
            val url = remote.remoteURL?.takeIf { it.isNotEmpty() }
            if (book != null && book.uuid !in streamed && url != null) {
                val artwork = remote.artworkURL?.takeIf { it.isNotEmpty() }
                book.remoteURL = url
                if (artwork != null) book.artworkURL = artwork
                saveLinks(book.uuid, url, artwork)
                cloudFilled += book.uuid
            }
        }
        return books.filter { !isDownloaded(it) && it.uuid !in streamed }.all { it.uuid in cloudFilled }
    }
}

/**
 * Whether a media server rejecting its stored token raises the session-expired alert: only for loads the
 * user started (silent loads never alert), and only when nothing else plays the book (a cloud copy does).
 */
internal fun reportsStreamAuthError(userInitiated: Boolean, lookupRejected: Boolean, cloudServed: Boolean): Boolean =
    userInitiated && lookupRejected && !cloudServed

/**
 * Whether [failed] not playing is the session-expired alert rather than the generic error: its media server rejected
 * the stored token on this load ([rejectedLookup], the uuid that happened to), leaving something only that server had
 * (the API links every book, but a streamed one's file is only there once it was downloaded and uploaded).
 * [networkFailure]: the connection dropped or timed out, which is that error whatever the session.
 */
internal fun failedOnRejectedSession(rejectedLookup: String?, failed: String, networkFailure: Boolean = false): Boolean =
    !networkFailure && rejectedLookup == failed

/** What a load leaves marked as rejected: only a book whose cloud copy doesn't cover what its server would have played */
internal fun rejectedLookupMark(uuid: String, lookupRejected: Boolean, cloudServed: Boolean): String? =
    uuid.takeIf { lookupRejected && !cloudServed }
