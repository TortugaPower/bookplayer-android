package com.tortugapower.audiobookplayer.service

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.tortugapower.audiobookplayer.network.SessionRefreshFailedException

/**
 * The player's HTTP source: each open carries the headers of the media server the URL is on ([headersFor]), and
 * nothing for any other host. A stream answered 401 is opened once more with the headers [headersAfterRejection]
 * gives (an AudiobookShelf session's refreshed token), so a token the server stopped taking before the device's
 * clock said it would doesn't stop the book. When the server ended the session, the 401 stands (the app asks to
 * sign in again); when the refresh failed otherwise, the open fails as a network error, not a signed-out one.
 */
@OptIn(UnstableApi::class)
internal class AuthorizedHttpDataSource(
    private val delegate: HttpDataSource,
    private val headersFor: (Uri) -> Map<String, String>?,
    private val headersAfterRejection: (Uri, Map<String, String>) -> Map<String, String>?,
) : HttpDataSource by delegate {

    override fun open(dataSpec: DataSpec): Long {
        val headers = headersFor(dataSpec.uri)
        send(headers)
        return try {
            delegate.open(dataSpec)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode != 401 || headers == null) throw e
            val retry = try {
                headersAfterRejection(dataSpec.uri, headers)
            } catch (failed: SessionRefreshFailedException) {
                throw HttpDataSource.HttpDataSourceException(
                    failed, dataSpec, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            } ?: throw e
            delegate.close()
            send(retry)
            delegate.open(dataSpec)
        }
    }

    /** Only [headers]: a previous open's never carry over to another host's request */
    private fun send(headers: Map<String, String>?) {
        delegate.clearAllRequestProperties()
        headers?.forEach { (name, value) -> delegate.setRequestProperty(name, value) }
    }
}
