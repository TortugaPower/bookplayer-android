package com.tortugapower.audiobookplayer.logic.preferences

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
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
 * The account's media servers, the same list on each of its devices: one synced preference per address and username
 * ([PreferenceFamily.MediaServer]), with what a sign-in form needs, so another device only asks for the password.
 *
 * It says where the servers are, and never carries a sign-in: those are the rows of `external_servers`, each device's
 * own. Of what's pulled, a row takes only its name (a pulled address would get its token), and a removal takes the row away.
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
        val here = saved.map(::keyOf).toSet()
        stored.filterKeys(PreferenceFamily.MediaServer::owns).values.mapNotNull(SyncedMediaServer::fromJson)
            .filter { keyOf(it) !in here }
            .sortedWith(compareBy({ it.name.lowercase() }, { it.url }))
    }.distinctUntilChanged()

    /** A server's address, when another one on the list reads the same: a Jellyfin server at two of them has one name */
    val addressOf: Flow<(ExternalServerEntity) -> String?> = combine(servers.allServers, offered) { saved, offered ->
        { server -> server.url.takeIf { (saved + offered).count { reads(it) == reads(server) } > 1 } }
    }

    /**
     * Whether [remove] takes a server off the account's other devices: it does with a subscription, as the rest of the
     * sync, unless it's here twice. A server set up again at its address knows its users by new ids, so signing in to it
     * again leaves the sign-in to the old one beside it.
     */
    val removesEverywhere: Flow<(ExternalServerEntity) -> Boolean> =
        combine(accountRepository.getAccountFlow(), servers.allServers) { account, saved ->
            { server -> TaskAccessPolicy.canAccessSyncService(account?.tier) && saved.count { keyOf(it) == keyOf(server) } < 2 }
        }

    /**
     * [server] was signed in to here. A name given on another device stays. Signed out of BookPlayer too: whoever signs in to
     * a server is most likely who signs in to BookPlayer here next, and they mean to have it, whatever their account says of
     * it from before.
     */
    suspend fun put(server: ExternalServerEntity) {
        val key = keyOf(server)
        val text = store.getString(key)
        val stored = text?.let(SyncedMediaServer::fromJson)
        val given = text?.let(SyncedMediaServer::nameGiven)
        val name = given ?: stored?.let(ExternalServiceUtils::givenName) ?: server.name
        // Jellyfin doesn't always tell its id, and versions before 1.1.3 didn't ask
        val value = SyncedMediaServer.toJson(server.copy(name = name, stableId = server.stableId ?: stored?.stableId), isNamed = given != null)
            ?: return
        // As servers: the text can differ, the API doesn't keep the fields' order
        if (stored != SyncedMediaServer.fromJson(value)) writer.set(key, value)
        takeName(server, text)
    }

    /** [server] got its name here, and says so. Only that changes: another device can know more of it */
    suspend fun rename(server: ExternalServerEntity) {
        val key = keyOf(server)
        val stored = store.getString(key)?.takeUnless(SyncedMediaServer::isRemoved) ?: SyncedMediaServer.toJson(server) ?: return
        SyncedMediaServer.fromMap(SyncedMediaServer.toMap(stored) + mapOf("name" to server.name, "named" to true))?.let { writer.set(key, it) }
    }

    /**
     * Removes [server], saved here or [offered], from this device, the account and so its other devices
     * ([afterPull]), or only from this one ([removesEverywhere]).
     */
    suspend fun remove(server: ExternalServerEntity) = withContext(NonCancellable) {
        // Read again: the row on screen can be older than the session's last renewal
        servers.getServerById(server.id)?.let { drop(it) }
        val key = keyOf(server)
        if (servers.allServers.first().any { keyOf(it) == key }) return@withContext
        when {
            !removesEverywhere.first()(server) -> store.remove(key)
            store.getString(key)?.let(SyncedMediaServer::isRemoved) != true -> writer.set(key, SyncedMediaServer.REMOVED)
        }
    }

    /**
     * After each pull, once all of it is stored: signs this device out of the servers removed on another one, and gives the
     * others the names they got there. Then, once per install, the ones saved here before servers were synced go up, or the
     * name an AudiobookShelf one was given here when the account has none. Once, or those an account leaves on the phone
     * when it signs out would go to the next one's.
     */
    suspend fun afterPull() {
        val stored = store.observeAll().first()
        val (removed, kept) = servers.allServers.first().partition { saved ->
            // Not one that isn't shared: the account can't tell whether it was added again
            stored[keyOf(saved)]?.let(SyncedMediaServer::isRemoved) == true && SyncedMediaServer.toJson(saved) != null
        }
        removed.forEach { drop(it) }
        kept.forEach { takeName(it, stored[keyOf(it)]) }
        if (store.getString(SAVED_BEFORE_KEY) == null) {
            for (server in kept) {
                val text = stored[keyOf(server)]
                val isNamedHere = server.type == ExternalServiceType.AUDIOBOOKSHELF && ExternalServiceUtils.givenName(server) != null
                when {
                    text == null -> put(server)
                    isNamedHere && SyncedMediaServer.nameGiven(text) == null -> rename(server)
                }
            }
            store.setString(SAVED_BEFORE_KEY, true.toString())
        }
    }

    /** Sign-out: the list was the account's. The servers signed in to here stay, as on iOS. */
    suspend fun clearLocal() = store.removeWithPrefix(PreferenceFamily.MediaServer.prefix)

    /** [saved] gets the name somebody gave it on the account, so that every screen here says that one. The account isn't told */
    private suspend fun takeName(saved: ExternalServerEntity, onAccount: String?) {
        val name = onAccount?.let(SyncedMediaServer::nameGiven)?.takeIf { it != saved.name } ?: return
        // Not over one given here meanwhile
        servers.updateServer(saved.id) { if (it.name == saved.name) it.copy(name = name) else it }
    }

    private suspend fun drop(server: ExternalServerEntity) {
        servers.deleteServer(server)
        // A Jellyfin server's addresses share one sign-in
        if (servers.allServers.first().none { it.token == server.token }) endSession(server)
    }

    companion object {
        private const val SAVED_BEFORE_KEY = "media_servers_saved_before_put"

        /** An address and who signs in there, the same on every device, iOS's too. As a hash: a key can't hold what it's made of */
        fun keyOf(server: ExternalServerEntity): String {
            val address = ExternalServiceUtils.canonicalServerKey(server.url)
            val identity = "${server.type.name}|$address|${account(server)}".lowercase()
            val hash = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
            return PreferenceFamily.MediaServer.prefix + hash.joinToString("") { "%02x".format(it) }
        }

        /**
         * Trimmed: keyboards add a space after a name, and AudiobookShelf's sign-in works with it. In one case: Jellyfin's
         * Quick Connect tells its own spelling.
         */
        private fun account(server: ExternalServerEntity): String = server.username.orEmpty().trim().lowercase()

        private fun reads(server: ExternalServerEntity) = Triple(server.type, server.name.ifBlank { server.url }, account(server))
    }
}

