package com.tortugapower.audiobookplayer.logic

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import com.tortugapower.audiobookplayer.core.CoreContext
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.network.SessionExpiredException
import com.tortugapower.audiobookplayer.network.SessionRefreshFailedException
import com.tortugapower.audiobookplayer.network.services.AbsRefresh
import com.tortugapower.audiobookplayer.network.services.AudiobookshelfService
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.KeystoreTokenCipher
import com.tortugapower.audiobookplayer.repository.TokenCipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * An AudiobookShelf sign-in that expires (ABS 2.26+): the access token requests carry, a JWT that lasts an hour by
 * default, and the refresh token that gets the next pair. Refresh tokens rotate on every use.
 */
data class AbsSession(
    // Stored as JSON: named, so a release build's renamed fields can't change the keys between versions
    @SerializedName("serverUrl") val serverUrl: String,
    @SerializedName("userId") val userId: String,
    @SerializedName("accessToken") val accessToken: String,
    @SerializedName("refreshToken") val refreshToken: String,
)

/**
 * Where the sessions are kept, one entry per connection id. Apart from the connections themselves: a copy of a
 * connection read before a refresh, saved again, must not write back a refresh token the server has since retired.
 * Apart from each other too: an entry that can't be opened holds back only its own connection, whose next sign-in
 * replaces it.
 */
interface AbsSessionStore {
    /**
     * What's kept, by connection id: a session, or null for an entry that's there but can't be opened. Throws when
     * nothing can be read (not the same as nothing kept, which is an empty map).
     */
    suspend fun read(): Map<Long, AbsSession?>

    /** Keeps [session] as connection [serverId]'s, or deletes its entry when null */
    suspend fun write(serverId: Long, session: AbsSession?)
}

