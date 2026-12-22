package com.tortugapower.audiobookplayer.logic

import coil.intercept.Interceptor
import coil.request.ImageResult

/**
 * Gives a media-server image the session's current token. Browse rows and covers carry headers built when their list
 * loaded, and an AudiobookShelf access token in them expires within the hour ([AbsSessions.currentHeaders]).
 */
class MediaServerImageInterceptor : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val url = request.data.toString()
        val auth = request.headers["Authorization"] ?: return chain.proceed(request)
        val sessions = AbsSessions.currentOrNull ?: return chain.proceed(request)
        val current = sessions.currentHeaders(url, mapOf("Authorization" to auth))?.get("Authorization")
        if (current == null || current == auth) return chain.proceed(request)
        return chain.proceed(request.newBuilder().setHeader("Authorization", current).build())
    }
}
