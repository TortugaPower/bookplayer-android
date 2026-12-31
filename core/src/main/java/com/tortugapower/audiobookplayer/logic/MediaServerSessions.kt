package com.tortugapower.audiobookplayer.logic

import android.content.Context
import com.google.gson.JsonParser
import com.tortugapower.audiobookplayer.core.CoreContext
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.network.ExternalServiceFactory
import com.tortugapower.audiobookplayer.network.SessionExpiredException
import com.tortugapower.audiobookplayer.network.services.AudiobookshelfService
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.Base64

/**
 * The only source of a saved media server's token (iOS `AudiobookShelfSessions`). Whoever sends a request asks as it
 * sends it, by the server's id: a stream, a queued download and a cover outlive the token they'd start with.
 *
 * An AudiobookShelf sign-in is a session since 2.26.0, and nothing else from 3.0.0: an access token that lasts an hour
 * by default, and a refresh token (30 days, 7 before 2.31.0) that buys the next pair, once. Both live in the server's
 * row ([ExternalServerEntity.token], [ExternalServerEntity.refreshToken]). Jellyfin's token and an older
 * AudiobookShelf's don't expire: they come with no refresh token, and go out as they are. A Jellyfin one that's refused
 * is replaced by the one of the server's other address, when it's saved here at two.
 *
 * One instance for the whole process ([shared]), since a refresh token sent twice can end the session.
 */
class MediaServerSessions(val servers: ExternalServerRepository) {

    /** A refresh runs here, not in its caller: the server replaces the pair as it answers, so it must get saved. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The refreshes under way, by server */
    private val refreshes = mutableMapOf<Long, Deferred<ExternalServerEntity>>()

    /**
     * Sends a request to the server saved as [serverId]. [request] gets that server with a token that's good now, and
     * throws [SessionExpiredException] when it's answered 401: it then runs once more, with another token.
     *
     * Throws [SessionExpiredException] when only signing in again helps, and an [IOException] when the session couldn't
     * be renewed for now (the server is away or failing): it's kept, and asking later may work.
     */
    suspend fun <T> send(serverId: Long, request: suspend (ExternalServerEntity) -> T): T {
        val server = ready(serverId)
        return try {
            request(server)
        } catch (e: SessionExpiredException) {
            if (server.type == ExternalServiceType.JELLYFIN) return sendWithAnotherToken(server, e, request)
            request(ready(serverId, refused = server.token))
        }
    }

    /**
     * Sends a Jellyfin request [refused] with a 401 once more, with the token of another of the server's addresses: signing
     * in again there ended this one's (Jellyfin keeps one per user and device). It's saved in this row only once it works. A
     * copy of the server on another machine has its id and refuses it, and away from home the 401 can be another device's,
     * with this row's own token still good. A 403 says nothing of the token.
     */
    private suspend fun <T> sendWithAnotherToken(
        server: ExternalServerEntity,
        refused: SessionExpiredException,
        request: suspend (ExternalServerEntity) -> T,
    ): T {
        if (!refused.tokenRefused) throw SessionExpiredException(server.id)
        val now = servers.getServerById(server.id) ?: throw IOException("The media server isn't saved any more")
        // Another request found it, or it was signed in to again, meanwhile
        if (now.token != server.token) return request(now)
        val other = ExternalServiceUtils.otherAddresses(servers.allServers.first(), server).find { it.token != server.token }
            ?: throw SessionExpiredException(server.id)
        return request(server.copy(token = other.token)).also {
            servers.updateServer(server.id) { saved -> if (saved.token == server.token) saved.copy(token = other.token) else saved }
        }
    }

    /**
     * The saved server [url] is on, or null for any other URL. A cloud link must go out bare: S3 refuses a request that
     * carries a second authorization. Two servers can share a host (a proxy's subpaths), so the longest address wins.
     */
    suspend fun serverFor(url: String): ExternalServerEntity? {
        val saved = servers.allServers.first()
        val server = saved.filter { url.startsWith(ExternalServiceUtils.sanitizeUrl(it.url)) }
            .maxByOrNull { ExternalServiceUtils.sanitizeUrl(it.url).length }
        if (server?.type != ExternalServiceType.JELLYFIN) return server
        // Two users can be signed in to at one address: a book goes with the one it was looked up for
        return ExternalServiceUtils.candidates(saved, server.type, ExternalServiceUtils.stableHostId(server))
            .find { ExternalServiceUtils.sanitizeUrl(it.url) == ExternalServiceUtils.sanitizeUrl(server.url) } ?: server
    }

    /** The headers for a request to [url] sent now, for a reader that takes them ready-made. Null as [serverFor]. */
    suspend fun headersFor(url: String): Map<String, String>? =
        serverFor(url)?.let { ExternalServiceUtils.requestHeaders(ready(it.id)) }

    /**
     * Refreshes the sessions nothing has refreshed for a day, each time the app is opened: a server that's only saved
     * would otherwise ask for the password once its refresh token expired. Nothing is said: a server that's away is
     * tried again next time, and a session that has ended is told when it's needed.
     */
    suspend fun renewUnused() {
        for (server in servers.allServers.first()) {
            val issuedAt = claim(server.token, "iat") ?: continue
            if (server.refreshToken == null || System.currentTimeMillis() - issuedAt < RENEWAL_INTERVAL_MS) continue
            scope.launch { runCatching { refreshed(server) } }
        }
    }

