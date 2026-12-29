package com.tortugapower.audiobookplayer.logic.preferences

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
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
        val known = live(stored).values
        // The same one can be there twice: at an address it had before, or from a Jellyfin sign-in older than its id
        // (1.1.3). Where it is now goes first, with its id.
        val movedAway = known.flatMap { it.oldAddresses.orEmpty() }.toSet()
        val seen = saved.toMutableList()
        known.map { asKnown(it, known) }
            .sortedWith(compareBy({ ExternalServiceUtils.canonicalServerKey(it.url) in movedAway }, { it.stableId == null }))
            .filter { server -> seen.none { isSame(it, server) }.also { seen += server } }
            .sortedBy { it.name.lowercase() }
    }.distinctUntilChanged()

    /**
     * Whether [remove] takes a server off the account's other devices: it does with a subscription, as the rest of the
     * sync, unless it's also saved here at another address.
     */
    val removesEverywhere: Flow<(ExternalServerEntity) -> Boolean> =
        combine(accountRepository.getAccountFlow(), servers.allServers, store.observeAll()) { account, saved, stored ->
            { server ->
                val known = asKnown(server, live(stored).values)
                TaskAccessPolicy.canAccessSyncService(account?.tier) && saved.count { isSame(it, known) } < 2
            }
        }

    /** [server] was signed in to or renamed here */
    suspend fun put(server: ExternalServerEntity) {
        val key = keyOf(server)
        val stored = store.getString(key)?.let(SyncedMediaServer::fromJson)
        // This device can know less than the account: added here by hand, it has no address from before, nor the one
        // another device is at (one entry for both, with Jellyfin's id)
        val value = SyncedMediaServer.toJson(server.withOldAddresses(stored?.let(::addressesOf).orEmpty())) ?: return
        // As servers: the text can differ, the API doesn't keep the fields' order
        if (stored != SyncedMediaServer.fromJson(value)) writer.set(key, value)
    }

    /**
     * Removes [server], saved here or [offered], from this device, the account and so its other devices
     * ([afterPull]), or only from this one ([removesEverywhere]).
     */
    suspend fun remove(server: ExternalServerEntity) = withContext(NonCancellable) {
        // Read again: the row on screen can be older than the session's last renewal
        servers.getServerById(server.id)?.let { drop(it) }
        val stored = store.observeAll().first()
        val known = asKnown(server, live(stored).values)
        val other = servers.allServers.first().firstOrNull { isSame(it, known) }
        if (other != null) {
            // Signed out, it stays out of the next account's list
            if (accountRepository.getAccount() != null) put(other)
            return@withContext
        }
        // By each address too: a device that hasn't synced yet can have it at one it had before
        val keys = live(stored).filterValues { isSame(it, known) }.keys + keyOf(known) +
            addressesOf(known).map { keyOf(known.copy(url = it, stableId = null)) }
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
            // Not one added again: by now the account can have its id, and this row only its address
            stored[keyOf(saved)]?.let(SyncedMediaServer::isRemoved) == true && known.none { isSame(it, saved) }
        }
        removed.forEach { drop(it) }
        if (store.getString(SAVED_BEFORE_KEY) == null) {
            kept.filter { keyOf(it) !in stored }.forEach { put(it) }
            store.setString(SAVED_BEFORE_KEY, true.toString())
        }
    }

    /** Sign-out: the list was the account's. The servers signed in to here stay, as on iOS. */
    suspend fun clearLocal() = store.removeWithPrefix(PreferenceFamily.MediaServer.prefix)

    private suspend fun drop(server: ExternalServerEntity) {
        servers.deleteServer(server)
        endSession(server)
    }

    private fun live(stored: Map<String, String>): Map<String, ExternalServerEntity> =
        stored.filterKeys(PreferenceFamily.MediaServer::owns)
            .mapNotNull { (key, json) -> SyncedMediaServer.fromJson(json)?.let { key to it } }.toMap()

    companion object {
        private const val SAVED_BEFORE_KEY = "media_servers_saved_before_put"

        /**
         * The same server and account on every device, iOS's too: SHA-256 of `type|server|username`, since a key can't
         * hold an address. The server is its own id when it has one (Jellyfin), or else its address. The username as
         * [account] has it.
         */
        fun keyOf(server: ExternalServerEntity): String {
            val identity = listOf(
                server.type.name.lowercase(),
                ExternalServiceUtils.stableHostId(server).lowercase(),
                account(server),
            ).joinToString("|")
            val hash = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
            return PreferenceFamily.MediaServer.prefix + hash.joinToString("") { "%02x".format(it) }
        }

        /** Trimmed: keyboards add a space after a name, and AudiobookShelf's sign-in works with it */
        private fun account(server: ExternalServerEntity): String = server.username.orEmpty().trim().lowercase()

        /** The same account on the same server: by its id, or by any address it has or had when one of them has none */
        private fun isSame(a: ExternalServerEntity, b: ExternalServerEntity): Boolean {
            if (a.type != b.type || account(a) != account(b)) return false
            val (idA, idB) = a.stableId to b.stableId
            return if (idA != null && idB != null) idA.equals(idB, ignoreCase = true)
            else addressesOf(a).any { it in addressesOf(b) }
        }

        /**
         * [server] with every address the account knows it had: signed in to here where it is now, this device never heard
         * of the others, and a server that moved twice is linked one move at a time.
         */
        private fun asKnown(server: ExternalServerEntity, known: Collection<ExternalServerEntity>): ExternalServerEntity {
            var whole = server
            val others = known.toMutableList()
            while (true) {
                val same = others.firstOrNull { isSame(it, whole) } ?: return whole
                others -= same
                whole = whole.withOldAddresses(addressesOf(same))
            }
        }

        private fun addressesOf(server: ExternalServerEntity): List<String> =
            server.oldAddresses.orEmpty() + ExternalServiceUtils.canonicalServerKey(server.url)

        private fun ExternalServerEntity.withOldAddresses(more: List<String>): ExternalServerEntity =
            copy(oldAddresses = (more + oldAddresses.orEmpty()).distinct().minus(ExternalServiceUtils.canonicalServerKey(url)).ifEmpty { null })
    }
}

/**
 * A server as the account's devices share it: `{"type", "name", "url", "username", "stableId", "oldAddresses", "headers"}`,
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
                "oldAddresses" to server.oldAddresses?.filter { ServerAddress.parse(it) != null }?.takeIf { it.isNotEmpty() },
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
            oldAddresses = strings(fields["oldAddresses"]),
            customHeaders = strings(fields["headers"])?.associateWith { "" },
        )
    }

    fun isRemoved(json: String): Boolean = toMap(json)["removed"] == true

    fun toMap(json: String): Map<String, Any?> =
        runCatching { gson.fromJson<Map<String, Any?>>(json, object : TypeToken<Map<String, Any?>>() {}.type) }.getOrNull().orEmpty()

    fun fromMap(value: Map<String, Any?>?): String? = gson.toJson(value).takeIf { isRemoved(it) || fromJson(it) != null }

    private fun strings(value: Any?): List<String>? = (value as? List<*>)?.filterIsInstance<String>()?.takeIf { it.isNotEmpty() }
}