/**
 * A server as the account's devices share it: `{"type", "name", "named", "url", "username", "stableId", "headers"}`, or
 * `{"removed": true}`. Field by field, so that nothing secret comes along with an [ExternalServerEntity]: no token, and of
 * the custom headers, often a proxy's passwords, only the names.
 */
internal object SyncedMediaServer {
    private val gson = Gson()

    /** Stands in for a removed server, everything else gone, so that the other devices hear of it */
    val REMOVED: String = gson.toJson(mapOf("removed" to true))

    /** Null for an address saved with a password inside (`https://user:password@…`), which stays here */
    fun toJson(server: ExternalServerEntity, isNamed: Boolean = false): String? {
        val url = ServerAddress.parse(server.url)?.url ?: return null
        return gson.toJson(
            mapOf(
                "type" to server.type.name.lowercase(),
                "name" to server.name,
                "named" to true.takeIf { isNamed },
                "url" to url,
                "username" to server.username,
                "stableId" to server.stableId,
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
            customHeaders = strings(fields["headers"])?.associateWith { "" },
        )
    }

    fun isRemoved(json: String): Boolean = toMap(json)["removed"] == true

    /**
     * The name somebody gave the server, which its other devices take. Jellyfin has one of its own, in Docker often a string
     * of letters and digits, so theirs is marked (`named`). AudiobookShelf has none: whatever isn't its host was given.
     */
    fun nameGiven(json: String): String? {
        val server = fromJson(json) ?: return null
        if (toMap(json)["named"] == true) return server.name.takeUnless { it.isBlank() }
        return if (server.type == ExternalServiceType.AUDIOBOOKSHELF) ExternalServiceUtils.givenName(server) else null
    }

    fun toMap(json: String): Map<String, Any?> =
        runCatching { gson.fromJson<Map<String, Any?>>(json, object : TypeToken<Map<String, Any?>>() {}.type) }.getOrNull().orEmpty()

    fun fromMap(value: Map<String, Any?>?): String? = gson.toJson(value).takeIf { isRemoved(it) || fromJson(it) != null }

    private fun strings(value: Any?): List<String>? = (value as? List<*>)?.filterIsInstance<String>()?.takeIf { it.isNotEmpty() }
}
