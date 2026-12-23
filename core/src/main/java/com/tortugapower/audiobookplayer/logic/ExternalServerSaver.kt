package com.tortugapower.audiobookplayer.logic

import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.network.ExternalServiceFactory
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Persists a successful media-server sign-in — the one place a new token lands in Room, whatever the
 * sign-in method was (password now; Quick Connect and SSO later), so de-duplication and re-auth
 * semantics can't drift between entry points. Mirrors iOS's `persist(...)` + store `upsert`.
 */
object ExternalServerSaver {
    data class SignIn(
        val type: ExternalServiceType,
        val name: String,
        val url: String,
        val username: String?,
        val token: String?,
        val headers: Map<String, String>?,
        val stableId: String?,
        val userId: String?,
        /** The row a re-authentication started from — see [ExternalServerUpsert]. */
        val replacingId: Long? = null,
        /** AudiobookShelf 2.26+: what renews [token]; kept as the connection's session ([AbsSessions]) */
        val refreshToken: String? = null,
    )

    data class Result(
        val server: ExternalServerEntity,
        /**
         * The row this sign-in replaced, when its token differs and the integration revokes replaced
         * tokens (AudiobookShelf: `POST /logout` with the OLD Bearer; Jellyfin deliberately doesn't
         * revoke on re-auth). The caller fires the revocation — best-effort, in its own scope.
         */
        val staleTokenToRevoke: ExternalServerEntity?,
        /** The replaced session's refresh token, which the revocation ends on the server too (`x-refresh-token`) */
        val staleRefreshToken: String? = null,
    )

    suspend fun save(
        repository: ExternalServerRepository,
        signIn: SignIn,
        sessions: AbsSessions? = AbsSessions.currentOrNull,
    ): Result {
        // Anonymous connects arrive as "" from the form; store null so the UI's
        // `username ?: <anonymous>` fallbacks actually fire.
        val normalizedUsername = signIn.username?.takeIf { it.isNotBlank() }

        // Re-adding the same logical server + account (the natural response to an expired token)
        // replaces the existing row — preserving its id — instead of accumulating duplicates; a
        // server that moved host updates the row the re-auth started from. Mirrors iOS.
        val existing = ExternalServerUpsert.rowToReplace(
            repository.allServers.first(),
            ExternalServerUpsert.Incoming(
                type = signIn.type,
                url = signIn.url,
                username = normalizedUsername,
                userId = signIn.userId,
                replacingId = signIn.replacingId,
            )
        )

        val server = ExternalServerEntity(
            id = existing?.id ?: 0,
            name = signIn.name,
            type = signIn.type,
            url = signIn.url,
            username = normalizedUsername,
            token = signIn.token,
            customHeaders = signIn.headers?.takeIf { it.isNotEmpty() },
            // Re-auth keeps the user's library choice, same as iOS.
            selectedLibraryId = existing?.selectedLibraryId,
            // Re-auth refreshes the server's self-reported stable id — but a connect whose info
            // call happened to fail must not wipe a previously captured one.
            stableId = signIn.stableId ?: existing?.stableId,
            userId = signIn.userId ?: existing?.userId,
        )

        val saved = if (existing != null) {
            repository.updateServer(server)
            server
        } else {
            server.copy(id = repository.saveServer(server))
        }
        if (signIn.type != ExternalServiceType.AUDIOBOOKSHELF) return Result(saved, null)

        // The sign-in's session, or none for a server that returned no refresh token (its token doesn't expire). The
        // session it replaced, if any, is ended on the server with the replaced token.
        val replaced = sessions?.signedIn(saved.id, signIn.url, signIn.userId, signIn.token, signIn.refreshToken)
        val staleToken = replaced?.accessToken ?: existing?.token
        val stale = existing?.takeIf { staleToken != null && staleToken != signIn.token }?.copy(token = staleToken)
        return Result(saved, stale, staleRefreshToken = replaced?.refreshToken?.takeIf { stale != null })
    }

    /**
     * Ends a connection's sign-in on its server, best-effort: [server]'s token, and [refreshToken]'s session where it
     * has one (AudiobookShelf 2.26+). For a connection removed or replaced by a re-auth.
     */
    suspend fun revoke(server: ExternalServerEntity, refreshToken: String?) {
        val token = server.token ?: return
        ExternalServiceFactory.getService(server.type).revokeToken(server.url, token, server.customHeaders, refreshToken)
    }

    /** A removed connection, with the tokens to end its sign-in on the server with ([revoke]) */
    data class Removal(val server: ExternalServerEntity, val refreshToken: String?)

    /**
     * Removes [server]: its session ([AbsSessions.removed]), then its row, as one, whatever happens to the caller. A
     * removal cut short between the two can't leave a session no row points to: a later sign-in to the same account
     * would have its requests' token swapped for that one's. Returns what to [revoke], best-effort.
     */
    suspend fun delete(
        repository: ExternalServerRepository,
        server: ExternalServerEntity,
        sessions: AbsSessions? = AbsSessions.currentOrNull,
    ): Removal = withContext(NonCancellable) {
        val session = sessions?.removed(server.id)
        repository.deleteServer(server)
        Removal(server.copy(token = session?.accessToken ?: server.token), session?.refreshToken)
    }
}
