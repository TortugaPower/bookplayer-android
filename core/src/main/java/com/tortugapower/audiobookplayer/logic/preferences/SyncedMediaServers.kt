package com.tortugapower.audiobookplayer.logic.preferences

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.tortugapower.audiobookplayer.database.entities.AccountEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.logic.ExternalServiceUtils
import com.tortugapower.audiobookplayer.logic.MediaServerSessions
import com.tortugapower.audiobookplayer.logic.ServerAddress
import com.tortugapower.audiobookplayer.logic.TaskAccessPolicy
import com.tortugapower.audiobookplayer.repository.AccountRepository
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.SyncTaskRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.security.MessageDigest

/**
 * The account's media servers, the same list on each of its devices: one synced preference per server
 * ([PreferenceFamily.MediaServer]), with what a sign-in form needs, so another device only asks for the password.
 *
 * It says where the servers are, and never carries a sign-in: those are the rows of `external_servers`, each device's
 * own. Nothing pulled changes a row (a pulled address would get its token), only a removal takes one away.
 */
class SyncedMediaServers(
    private val store: PreferencesStore,
    private val servers: ExternalServerRepository,
    syncTaskRepository: SyncTaskRepository,
    private val accountRepository: AccountRepository,
    changes: PreferenceChanges = PreferenceChanges(store),
    private val endSession: (ExternalServerEntity) -> Unit = { MediaServerSessions.shared().end(it) },
) {
    private val writer = SyncedPreferenceWriter(store, syncTaskRepository, accountRepository, changes)

    /** The account's servers this device isn't signed in to, as unsaved rows (id 0) for the sign-in */
    val offered: Flow<List<ExternalServerEntity>> = combine(servers.allServers, store.observeAll()) { saved, stored ->
        // The same one can be there twice, once from a sign-in saved without its id: the one with it goes first
        val seen = saved.toMutableList()
        live(stored).values.sortedBy { identityOf(it) == null }
            .filter { server -> seen.none { isSame(it, server) }.also { seen += server } }
            .sortedBy { it.name.lowercase() }
    }.distinctUntilChanged()

    /**
     * Whether [remove] takes a server off the account's other devices: it does with a subscription, as the rest of the
     * sync, unless it's also saved here at another address, or the account has it at one ([isElsewhere]).
     */
    val removesEverywhere: Flow<(ExternalServerEntity) -> Boolean> =
        combine(accountRepository.getAccountFlow(), servers.allServers, store.observeAll()) { account, saved, stored ->
            { server ->
                TaskAccessPolicy.canAccessSyncService(account?.tier) && saved.count { isSame(it, server) } < 2 &&
                    !isElsewhere(server, stored, account)
            }
        }

    /**
     * [server] was signed in to here. A name given on another device stays. Signed out of BookPlayer too: whoever signs in to
     * a server is most likely who signs in to BookPlayer here next, and they mean to have it, whatever their account says of
     * it from before.
     */
    suspend fun put(server: ExternalServerEntity) {
        val key = keyOf(server)
        val stored = store.getString(key)?.let(SyncedMediaServer::fromJson)
        val name = stored?.let(ExternalServiceUtils::givenName) ?: server.name
        val value = SyncedMediaServer.toJson(server.copy(name = name)) ?: return
        // As servers: the text can differ, the API doesn't keep the fields' order
        if (stored != SyncedMediaServer.fromJson(value)) writer.set(key, value)
    }

    /** [server] got its name here. Only that changes: the account can have it at another address */
    suspend fun rename(server: ExternalServerEntity) {
        val key = keyOf(server)
        val stored = store.getString(key)?.takeUnless(SyncedMediaServer::isRemoved) ?: return put(server)
        SyncedMediaServer.fromMap(SyncedMediaServer.toMap(stored) + ("name" to server.name))?.let { writer.set(key, it) }
    }

    /**
     * Removes [server], saved here or [offered], from this device, the account and so its other devices
     * ([afterPull]), or only from this one ([removesEverywhere]).
     */
    suspend fun remove(server: ExternalServerEntity) = withContext(NonCancellable) {
        // Read again: the row on screen can be older than the session's last renewal
        servers.getServerById(server.id)?.let { drop(it) }
        val stored = store.observeAll().first()
        val account = accountRepository.getAccount()
        if (isElsewhere(server, stored, account)) return@withContext
        val other = servers.allServers.first().firstOrNull { isSame(it, server) }
        if (other != null) {
            // Signed out, it stays out of the next account's list
            if (account != null) put(other)
            return@withContext
        }
        // By its address too: a device can have it from a sign-in saved without its id, and the account not know of that one
        val keys = live(stored).filterValues { isSame(it, server) }.keys + keyOf(server) + addressKeyOf(server)
        val everywhere = removesEverywhere.first()(server)
        keys.forEach { key ->
            when {
                !everywhere -> store.remove(key)
                stored[key]?.let(SyncedMediaServer::isRemoved) != true -> writer.set(key, SyncedMediaServer.REMOVED)
            }
        }
    }

    /**
     * After each pull, once all of it is stored: signs this device out of the servers removed on another one. Then, once
     * per install, the ones saved here before servers were synced go up. Once, or those an account leaves on the phone
     * when it signs out would go to the next one's.
     */
    suspend fun afterPull() {
        val stored = store.observeAll().first()
        val known = live(stored).values
        val (removed, kept) = servers.allServers.first().partition { saved ->
            // Not one added again: by now the account can have its id, and this row only its address. Nor one that isn't
            // shared, added again or not, since the account can't tell
            stored[keyOf(saved)]?.let(SyncedMediaServer::isRemoved) == true && known.none { isSame(it, saved) } &&
                SyncedMediaServer.toJson(saved) != null
        }
        removed.forEach { drop(it) }
        if (store.getString(SAVED_BEFORE_KEY) == null) {
            kept.filter { keyOf(it) !in stored }.forEach { put(it) }
            store.setString(SAVED_BEFORE_KEY, true.toString())
        }
    }

    /** Sign-out: the list was the account's. The servers signed in to here stay, as on iOS. */
    suspend fun clearLocal() = store.removeWithPrefix(PreferenceFamily.MediaServer.prefix)

    /**
     * The account has [server] at another address, from another device: it moved, and clearing away the sign-in that no
     * longer works here must leave the others theirs. It's offered here at that address next. Signed out of BookPlayer,
     * the entry is this phone's own.
     */
    private fun isElsewhere(server: ExternalServerEntity, stored: Map<String, String>, account: AccountEntity?): Boolean =
        account != null && stored[keyOf(server)]?.let(SyncedMediaServer::fromJson)?.let { canonicalKey(it) != canonicalKey(server) } ?: false

    private suspend fun drop(server: ExternalServerEntity) {
        servers.deleteServer(server)
        endSession(server)
    }

    private fun live(stored: Map<String, String>): Map<String, ExternalServerEntity> =
        stored.filterKeys(PreferenceFamily.MediaServer::owns)
            .mapNotNull { (key, json) -> SyncedMediaServer.fromJson(json)?.let { key to it } }.toMap()

    companion object {
        private const val SAVED_BEFORE_KEY = "media_servers_saved_before_put"

        /** The same server and account on every device, iOS's too, as a hash: a key can't hold what it's made of */
        fun keyOf(server: ExternalServerEntity): String = identityOf(server)?.let { keyOf(server.type, it) } ?: addressKeyOf(server)

        /** How a sign-in saved without its id is known */
        private fun addressKeyOf(server: ExternalServerEntity) = keyOf(server.type, "${canonicalKey(server)}|${account(server)}")

        private fun keyOf(type: ExternalServiceType, identity: String): String {
            val hash = MessageDigest.getInstance("SHA-256").digest("${type.name}|$identity".lowercase().toByteArray())
            return PreferenceFamily.MediaServer.prefix + hash.joinToString("") { "%02x".format(it) }
        }

        /**
         * What tells the account on that server from any other, wherever the server is reached from: Jellyfin's id of the
         * server and the username, or AudiobookShelf's id of the user, a random one in the server's database. Null for a
         * sign-in saved before the app kept it (Jellyfin's 1.1.3, AudiobookShelf's 1.2.0).
         */
        private fun identityOf(server: ExternalServerEntity): String? = when (server.type) {
            ExternalServiceType.JELLYFIN -> server.stableId?.let { "$it|${account(server)}" }
            ExternalServiceType.AUDIOBOOKSHELF -> server.userId
        }

        private fun isSame(a: ExternalServerEntity, b: ExternalServerEntity): Boolean {
            if (a.type != b.type) return false
            val (idA, idB) = identityOf(a) to identityOf(b)
            return if (idA != null && idB != null) idA.equals(idB, ignoreCase = true) else addressKeyOf(a) == addressKeyOf(b)
        }

        /** Trimmed: keyboards add a space after a name, and AudiobookShelf's sign-in works with it */
        private fun account(server: ExternalServerEntity): String = server.username.orEmpty().trim()

        private fun canonicalKey(server: ExternalServerEntity): String = ExternalServiceUtils.canonicalServerKey(server.url)
    }
}

