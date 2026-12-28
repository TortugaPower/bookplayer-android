package com.tortugapower.audiobookplayer.logic

import android.content.Context
import android.util.Log
import com.tortugapower.audiobookplayer.database.dao.LibraryDao
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import java.io.File
import java.io.FileOutputStream

/**
 * Backfills the cover of a stream-only media-server item on a device that didn't do the original
 * import. The importing device downloads the cover locally, but artwork never reaches our servers
 * (metadata uploads don't carry the device-local path, and LITE can't upload to S3) — so a second
 * device syncing the item gets `artworkURL = null` even though it can reach the same Jellyfin/ABS
 * server. This mirrors the import-time behavior: derive the provider's cover URL from the synced
 * `"stream"` resource (hostId + providerId), download it into `Artworks/`, and persist the local path.
 * Best-effort: failures leave `artworkURL` null, so the next fetch retries naturally.
 */
object StreamArtworkBackfill {

    // Shared: backfill runs once per artwork-less stream item within a single fetch, and each
    // OkHttpClient owns its own connection pool + dispatcher threads (same reasoning as
    // ImportManager.downloadClient).
    private val client by lazy { okhttp3.OkHttpClient() }

    /**
     * Provider cover URL for [resource] on [server] (pure), or null for an unknown provider. Uses the same
     * endpoints as the browse listing (Jellyfin `Items/{id}/Images/Primary`, ABS `api/items/{id}/cover`).
     */
    fun artworkUrlFor(server: ExternalServerEntity, resource: ExternalResourceEntity): String? {
        val path = when (ExternalServiceUtils.serviceTypeFor(resource.providerName)) {
            ExternalServiceType.JELLYFIN -> "Items/${resource.providerId}/Images/Primary"
            ExternalServiceType.AUDIOBOOKSHELF -> "api/items/${resource.providerId}/cover"
            null -> return null
        }
        return ExternalServiceUtils.sanitizeUrl(server.url) + path
    }

    /**
     * Download the provider cover for [item] if it has a `"stream"` resource and no artwork yet.
     * Returns true when artwork was backfilled (item row updated).
     */
    suspend fun backfill(
        context: Context,
        libraryDao: LibraryDao,
        item: LibraryItemEntity,
        // Overridable so tests can swap the Keystore cipher.
        sessions: MediaServerSessions = MediaServerSessions.shared(context),
    ): Boolean {
        if (!item.artworkURL.isNullOrBlank()) return false
        val resource = libraryDao.getExternalResourcesForBookSync(item.uuid)
            .find { it.syncStatus == ExternalResourceEntity.STATUS_STREAM } ?: return false

        // Same server resolution as playback (resolveStreamingUrl): hostId first, provider-type fallback.
        val server = ExternalServiceUtils.serverForResource(sessions.servers, resource) ?: return false

        val url = artworkUrlFor(server, resource) ?: return false

        return try {
            val artworkDir = File(context.filesDir, "Artworks")
            if (!artworkDir.exists()) artworkDir.mkdirs()
            val artworkFile = File(artworkDir, "${java.util.UUID.randomUUID()}.jpg")
            // newBuilder() shares the base client's connection pool.
            val coverClient = client.newBuilder().authorizeSavedServers { sessions }.build()
            val request = okhttp3.Request.Builder().url(url).tag(SavedServer::class.java, SavedServer(server.id)).build()
            coverClient.newCall(request).execute().use { response ->
                val body = response.body
                if (!response.isSuccessful || body == null) return false
                body.byteStream().use { input ->
                    FileOutputStream(artworkFile).use { output -> input.copyTo(output) }
                }
            }
            item.artworkURL = artworkFile.absolutePath
            libraryDao.updateItem(item)
            true
        } catch (e: Exception) {
            Log.w("StreamArtworkBackfill", "Cover backfill failed for ${item.title}", e)
            false
        }
    }
}
