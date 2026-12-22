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
import com.google.gson.reflect.TypeToken
import com.tortugapower.audiobookplayer.core.CoreContext
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.network.SessionExpiredException
import com.tortugapower.audiobookplayer.network.services.AbsRefresh
import com.tortugapower.audiobookplayer.network.services.AudiobookshelfService
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.KeystoreTokenCipher
import com.tortugapower.audiobookplayer.repository.TokenCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
 * Where the sessions are kept, by connection id. Apart from the connections themselves: a copy of a connection read
 * before a refresh, saved again, must not write back a refresh token the server has since retired.
 */
interface AbsSessionStore {
    /** What's kept; throws when it can't be read (not the same as nothing kept, which is an empty map) */
    suspend fun read(): Map<Long, AbsSession>
    suspend fun write(sessions: Map<Long, AbsSession>)
}

private val Context.absSessionsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "abs_sessions",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** One value in its own DataStore file, sealed with the credentials key; out of backups (another device can't open it) */
class DataStoreAbsSessionStore(
    private val dataStore: DataStore<Preferences>,
    private val cipher: TokenCipher = KeystoreTokenCipher,
) : AbsSessionStore {
    private val key = stringPreferencesKey("sessions")
    private val gson = Gson()
    private val type = object : TypeToken<Map<Long, AbsSession>>() {}.type

    // Keystore calls: never on the caller's thread, which can be Main
    override suspend fun read(): Map<Long, AbsSession> = withContext(Dispatchers.Default) {
        val sealed = dataStore.data.first()[key] ?: return@withContext emptyMap()
        val json = cipher.decrypt(sealed)
        // The cipher answers "" for what it can't open: that's a failed read, never "no sessions"
        check(json.isNotEmpty()) { "The sessions couldn't be opened" }
        gson.fromJson<Map<Long, AbsSession>>(json, type).orEmpty()
    }

    override suspend fun write(sessions: Map<Long, AbsSession>) {
        if (sessions.isEmpty()) {
            dataStore.edit { it.remove(key) }
            return
        }
        val sealed = withContext(Dispatchers.Default) { cipher.encrypt(gson.toJson(sessions)) }
        dataStore.edit { it[key] = sealed }
    }

    companion object {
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
 *   "sign in again"); one that fails otherwise leaves it, and the next request tries again. Its result is never saved
 *   over a session removed or replaced (a re-auth) meanwhile.
 * - A request answered 401 is refreshed and sent once more ([withToken], [refreshedAfterRejection]).
 * - A request built earlier ([currentHeaders]: the player's headers, a cover's) gets its session's current token, found
 *   by the token's `userId` and the server's address.
 */
class AbsSessions(
    private val store: AbsSessionStore,
    private val servers: suspend (Long) -> ExternalServerEntity?,
    private val refresher: suspend (url: String, refreshToken: String, headers: Map<String, String>?) -> AbsRefresh,
    private val now: () -> Long = System::currentTimeMillis,
    /** Where refreshes run: lives as long as the process */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val lock = Mutex()
    /** Null until read; stays null while the store can't be read, and then nothing is written over it */
    private var sessions: Map<Long, AbsSession>? = null
    /** What's in memory wasn't saved (a write failed): written again by the next change or read */
    private var unsaved = false
    /** The refresh running for each session */
    private val refreshes = mutableMapOf<Long, Deferred<String?>>()

    private suspend fun loaded(): Map<Long, AbsSession>? {
        sessions?.let { return it }
        return try {
            store.read().also { sessions = it }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't read the sessions: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * Changes what's kept, unless it couldn't be read: then nothing is written over it. Memory takes the change even
     * when the write fails (a full disk): a rotated pair's old refresh token is already spent, so it's the only one
     * that works. The write is tried again by the next change or read.
     */
    private suspend fun change(edit: (Map<Long, AbsSession>) -> Map<Long, AbsSession>) = lock.withLock {
        val current = loaded() ?: return@withLock
        val next = edit(current)
        if (next == current && !unsaved) return@withLock
        sessions = next
        save(next)
    }

    /** Under [lock] */
    private suspend fun save(kept: Map<Long, AbsSession>) {
        unsaved = try {
            store.write(kept)
            false
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't save the sessions: ${e.javaClass.simpleName}")
            true
        }
    }

    suspend fun session(serverId: Long): AbsSession? = lock.withLock {
        val kept = loaded() ?: return@withLock null
        if (unsaved) save(kept)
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
        change { current ->
            replaced = current[serverId]
            if (session == null) current - serverId else current + (serverId to session)
        }
        return replaced?.takeIf { it.refreshToken != session?.refreshToken }
    }

    /** Connection [serverId] was removed: its session goes, and is returned for the caller to end on the server */
    suspend fun removed(serverId: Long): AbsSession? {
        var removed: AbsSession? = null
        change { current ->
            removed = current[serverId]
            current - serverId
        }
        return removed
    }

    /** The token [server]'s requests carry now: its session's, refreshed first when it's about to expire */
    suspend fun tokenFor(server: ExternalServerEntity): String? {
        if (server.type != ExternalServiceType.AUDIOBOOKSHELF) return server.token
        val session = session(server.id) ?: return server.token
        if (!expiringSoon(session.accessToken)) return session.accessToken
        return refresh(server, session.accessToken) ?: session(server.id)?.accessToken ?: session.accessToken
    }

    /**
     * A request with [rejected] was answered 401: the token to send it once more with, or null when there's none (no
     * session, or the server ended it). Another caller's newer token is used as is.
     */
    suspend fun refreshedAfterRejection(server: ExternalServerEntity, rejected: String?): String? {
        if (server.type != ExternalServiceType.AUDIOBOOKSHELF) return null
        val session = session(server.id) ?: return null
        if (rejected != null && session.accessToken != rejected) return session.accessToken
        return refresh(server, session.accessToken)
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
        val (name, value) = headers.entries.firstOrNull { it.key.equals("Authorization", ignoreCase = true) }?.toPair()
            ?: return headers
        if (!value.startsWith(BEARER)) return headers
        val token = value.removePrefix(BEARER)
        val userId = Jwt.userId(token) ?: return headers
        val requestKey = ExternalServiceUtils.canonicalServerKey(url)
        val (serverId, session) = lock.withLock { loaded() }.orEmpty().entries
            .firstOrNull { (_, s) -> s.userId == userId && isUnder(requestKey, ExternalServiceUtils.canonicalServerKey(s.serverUrl)) }
            ?.toPair() ?: return headers
        // The connection is read (a Keystore call) only to refresh: covers call this on the main thread
        val current = if (!expiringSoon(session.accessToken)) {
            session.accessToken
        } else {
            withContext(Dispatchers.IO) { servers(serverId) }?.let { tokenFor(it) } ?: session.accessToken
        }
        if (current == null || current == token) return headers
        return headers + (name to "$BEARER$current")
    }

    /** [currentHeaders] for a caller that can't suspend (the player's data source; never the main thread) */
    fun currentHeadersBlocking(url: String, headers: Map<String, String>?): Map<String, String>? =
        runBlocking { currentHeaders(url, headers) }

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
     * started after it finds [stale] replaced and takes the new token. Null when no new token came (the session ended,
     * or the refresh failed).
     */
    private suspend fun refresh(server: ExternalServerEntity, stale: String): String? {
        val running = synchronized(refreshes) {
            refreshes[server.id]?.takeIf { it.isActive } ?: scope.async { refreshNow(server, stale) }.also { started ->
                refreshes[server.id] = started
                started.invokeOnCompletion { synchronized(refreshes) { if (refreshes[server.id] === started) refreshes.remove(server.id) } }
            }
        }
        return running.await()
    }

    private suspend fun refreshNow(server: ExternalServerEntity, stale: String): String? {
        val session = session(server.id) ?: return null
        if (session.accessToken != stale) return session.accessToken
        when (val outcome = refresher(session.serverUrl, session.refreshToken, ExternalServiceUtils.sanitizeCustomHeaders(server.customHeaders))) {
            is AbsRefresh.Refreshed -> {
                val next = session.copy(accessToken = outcome.accessToken, refreshToken = outcome.refreshToken ?: session.refreshToken)
                var kept = false
                // Only over the session this refresh started from: a re-auth or a removal meanwhile wins
                change { current ->
                    if (current[server.id] != session) return@change current
                    kept = true
                    current + (server.id to next)
                }
                return if (kept) outcome.accessToken else session(server.id)?.accessToken
            }
            AbsRefresh.Ended -> {
                Log.i(TAG, "The server ended a session")
                change { current -> if (current[server.id] == session) current - server.id else current }
                return null
            }
            AbsRefresh.Failed -> return null
        }
    }

    companion object {
        private const val TAG = "AbsSessions"
        private const val BEARER = "Bearer "

        /** How much life a token needs left to be sent: less, and it's refreshed first */
        const val REFRESH_MARGIN_MS = 5 * 60 * 1000L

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