/**
 * A server as the account's devices share it: `{"type", "name", "url", "username", "stableId", "userId", "headers"}`,
 * or `{"removed": true}`. Field by field, so that nothing secret comes along with an [ExternalServerEntity]: no token, and
 * of the custom headers, often a proxy's passwords, only the names.
 */
internal object SyncedMediaServer {
    private val gson = Gson()

    /** Stands in for a removed server, everything else gone, so that the other devices hear of it */
    val REMOVED: String = gson.toJson(mapOf("removed" to true))

    /** Null for an address saved with a password inside (`https://user:password@…`), which stays here */
    fun toJson(server: ExternalServerEntity): String? {
        val url = ServerAddress.parse(server.url)?.url ?: return null
        return gson.toJson(
            mapOf(
                "type" to server.type.name.lowercase(),
                "name" to server.name,
                "url" to url,
                "username" to server.username,
                "stableId" to server.stableId,
                "userId" to server.userId?.takeIf { server.type == ExternalServiceType.AUDIOBOOKSHELF },
                // The names that would be sent: one that wouldn't can be a whole header typed as its name
                "headers" to ExternalServiceUtils.sanitizeCustomHeaders(server.customHeaders)?.keys?.sorted()?.takeIf { it.isNotEmpty() },
            )
        )
    }

