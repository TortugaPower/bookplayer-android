package com.tortugapower.audiobookplayer.service

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.tortugapower.audiobookplayer.logic.ExternalServiceUtils
import com.tortugapower.audiobookplayer.logic.MediaServerSessions
import com.tortugapower.audiobookplayer.network.SessionExpiredException
import kotlinx.coroutines.runBlocking

/**
 * Asks for a media server's headers each time a request to it is opened, and for others when it answers 401
 * ([MediaServerSessions.send]). The player opens one after a skip, a dropped connection or a long pause, and the
 * AudiobookShelf token the stream started with lasts an hour. A URL that isn't on a saved server goes out bare.
 */
@OptIn(UnstableApi::class)
internal class MediaServerDataSource(
    private val http: HttpDataSource,
    private val sessions: MediaServerSessions,
) : HttpDataSource by http {

    override fun open(dataSpec: DataSpec): Long = runBlocking {
        val saved = sessions.serverFor(dataSpec.uri.toString()) ?: return@runBlocking open(dataSpec, emptyMap())
        sessions.send(saved.id) { server ->
            try {
                open(dataSpec, ExternalServiceUtils.requestHeaders(server))
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                // A 403 is a file this user can't open, not the sign-in
                if (e.responseCode != 401) throw e
                http.close()
                throw SessionExpiredException(server.id)
            }
        }
    }

    private fun open(dataSpec: DataSpec, headers: Map<String, String>): Long {
        // None of the previous request's headers ride on this one, which can be to another host
        http.clearAllRequestProperties()
        headers.forEach { (name, value) -> http.setRequestProperty(name, value) }
        return http.open(dataSpec)
    }
}

/**
 * A refusal that asking again won't change is final, so whoever asked for the book is told at once. Anything else (no
 * connection, 408, 429, 5xx, a token that can't be renewed for now) is asked again as ExoPlayer does.
 */
@OptIn(UnstableApi::class)
internal class StreamRetryPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val error = loadErrorInfo.exception
        val isFinal = error is SessionExpiredException ||
            (error is HttpDataSource.InvalidResponseCodeException && error.responseCode in 400..499 && error.responseCode !in listOf(408, 429))
        return if (isFinal) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
    }
}