private val Context.absSessionsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "abs_sessions",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * One value per connection in its own DataStore file, each sealed with the credentials key; out of backups (another
 * device can't open it)
 */
class DataStoreAbsSessionStore(
    private val dataStore: DataStore<Preferences>,
    private val cipher: TokenCipher = KeystoreTokenCipher,
) : AbsSessionStore {
    private val gson = Gson()

    private fun key(serverId: Long) = stringPreferencesKey("$PREFIX$serverId")

    // Keystore calls: never on the caller's thread, which can be Main
    override suspend fun read(): Map<Long, AbsSession?> = withContext(Dispatchers.Default) {
        dataStore.data.first().asMap().mapNotNull { (key, value) ->
            val serverId = key.name.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.toLongOrNull() ?: return@mapNotNull null
            serverId to (value as? String)?.let(::open)
        }.toMap()
    }

    /** The session sealed in [sealed], or null when it can't be opened (the cipher answers "" for that) */
    private fun open(sealed: String): AbsSession? {
        val json = cipher.decrypt(sealed).takeIf { it.isNotEmpty() } ?: return null
        return try {
            gson.fromJson(json, AbsSession::class.java)
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun write(serverId: Long, session: AbsSession?) {
        if (session == null) {
            dataStore.edit { it.remove(key(serverId)) }
            return
        }
        val sealed = withContext(Dispatchers.Default) { cipher.encrypt(gson.toJson(session)) }
        dataStore.edit { it[key(serverId)] = sealed }
    }

    companion object {
        private const val PREFIX = "session_"

        fun forApp(context: Context) = DataStoreAbsSessionStore(context.absSessionsDataStore)
    }
}

/** What a JWT's payload says; the signature isn't checked (the server does that) */
object Jwt {
    private fun payload(token: String) = try {
        val part = token.split('.').takeIf { it.size == 3 }?.get(1) ?: return null
        val bytes = java.util.Base64.getUrlDecoder().decode(part)
        JsonParser.parseString(String(bytes, Charsets.UTF_8)).takeIf { it.isJsonObject }?.asJsonObject
    } catch (e: Exception) {
        null
    }

    /** When the token expires (epoch ms), or null when it says nothing (not a JWT, or no `exp`) */
    fun expiresAtMs(token: String): Long? = epochMs(token, "exp")

    /** When the token was issued (epoch ms, `iat`), or null when it doesn't say */
    fun issuedAtMs(token: String): Long? = epochMs(token, "iat")

    private fun epochMs(token: String, claim: String): Long? =
        payload(token)?.get(claim)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong?.times(1000)

    /** The user the token is for (ABS's `userId` claim), or null for a token that isn't a JWT */
    fun userId(token: String): String? =
        payload(token)?.get("userId")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
}

/**
 * Hands out AudiobookShelf tokens (iOS parity), one per process ([current]). A connection with a session gets its
 * access token, refreshed first when it has under [REFRESH_MARGIN_MS] left; one without (a server before 2.26.0) keeps
 * the legacy token it signed in with, which never expires.
 *
 * - One refresh per session at a time: callers wait for the running one and take its token. It runs in this object's
 *   own scope, not the caller's: a caller that leaves (a lookup's timeout, a cover scrolled away) can't cancel a
 *   refresh whose rotated pair still has to be stored, or the next refresh would send a spent token and end the session.
 * - A refresh the server answers 401 ends the session (deleted; the old token is used, and the request's 401 says
 *   "sign in again"); one that fails otherwise leaves it, and no refresh is sent for [RETRY_PAUSE_MS] after it (an
 *   unexpired token is used meanwhile). Its result is never saved over a session removed or replaced (a re-auth)
 *   meanwhile.
 * - A request answered 401 is refreshed and sent once more ([withToken], [refreshedAfterRejection]). A refresh that
 *   failed then is a [SessionRefreshFailedException], an [java.io.IOException]: the request is retried later, as for
 *   a server that didn't answer, rather than given up as signed out.
 * - A request built earlier ([currentHeaders]: the player's headers, a cover's) gets its session's current token, found
 *   by the token's `userId` and the server's address.
 *   The player's stream answered 401 is sent once more with a refreshed one too ([headersAfterRejection]).
 */
class AbsSessions(
    private val store: AbsSessionStore,
    private val servers: suspend (Long) -> ExternalServerEntity?,
    private val refresher: suspend (url: String, refreshToken: String, headers: Map<String, String>?) -> AbsRefresh,
    private val now: () -> Long = System::currentTimeMillis,
    /** Where refreshes run: lives as long as the process */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Ends a rotated pair nothing will use (best effort: failures are the caller's to swallow) */
    private val revoker: suspend (url: String, accessToken: String, refreshToken: String?, headers: Map<String, String>?) -> Unit = { _, _, _, _ -> },
) {
    private val lock = Mutex()
    /** Null until read; stays null while the store can't be read, and then nothing is written over it */
    private var sessions: Map<Long, AbsSession>? = null
    /** Connections whose entry is kept but can't be opened: no session, until a sign-in or a removal replaces it */
    private val unreadable = mutableSetOf<Long>()
    /** Connections whose session in memory wasn't saved (a write failed): written again by the next change or read */
    private val unsaved = mutableSetOf<Long>()
    /** The refresh running for each session */
    private val refreshes = mutableMapOf<Long, Deferred<Refresh>>()
    /** When each session's last refresh failed (not ended): none is sent again until [RETRY_PAUSE_MS] later */
    private val failedAt = mutableMapOf<Long, Long>()

    /** How a refresh went */
    private sealed interface Refresh {
        data class Token(val token: String) : Refresh
        /** No session left: the server ended it, or it was removed */
        data object Ended : Refresh
        /** The server couldn't be asked, or didn't give a new pair: the session stays */
        data object Failed : Refresh
    }

    private suspend fun loaded(): Map<Long, AbsSession>? {
        sessions?.let { return it }
        return try {
            val kept = store.read()
            kept.forEach { (serverId, session) -> if (session == null) unreadable += serverId }
            if (unreadable.isNotEmpty()) Log.w(TAG, "${unreadable.size} sessions couldn't be opened")
            kept.mapNotNull { (serverId, session) -> session?.let { serverId to it } }.toMap().also { sessions = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't read the sessions: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * Changes connection [serverId]'s session, unless nothing could be read: then nothing is written over it. An entry
     * that can't be opened reads as none, and is replaced (a sign-in, a removal). Memory takes the change even when the
     * write fails (a full disk): a rotated pair's old refresh token is already spent, so it's the only one that works.
     * The write is tried again by the next change or read.
     */
    private suspend fun change(serverId: Long, edit: (AbsSession?) -> AbsSession?) = lock.withLock {
        val current = loaded() ?: return@withLock
        val before = current[serverId]
        val next = edit(before)
        if (next != before || serverId in unreadable) {
            sessions = if (next == null) current - serverId else current + (serverId to next)
            unreadable -= serverId
            unsaved += serverId
        }
        saveUnsaved()
    }

    /** Under [lock], with [sessions] read */
    private suspend fun saveUnsaved() {
        val kept = sessions ?: return
        for (serverId in unsaved.toList()) {
            try {
                store.write(serverId, kept[serverId])
                unsaved -= serverId
            } catch (e: CancellationException) {
                // Left unsaved: memory has it, and the next change or read writes it
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't save a session: ${e.javaClass.simpleName}")
            }
        }
    }

    suspend fun session(serverId: Long): AbsSession? = lock.withLock {
        val kept = loaded() ?: return@withLock null
        if (unsaved.isNotEmpty()) saveUnsaved()
        kept[serverId]
    }

    /**
     * A sign-in for connection [serverId]: its session, or none for a server that returned no refresh token (it keeps
     * working on its legacy token). Returns the session it replaced, whose refresh token the caller ends on the server.
     */
    suspend fun signedIn(serverId: Long, serverUrl: String, userId: String?, accessToken: String?, refreshToken: String?): AbsSession? {
        var replaced: AbsSession? = null
        val session = if (accessToken != null && refreshToken != null) {
            (Jwt.userId(accessToken) ?: userId)?.let { AbsSession(serverUrl, it, accessToken, refreshToken) }
        } else {
            null
        }
        change(serverId) { current ->
            replaced = current
            session
        }
        // A new sign-in is a new start: a failure of the one it replaced doesn't hold its refreshes back
        synchronized(refreshes) { failedAt -= serverId }
        return replaced?.takeIf { it.refreshToken != session?.refreshToken }
    }

    /** Connection [serverId] was removed: its session goes, and is returned for the caller to end on the server */
    suspend fun removed(serverId: Long): AbsSession? {
        var removed: AbsSession? = null
        change(serverId) { current ->
            removed = current
            null
        }
        return removed
    }

    /** The token [server]'s requests carry now: its session's, refreshed first when it's about to expire */
    suspend fun tokenFor(server: ExternalServerEntity): String? {
        if (server.type != ExternalServiceType.AUDIOBOOKSHELF) return server.token
        val session = session(server.id) ?: return server.token
        if (!expiringSoon(session.accessToken)) return session.accessToken
        val refreshed = refresh(server, session.accessToken)
        return (refreshed as? Refresh.Token)?.token ?: session(server.id)?.accessToken ?: session.accessToken
    }

    /**
     * A request with [rejected] was answered 401: the token to send it once more with, or null when there's none (no
     * session, or the server ended it). Another caller's newer token is used as is.
     *
     * @throws SessionRefreshFailedException when the refresh failed otherwise (or one failed moments ago): the session
     * stays, and the request is worth retrying later.
     */
    suspend fun refreshedAfterRejection(server: ExternalServerEntity, rejected: String?): String? {
        if (server.type != ExternalServiceType.AUDIOBOOKSHELF) return null
        val session = session(server.id) ?: return null
        if (rejected != null && session.accessToken != rejected) return session.accessToken
        return when (val refreshed = refresh(server, session.accessToken)) {
            is Refresh.Token -> refreshed.token
            Refresh.Ended -> null
            Refresh.Failed -> throw SessionRefreshFailedException()
        }
    }

    /** Runs [block] with [server]'s token; a [SessionExpiredException] is refreshed and run once more */
    suspend fun <T> withToken(server: ExternalServerEntity, block: suspend (String) -> T): T? {
        val token = tokenFor(server) ?: return null
        return try {
            block(token)
        } catch (e: SessionExpiredException) {
            val retry = refreshedAfterRejection(server, token) ?: throw e
            block(retry)
        }
    }

    /**
     * [headers] for a request to [url] made with them now: a bearer token that belongs to a session (its `userId`, on
     * that server) is swapped for the session's current one. Anything else is left alone: a legacy token, another
     * server's, or a server's without a session.
     */
    suspend fun currentHeaders(url: String, headers: Map<String, String>?): Map<String, String>? {
        if (headers == null) return null
        val bearer = bearerSession(url, headers) ?: return headers
        // The connection is read (a Keystore call) only to refresh: covers call this on the main thread
        val current = if (!expiringSoon(bearer.session.accessToken)) {
            bearer.session.accessToken
        } else {
            withContext(Dispatchers.IO) { servers(bearer.serverId) }?.let { tokenFor(it) } ?: bearer.session.accessToken
        }
        if (current == null || current == bearer.token) return headers
        return headers + (bearer.header to "$BEARER$current")
    }

    /** [currentHeaders] for a caller that can't suspend (the player's data source; never the main thread) */
    fun currentHeadersBlocking(url: String, headers: Map<String, String>?): Map<String, String>? =
        runBlocking { currentHeaders(url, headers) }

    /**
     * A request to [url] with [headers] was answered 401: the headers to send it once more with, its session's token
     * refreshed ([refreshedAfterRejection]). Null when there's nothing to retry with: the token isn't a session's, or
     * the server ended it.
     *
     * @throws SessionRefreshFailedException when the refresh failed but the session stays
     */
    suspend fun headersAfterRejection(url: String, headers: Map<String, String>): Map<String, String>? {
        val bearer = bearerSession(url, headers) ?: return null
        val server = withContext(Dispatchers.IO) { servers(bearer.serverId) } ?: return null
        val retry = refreshedAfterRejection(server, bearer.token) ?: return null
        return headers + (bearer.header to "$BEARER$retry")
    }

    /** [headersAfterRejection] for a caller that can't suspend (the player's data source; never the main thread) */
    fun headersAfterRejectionBlocking(url: String, headers: Map<String, String>): Map<String, String>? =
        runBlocking { headersAfterRejection(url, headers) }

    /** A bearer token in a request's headers, and the session it belongs to */
    private class Bearer(val header: String, val token: String, val serverId: Long, val session: AbsSession)

    /** The session [headers]' bearer token belongs to: its `userId`, on the server [url] is on */
    private suspend fun bearerSession(url: String, headers: Map<String, String>): Bearer? {
        val (name, value) = headers.entries.firstOrNull { it.key.equals("Authorization", ignoreCase = true) }?.toPair()
            ?: return null
        if (!value.startsWith(BEARER)) return null
        val token = value.removePrefix(BEARER)
        val userId = Jwt.userId(token) ?: return null
        val requestKey = ExternalServiceUtils.canonicalServerKey(url)
        val (serverId, session) = lock.withLock { loaded() }.orEmpty().entries
            .firstOrNull { (_, s) -> s.userId == userId && isUnder(requestKey, ExternalServiceUtils.canonicalServerKey(s.serverUrl)) }
            ?.toPair() ?: return null
        return Bearer(name, token, serverId, session)
    }

    private fun isUnder(requestKey: String, serverKey: String) =
        requestKey == serverKey || requestKey.startsWith("$serverKey/")

    private fun expiringSoon(token: String): Boolean {
        val expiresAt = Jwt.expiresAtMs(token) ?: return false
        return expiresAt - now() < refreshMargin(token, expiresAt)
    }

    /**
     * [REFRESH_MARGIN_MS], or a quarter of the token's lifetime when that's shorter: a server set to issue tokens for 5
     * minutes or less would otherwise have every request refresh first.
     */
    private fun refreshMargin(token: String, expiresAt: Long): Long {
        val issuedAt = Jwt.issuedAtMs(token) ?: return REFRESH_MARGIN_MS
        val lifetime = expiresAt - issuedAt
        return if (lifetime > 0) minOf(REFRESH_MARGIN_MS, lifetime / 4) else REFRESH_MARGIN_MS
    }

    /**
     * Replaces [stale], one refresh per session at a time, in [scope]: callers wait for the running one, and one that
     * started after it finds [stale] replaced and takes the new token. Within [RETRY_PAUSE_MS] of a failed one, none
     * is sent: [Refresh.Failed] at once, so requests while the server is down don't each wait out another refresh.
     */
    private suspend fun refresh(server: ExternalServerEntity, stale: String): Refresh {
        val running = synchronized(refreshes) {
            refreshes[server.id]?.takeIf { it.isActive } ?: run {
                val failed = failedAt[server.id]
                if (failed != null && now() - failed in 0 until RETRY_PAUSE_MS) return Refresh.Failed
                null
            } ?: scope.async { refreshNow(server, stale) }.also { started ->
                refreshes[server.id] = started
                started.invokeOnCompletion { synchronized(refreshes) { if (refreshes[server.id] === started) refreshes.remove(server.id) } }
            }
        }
        return running.await()
    }

    private suspend fun refreshNow(server: ExternalServerEntity, stale: String): Refresh {
        val session = session(server.id) ?: return Refresh.Ended
        if (session.accessToken != stale) return Refresh.Token(session.accessToken)
        val headers = ExternalServiceUtils.sanitizeCustomHeaders(server.customHeaders)
        when (val outcome = refresher(session.serverUrl, session.refreshToken, headers)) {
            is AbsRefresh.Refreshed -> {
                synchronized(refreshes) { failedAt -= server.id }
                val next = session.copy(accessToken = outcome.accessToken, refreshToken = outcome.refreshToken ?: session.refreshToken)
                var kept = false
                // Only over the session this refresh started from: a re-auth or a removal meanwhile wins
                change(server.id) { current ->
                    if (current != session) return@change current
                    kept = true
                    next
                }
                if (kept) return Refresh.Token(outcome.accessToken)
                // The pair this refresh got is never stored or used: ended now, as a removal's logout can't end it (it
                // carried the refresh token this refresh had already spent)
                scope.launch { revoker(session.serverUrl, outcome.accessToken, outcome.refreshToken, headers) }
                return session(server.id)?.accessToken?.let { Refresh.Token(it) } ?: Refresh.Ended
            }
            AbsRefresh.Ended -> {
                Log.i(TAG, "The server ended a session")
                change(server.id) { current -> if (current == session) null else current }
                // A re-auth meanwhile is kept, and its token is the one to use
                return session(server.id)?.accessToken?.let { Refresh.Token(it) } ?: Refresh.Ended
            }
            AbsRefresh.Failed -> {
                // A re-auth meanwhile is kept, its token is the one to use, and this failure doesn't pause its refreshes
                val current = session(server.id)
                if (current != session) return current?.let { Refresh.Token(it.accessToken) } ?: Refresh.Ended
                synchronized(refreshes) { failedAt[server.id] = now() }
                return Refresh.Failed
            }
        }
    }

    companion object {
        private const val TAG = "AbsSessions"
        private const val BEARER = "Bearer "

        /** How much life a token needs left to be sent: less, and it's refreshed first */
        const val REFRESH_MARGIN_MS = 5 * 60 * 1000L

        /** How long after a failed refresh none is sent (as Hardcover's sign-in pauses) */
        const val RETRY_PAUSE_MS = 10_000L

        @Volatile private var instance: AbsSessions? = null

        /** The process's sessions, over the app's own storage and servers */
        val current: AbsSessions
            get() = instance ?: synchronized(this) {
                instance ?: run {
                    val context = CoreContext.appContext
                    val servers = ExternalServerRepository(AppDatabase.getDatabase(context).externalServerDao())
                    AbsSessions(
                        store = DataStoreAbsSessionStore.forApp(context),
                        servers = { servers.getServerById(it) },
                        refresher = { url, refreshToken, headers -> AudiobookshelfService().refreshSession(url, refreshToken, headers) },
                        revoker = { url, token, refreshToken, headers -> AudiobookshelfService().revokeToken(url, token, headers, refreshToken) },
                    )
                }.also { instance = it }
            }

        /** [current], or null where there's no app to keep them for (a unit test that didn't [install] its own) */
        val currentOrNull: AbsSessions?
            get() = instance ?: if (CoreContext.appContextOrNull != null) current else null

        /** Tests swap in their own */
        @androidx.annotation.VisibleForTesting
        fun install(sessions: AbsSessions?) {
            instance = sessions
        }
    }
}