    /** As an unsaved row: no token, and custom headers without a value. Null for a removed one, or none this app can use. */
    fun fromJson(json: String): ExternalServerEntity? {
        val fields = toMap(json)
        if (fields["removed"] == true) return null
        return ExternalServerEntity(
            name = fields["name"] as? String ?: "",
            type = (fields["type"] as? String)?.let(ExternalServiceUtils::serviceTypeFor) ?: return null,
            // Only what the address form takes
            url = (fields["url"] as? String)?.let(ServerAddress::parse)?.url ?: return null,
            username = fields["username"] as? String,
            stableId = fields["stableId"] as? String,
            userId = fields["userId"] as? String,
            customHeaders = strings(fields["headers"])?.associateWith { "" },
        )
    }

    fun isRemoved(json: String): Boolean = toMap(json)["removed"] == true

    fun toMap(json: String): Map<String, Any?> =
        runCatching { gson.fromJson<Map<String, Any?>>(json, object : TypeToken<Map<String, Any?>>() {}.type) }.getOrNull().orEmpty()

    fun fromMap(value: Map<String, Any?>?): String? = gson.toJson(value).takeIf { isRemoved(it) || fromJson(it) != null }

    private fun strings(value: Any?): List<String>? = (value as? List<*>)?.filterIsInstance<String>()?.takeIf { it.isNotEmpty() }
}
