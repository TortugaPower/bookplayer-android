package com.tortugapower.audiobookplayer.repository

import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.logic.MediaServerSessions
import com.tortugapower.audiobookplayer.network.ExternalServiceFactory

/**
 * Browses a saved media server, each request with a token that's good as it's sent ([MediaServerSessions]).
 * Open so a test can script what the media server answers without standing up a network.
 */
open class ExternalLibraryRepository(private val sessions: () -> MediaServerSessions = { MediaServerSessions.shared() }) {
    open suspend fun getLibraries(server: ExternalServerEntity): List<com.tortugapower.audiobookplayer.network.ExternalLibraryInfo> {
        val service = ExternalServiceFactory.getService(server.type)
        return sessions().send(server.id) { service.getLibraries(it.url, it.token.orEmpty(), it.customHeaders) }
    }

    open suspend fun getLibraryItems(server: ExternalServerEntity, startIndex: Int = 0, limit: Int = 50): com.tortugapower.audiobookplayer.network.LibraryResult {
        val service = ExternalServiceFactory.getService(server.type)
        val page = sessions().send(server.id) {
            service.getLibrary(it.url, it.token.orEmpty(), startIndex, limit, it.customHeaders, server.selectedLibraryId)
        }
        return page.copy(items = page.items.map { it.copy(serverId = server.id) })
    }

    /** See [com.tortugapower.audiobookplayer.network.ExternalService.getStreamImportInfo]. */
    open suspend fun getStreamImportInfo(server: ExternalServerEntity, ids: List<String>): Map<String, com.tortugapower.audiobookplayer.network.StreamImportInfo> {
        val service = ExternalServiceFactory.getService(server.type)
        return sessions().send(server.id) { service.getStreamImportInfo(it.url, it.token.orEmpty(), ids, it.customHeaders) }
    }

    suspend fun getStreamUrl(server: ExternalServerEntity, item: LibraryItemEntity): String {
        val service = ExternalServiceFactory.getService(server.type)
        return server.token?.let { service.getStreamUrl(server.url, it, item) } ?: ""
    }

    suspend fun getThumbnailUrl(server: ExternalServerEntity, item: LibraryItemEntity): String? {
        val service = ExternalServiceFactory.getService(server.type)
        return server.token?.let { service.getThumbnailUrl(server.url, it, item) }
    }
}
