package com.tortugapower.audiobookplayer.repository

import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.logic.AbsSessions
import com.tortugapower.audiobookplayer.network.ExternalServiceFactory
import com.tortugapower.audiobookplayer.network.SessionExpiredException

/**
 * Open so a test can script what the media server answers without standing up a network. Each call carries the
 * connection's current token, and an AudiobookShelf session's 401 is refreshed and asked once more ([AbsSessions]).
 */
open class ExternalLibraryRepository {
    private suspend fun <T> withToken(server: ExternalServerEntity, block: suspend (String) -> T): T? {
        val sessions = AbsSessions.currentOrNull ?: return server.token?.takeIf { it.isNotBlank() }?.let { block(it) }
        return sessions.withToken(server, block)
    }

    /**
     * [withToken] for browsing: a connection without a token is signed out, not empty. Earlier versions saved an
     * AudiobookShelf 3.0.0 sign-in without one (its answer has no legacy `token`): the screen asks to sign in again
     * instead of showing an empty library.
     */
    private suspend fun <T> signedIn(server: ExternalServerEntity, block: suspend (String) -> T): T =
        withToken(server) { if (it.isBlank()) throw SessionExpiredException() else block(it) } ?: throw SessionExpiredException()

    open suspend fun getLibraries(server: ExternalServerEntity): List<com.tortugapower.audiobookplayer.network.ExternalLibraryInfo> {
        val service = ExternalServiceFactory.getService(server.type)
        return signedIn(server) { service.getLibraries(server.url, it, server.customHeaders) }
    }

    open suspend fun getLibraryItems(server: ExternalServerEntity, startIndex: Int = 0, limit: Int = 50): com.tortugapower.audiobookplayer.network.LibraryResult {
        val service = ExternalServiceFactory.getService(server.type)
        return signedIn(server) { service.getLibrary(server.url, it, startIndex, limit, server.customHeaders, server.selectedLibraryId) }
    }

    /** See [com.tortugapower.audiobookplayer.network.ExternalService.getStreamImportInfo]; without a token to ask with, the session has expired. */
    open suspend fun getStreamImportInfo(server: ExternalServerEntity, ids: List<String>): Map<String, com.tortugapower.audiobookplayer.network.StreamImportInfo> {
        val service = ExternalServiceFactory.getService(server.type)
        return signedIn(server) { service.getStreamImportInfo(server.url, it, ids, server.customHeaders) }
    }

    suspend fun getStreamUrl(server: ExternalServerEntity, item: LibraryItemEntity): String {
        val service = ExternalServiceFactory.getService(server.type)
        return withToken(server) { service.getStreamUrl(server.url, it, item) } ?: ""
    }

    suspend fun getThumbnailUrl(server: ExternalServerEntity, item: LibraryItemEntity): String? {
        val service = ExternalServiceFactory.getService(server.type)
        return withToken(server) { service.getThumbnailUrl(server.url, it, item) }
    }
}
