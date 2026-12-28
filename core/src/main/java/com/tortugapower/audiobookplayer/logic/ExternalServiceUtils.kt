package com.tortugapower.audiobookplayer.logic

import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor

object ExternalServiceUtils {
    fun sanitizeUrl(url: String): String {
        return if (url.endsWith("/")) url else "$url/"
    }

    fun calculatePage(startIndex: Int, limit: Int): Int {
        if (limit <= 0) return 0
        return startIndex / limit
    }

    fun mergeHeaders(headers: Map<String, String>?, key: String, value: String): Map<String, String> {
        return (headers ?: emptyMap()) + mapOf(key to value)
    }

    /**
     * Canonical identity of a server URL for duplicate detection: lowercases scheme and host,
     * drops explicit default ports, and trims trailing slashes — so trailing-slash, port, and
     * case variants of the same logical server don't accumulate as separate connections.
     * Mirrors iOS's `canonicalDedupKey`.
     */
    fun canonicalServerKey(url: String): String {
        val fallback = url.trim().trimEnd('/').lowercase()
        val uri = try {
            java.net.URI(url.trim())
        } catch (e: Exception) {
            return fallback
        }
        val scheme = uri.scheme?.lowercase() ?: return fallback
        val host = uri.host?.lowercase() ?: return fallback
        val defaultPort = if (scheme == "https") 443 else 80
        val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
        val path = uri.path?.trimEnd('/') ?: ""
        return "$scheme://$host$port$path"
    }

    /**
     * User-configured headers that are safe to apply to API requests: drops any `Authorization`
     * entry (case-insensitive) so a custom header can never clobber the service's own auth token.
     * Mirrors iOS's JellyfinHeaderInjector behavior.
     */
    fun sanitizeCustomHeaders(headers: Map<String, String>?): Map<String, String>? {
        return headers
            ?.mapKeys { it.key.trim() }
            ?.filterKeys { !it.equals("Authorization", ignoreCase = true) }
            // OkHttp throws IllegalArgumentException at REQUEST time for non-ASCII header names or
            // control chars in values — and since headers are persisted, one bad entry bricked the
            // integration with a crash on every request (BOOKPLAYER-B: a Cyrillic header name).
            // Drop illegal entries instead: name must be an RFC 7230 token, value printable ASCII.
            ?.filter { (name, value) -> isLegalHeaderName(name) && isLegalHeaderValue(value) }
    }

    private fun isLegalHeaderName(name: String): Boolean =
        name.isNotEmpty() && name.all { it in "!#${'$'}%&'*+-.^_`|~" || it.isLetterOrDigit() && it.code < 128 }

    private fun isLegalHeaderValue(value: String): Boolean =
        value.all { it == '\t' || it.code in 0x20..0x7e }

    /**
     * The headers of a stream/download/artwork request to an external server: the user's custom headers plus
     * the service-specific Authorization header.
     */
    fun playbackHeaders(type: ExternalServiceType, token: String?, headers: Map<String, String>? = null): Map<String, String>? {
        if (token == null) return headers
        val auth = when (type) {
            ExternalServiceType.JELLYFIN -> "MediaBrowser Token=\"$token\""
            ExternalServiceType.AUDIOBOOKSHELF -> "Bearer $token"
        }
        return mergeHeaders(headers, "Authorization", auth)
    }

    /**
     * [playbackHeaders] for [server], whose token must be good now: only the server [MediaServerSessions] hands out
     * is, never a copy kept from earlier.
     */
    fun requestHeaders(server: ExternalServerEntity): Map<String, String> =
        playbackHeaders(server.type, server.token, sanitizeCustomHeaders(server.customHeaders)).orEmpty()

    /** The service type behind a resource's `providerName`, or null for other providers (hardcover). */
    fun serviceTypeFor(providerName: String): ExternalServiceType? = when (providerName.lowercase()) {
        "jellyfin" -> ExternalServiceType.JELLYFIN
        "audiobookshelf" -> ExternalServiceType.AUDIOBOOKSHELF
        else -> null
    }

    /**
     * The stable, cross-device hostId value written on external resources at import and matched
     * at resolution: the server's SELF-REPORTED id when it gave one, else the canonical URL key.
     * THE hostId contract (iOS follows it): `hostId := stableId ?: canonicalServerKey(url)`.
     */
    fun stableHostId(server: ExternalServerEntity): String =
        server.stableId ?: canonicalServerKey(server.url)

    /**
     * The saved server that can serve [resource], by the stable hostId contract. Candidates are
     * limited to the resource's provider type, then matched by the server's self-reported stable
     * id (case-insensitive — Jellyfin reports lowercase hex; ABS has no id), then by canonical
     * URL key (covers ABS, servers that never reported an id, and URL-fallback hostIds), then by an
     * address the server had before ([ExternalServerEntity.oldAddresses]). No other
     * fallback: null means "this device has no matching server configured", which playback turns
     * into the connect-your-server prompt. The single resolution used by streaming-URL rebuild,
     * downloads, artwork backfill, and external progress push, so "which server
     * owns this item" can't drift between them. Takes the [ExternalServerRepository] — never the
     * DAO — because stored credentials are encrypted at rest: a DAO-read server carries a
     * ciphertext token, which media servers reject with 401.
     */
    suspend fun serverForResource(servers: ExternalServerRepository, resource: ExternalResourceEntity): ExternalServerEntity? {
        val type = serviceTypeFor(resource.providerName) ?: return null
        return serverForHost(servers.allServers.first(), type, resource.hostId)
    }