    /** Signs out of a server that was removed, or signed in to again. Nobody waits, and the screen it's for closes. */
    fun end(server: ExternalServerEntity) {
        scope.launch { ExternalServiceFactory.getService(server.type).revokeToken(server) }
    }

    /** The server with a token to send now, other than [refused], the one it just answered 401 to */
    private suspend fun ready(serverId: Long, refused: String? = null): ExternalServerEntity {
        val server = servers.getServerById(serverId) ?: throw IOException("The media server isn't saved any more")
        val timeLeft = claim(server.token, "exp")?.let { it - System.currentTimeMillis() } ?: Long.MAX_VALUE
        val works = server.token != refused && timeLeft > 0
        if (server.refreshToken == null) return if (works) server else throw SessionExpiredException(serverId)
        if (works && timeLeft >= REFRESH_MARGIN_MS) return server
        return try {
            refreshed(server)
        } catch (e: IOException) {
            // Refreshed ahead of time, the token in hand is still good
            if (works) server else throw e
        }
    }

    /** One refresh per server at a time: whoever asks while one runs shares it, and leaving doesn't end it */
    private suspend fun refreshed(server: ExternalServerEntity): ExternalServerEntity =
        synchronized(refreshes) {
            refreshes.getOrPut(server.id) {
                // Started once it's in the map, or it could end before it's recorded
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        refresh(server)
                    } catch (e: Exception) {
                        // An unreadable answer, a full disk: not the session's end, and an OkHttp call can only fail with
                        // an IOException (SessionExpiredException is one)
                        throw e as? IOException ?: IOException("Couldn't renew the session", e)
                    } finally {
                        synchronized(refreshes) { refreshes.remove(server.id) }
                    }
                }
            }
        }.await()

    private suspend fun refresh(asked: ExternalServerEntity): ExternalServerEntity {
        val server = servers.getServerById(asked.id) ?: throw IOException("The media server isn't saved any more")
        // Renewed, or signed in to again, after the caller read it
        if (server.token != asked.token) return server
        val spent = server.refreshToken ?: throw SessionExpiredException(server.id)
        val pair = AudiobookshelfService().refreshSession(server)
        val saved = servers.updateServer(server.id) { now ->
            when {
                // Signed in to again meanwhile: that session stands
                now.refreshToken != spent -> now
                pair == null -> now.copy(refreshToken = null)
                else -> now.copy(token = pair.currentToken, refreshToken = pair.refreshToken ?: spent)
            }
        } ?: throw IOException("The media server isn't saved any more")
        if (saved.refreshToken == null) throw SessionExpiredException(server.id)
        return saved
    }

    companion object {
        /** A token with less than this left is refreshed before it's used: a stream starts and a lookup ends on it */
        private const val REFRESH_MARGIN_MS = 5 * 60_000L
        private const val RENEWAL_INTERVAL_MS = 24 * 60 * 60_000L

        @Volatile
        private var instance: MediaServerSessions? = null

        fun shared(context: Context = CoreContext.appContext): MediaServerSessions = instance ?: synchronized(this) {
            instance ?: MediaServerSessions(ExternalServerRepository(AppDatabase.getDatabase(context).externalServerDao()))
                .also { instance = it }
        }

        /**
         * A time a JWT states (`iat`, `exp`), in epoch ms, read without checking its signature (the server does). Null
         * when it states none: a legacy AudiobookShelf token has no `exp`, and Jellyfin's isn't a JWT.
         */
        private fun claim(token: String?, name: String): Long? = runCatching {
            val payload = String(Base64.getUrlDecoder().decode(token!!.split('.')[1]))
            JsonParser.parseString(payload).asJsonObject.get(name).asLong * 1000
        }.getOrNull()
    }
}

/** What a request to a saved server carries instead of headers: [authorizeSavedServers] gets them as it's sent. */
data class SavedServer(val id: Long)

/**
 * Has the client authorise the requests tagged with a [SavedServer], through [MediaServerSessions.send]: a call fails
 * with [SessionExpiredException] when the user has to sign in again. The headers ride only the hops that stay on the
 * server ([ExternalServiceUtils.originPinnedHeaders]). Requests without the tag are left alone.
 */
fun OkHttpClient.Builder.authorizeSavedServers(sessions: () -> MediaServerSessions = { MediaServerSessions.shared() }) =
    addInterceptor { chain ->
        val request = chain.request()
        val saved = request.tag(SavedServer::class.java) ?: return@addInterceptor chain.proceed(request)
        runBlocking {
            sessions().send(saved.id) { server ->
                val headers = ExternalServiceUtils.originPinnedHeaders(request.url.toString(), ExternalServiceUtils.requestHeaders(server))
                val response = chain.proceed(request.newBuilder().tag(Interceptor::class.java, headers).build())
                // A 401 from wherever a redirect led says nothing about this server's token
                if (response.code == 401 && ExternalServiceUtils.sameOrigin(response.request.url, request.url)) {
                    response.close()
                    throw SessionExpiredException(server.id)
                }
                response
            }
        }
    }.addNetworkInterceptor { chain ->
        chain.request().tag(Interceptor::class.java)?.intercept(chain) ?: chain.proceed(chain.request())
    }