    /** [serverForResource]'s rule, for the server among [servers] that books with this [hostId] are on */
    fun serverForHost(servers: List<ExternalServerEntity>, type: ExternalServiceType, hostId: String?): ExternalServerEntity? {
        if (hostId == null) return null
        val candidates = servers.filter { it.type == type }
        return candidates.find { it.stableId?.equals(hostId, ignoreCase = true) == true }
            ?: candidates.find { canonicalServerKey(it.url) == hostId }
            ?: candidates.find { hostId in it.oldAddresses.orEmpty() }
    }

    /** What the connect-your-server dialog needs. [bookUuid] plays once the server is connected. */
    data class MissingServer(val type: ExternalServiceType, val hostId: String?, val bookUuid: String) {
        /**
         * The address the book was imported from when its hostId is one (ABS always; Jellyfin when the server never
         * reported an id), so the user knows which server to add. Null for an id, which means nothing to them.
         */
        val address: String? = hostId?.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        }
    }

    /**
     * The server to prompt "connect your server" for, or null when connecting one wouldn't help: the book has
     * local audio, isn't one that streams, may have a cloud copy, or its server is configured. The pure decision
     * behind PlaybackManager's connect-your-server dialog, extracted here so it's testable without the playback
     * singleton.
     *
     * [hasRemoteUrl] alone doesn't make a cloud copy: the API signs a link for every PRO book, and one that was only
     * ever streamed has no file behind it. [connectionLost]: the link failed for lack of a connection, so it may have
     * (a volume keeps its stream link after its files are uploaded).
     */
    suspend fun missingServerPrompt(
        servers: ExternalServerRepository,
        resources: List<ExternalResourceEntity>,
        hasLocalFile: Boolean,
        hasRemoteUrl: Boolean,
        connectionLost: Boolean = false,
    ): MissingServer? {
        if (hasLocalFile) return null
        val resource = resources.firstOrNull(MediaServerStreams::streams) ?: return null
        if (hasRemoteUrl && (connectionLost || resource.syncStatus != ExternalResourceEntity.STATUS_STREAM)) return null
        if (serverForResource(servers, resource) != null) return null
        val type = serviceTypeFor(resource.providerName) ?: return null
        val missing = MissingServer(type, resource.hostId, resource.libraryItemUuid)
        // An ABS book knows its server by address only. 1.1.3 to 1.2.x stored "server-settings" for every server
        // (MIGRATION_10_11 leaves those books as they are): no sign-in would match it.
        return missing.takeUnless { type == ExternalServiceType.AUDIOBOOKSHELF && it.address == null }
    }

    /**
     * The provider's whole-item audio URL for [resource] on [server], or null when it has none: what a
     * Jellyfin book streams and downloads from ([MediaServerStreams]). AudiobookShelf has none — its item
     * download is a zip for any book in a folder — so its books stream per file ([MediaServerStreams]).
     * The Jellyfin URL carries no token — Jellyfin 12 ignores `api_key`, and a URL token leaks into logs
     * and the task table — so every request for it needs the provider's header auth ([MediaServerSessions]).
     */
    fun downloadUrlFor(server: ExternalServerEntity, resource: ExternalResourceEntity): String? {
        val path = when (serviceTypeFor(resource.providerName)) {
            ExternalServiceType.JELLYFIN -> "Items/${resource.providerId}/Download"
            ExternalServiceType.AUDIOBOOKSHELF, null -> return null
        }
        return "${sanitizeUrl(server.url)}$path"
    }

    /**
     * The saved server behind [resource] when [url] is on it, so a download of [url] goes out as a request to it.
     * Null when [url] is anywhere else: a BookPlayer-cloud presigned URL must go out bare, since S3
     * rejects a request that carries a second auth mechanism.
     */
    suspend fun serverServing(
        servers: ExternalServerRepository,
        resource: ExternalResourceEntity,
        url: String,
    ): ExternalServerEntity? =
        serverForResource(servers, resource)?.takeIf { url.startsWith(sanitizeUrl(it.url)) }

    /**
     * A network interceptor that adds [headers] to each hop of a request only while it stays on [url]'s
     * origin (scheme, host and port — the rule OkHttp applies to `Authorization` on redirects). OkHttp
     * keeps every other header across a cross-host redirect, and custom headers are often Cloudflare
     * Access secrets; playback pins its headers to the server's host the same way.
     */
    fun originPinnedHeaders(url: String, headers: Map<String, String>): Interceptor {
        val origin = url.toHttpUrlOrNull()
        return Interceptor { chain ->
            val request = chain.request()
            if (!sameOrigin(request.url, origin)) return@Interceptor chain.proceed(request)
            val pinned = request.newBuilder()
            headers.forEach { (name, value) -> pinned.header(name, value) }
            chain.proceed(pinned.build())
        }
    }

    /** Whether [url] is on [origin]'s scheme, host and port */
    fun sameOrigin(url: HttpUrl, origin: HttpUrl?): Boolean =
        origin != null && url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port
}
