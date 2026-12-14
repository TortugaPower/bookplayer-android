package com.tortugapower.audiobookplayer.logic

import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.tortugapower.audiobookplayer.database.entities.AccountEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.database.entities.SyncTaskEntity
import com.tortugapower.audiobookplayer.network.DeleteIntegrationBody
import com.tortugapower.audiobookplayer.network.IntegrationBody
import com.tortugapower.audiobookplayer.network.IntegrationDto
import com.tortugapower.audiobookplayer.network.IntegrationsApi
import com.tortugapower.audiobookplayer.network.NetworkClient
import com.tortugapower.audiobookplayer.network.throwIfCoded
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.SyncTaskRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import retrofit2.Response

/**
 * A media-server connection as the BookPlayer API keeps it: what the connect form needs, never the password or token.
 * [url] carries the port.
 */
data class SavedIntegration(
    val hostId: String,
    val type: ExternalServiceType,
    val url: String,
    val username: String?,
    val headers: Map<String, String>,
)

/** The wire shapes of `/v1/user/integrations` and what they mean here: pure, so they're pinned by unit tests. */
object IntegrationPayloads {

    /** The provider name a server's external resources carry, which the API stores as `providerName` */
    fun providerName(type: ExternalServiceType): String = type.name.lowercase()

    /**
     * PUT's body for [server]: its hostId (the one its external resources carry), address, account and custom headers.
     * The port is part of the address, so it isn't sent apart. A blank username is an anonymous connection: none.
     */
    fun bodyFor(server: ExternalServerEntity): IntegrationBody = IntegrationBody(
        hostId = ExternalServiceUtils.stableHostId(server),
        providerName = providerName(server.type),
        url = server.url,
        port = null,
        username = server.username?.takeIf { it.isNotBlank() },
        headers = ExternalServiceUtils.sanitizeCustomHeaders(server.customHeaders).orEmpty(),
    )

    /**
     * A listed server as the connect form takes it, or null when this app can't connect it (a provider it doesn't
     * know, Hardcover among them) or the entry lacks what a connection needs. A port the API keeps apart goes into
     * the address when the address has none.
     */
    fun savedFrom(dto: IntegrationDto): SavedIntegration? {
        val hostId = dto.hostId?.takeIf { it.isNotBlank() } ?: return null
        val type = dto.providerName?.let(ExternalServiceUtils::serviceTypeFor) ?: return null
        val parsed = dto.url?.let(ServerAddress::parse) ?: return null
        val url = (if (parsed.port == null && dto.port != null) parsed.withPort(dto.port) else parsed).url ?: return null
        return SavedIntegration(
            hostId = hostId,
            type = type,
            url = url,
            username = dto.username?.takeIf { it.isNotBlank() },
            headers = dto.headers.orEmpty(),
        )
    }

    /** The saved server an item's [hostId] points at, for its provider [type]. Ids compare as the resolver's do. */
    fun matching(saved: List<SavedIntegration>, hostId: String, type: ExternalServiceType): SavedIntegration? =
        saved.firstOrNull { it.type == type && it.hostId.equals(hostId, ignoreCase = true) }

    /**
     * Whether the API's copy of [server] is out of date, or missing: what a catch-up sends again. Compared on what
     * PUT sends; the API returns the headers it was sent, decrypted.
     */
    fun needsUpload(server: ExternalServerEntity, listed: List<SavedIntegration>): Boolean {
        if (!hasReadableHeaders(server)) return false
        val body = bodyFor(server)
        val copy = listed.firstOrNull { it.type == server.type && it.hostId.equals(body.hostId, ignoreCase = true) }
            ?: return true
        return ExternalServiceUtils.canonicalServerKey(copy.url) != ExternalServiceUtils.canonicalServerKey(body.url) ||
            copy.username != body.username ||
            copy.headers != body.headers
    }

    /**
     * Whether [server]'s stored header values could be read. One that reads as "" is one this device's key no longer
     * opens: the database came back from a backup onto another phone, and Keystore keys never travel with it. Such a
     * server is never sent, so the good copy another device saved isn't replaced by blanks.
     */
    fun hasReadableHeaders(server: ExternalServerEntity): Boolean = server.customHeaders.orEmpty().values.none { it.isEmpty() }

    /**
     * The saved servers not connected on this device, in the order of their addresses: what the media-server list
     * offers to sign in to again. One is connected here when a local server of its provider has its hostId, or its
     * address (the same server, under another id).
     */
    fun notConnectedHere(saved: List<SavedIntegration>, local: List<ExternalServerEntity>): List<SavedIntegration> =
        saved.filter { entry ->
            val key = ExternalServiceUtils.canonicalServerKey(entry.url)
            local.none {
                it.type == entry.type && (
                    ExternalServiceUtils.stableHostId(it).equals(entry.hostId, ignoreCase = true) ||
                        ExternalServiceUtils.canonicalServerKey(it.url) == key
                    )
            }
        }.sortedBy { ExternalServiceUtils.canonicalServerKey(it.url) }

    /**
     * The stable id to store for a connection restored from [restoredHostId], so the items that carry that hostId
     * resolve to it ([ExternalServiceUtils.serverForResource]). The id the server reported is kept: one that differs
     * is another server, which the items mustn't be pointed at. A server that reported none (AudiobookShelf has no
     * id; its hostId is its address) gets the restored one when its address no longer gives it: the user corrected
     * the address on the way in.
     */
    fun stableIdForRestore(restoredHostId: String, reportedStableId: String?, url: String): String? {
        if (reportedStableId != null) return reportedStableId
        return if (ExternalServiceUtils.canonicalServerKey(url).equals(restoredHostId, ignoreCase = true)) null else restoredHostId
    }

    /**
     * Whether a response from `/v1/user/integrations` is done with: a success, or a 404, which means the API has no
     * such route yet (nothing is synced, and the app works on locally). A coded failure (`invalid_request`,
     * `not_subscribed`, `tier_required`) is thrown for the engine's policy. Anything else, a 500 included, retries.
     */
    fun isDone(response: Response<*>): Boolean {
        response.throwIfCoded()
        return response.isSuccessful || response.code() == 404
    }
}

/** Sends a saved connection's current details (`PUT /v1/user/integrations`); see [SyncTaskFactory.createPutIntegrationTask] */
class PutIntegrationProcessor(
    private val servers: ExternalServerRepository,
    private val api: () -> IntegrationsApi = { NetworkClient.integrationsApi },
) : TaskProcessor {
    override fun canHandle(jobType: String): Boolean = jobType == SyncTaskFactory.JOB_PUT_INTEGRATION

    override suspend fun process(task: SyncTaskEntity): Boolean {
        val payload = IntegrationTaskPayload.read(task) ?: return true // malformed → drop
        val server = IntegrationTaskPayload.serverFor(servers, payload)
            // Removed since it was queued: its removal is queued too
            ?: return true
        // Its headers can't be read here: the API's copy stays as it is
        if (!IntegrationPayloads.hasReadableHeaders(server)) return true
        return IntegrationPayloads.isDone(api().putIntegration(IntegrationPayloads.bodyFor(server)))
    }
}

/** Removes a connection from the API (`DELETE /v1/user/integrations`); see [SyncTaskFactory.createDeleteIntegrationTask] */
class DeleteIntegrationProcessor(
    private val servers: ExternalServerRepository,
    private val api: () -> IntegrationsApi = { NetworkClient.integrationsApi },
) : TaskProcessor {
    override fun canHandle(jobType: String): Boolean = jobType == SyncTaskFactory.JOB_DELETE_INTEGRATION

    override suspend fun process(task: SyncTaskEntity): Boolean {
        val payload = IntegrationTaskPayload.read(task) ?: return true
        // Connected again since (or another account here on the same server): it stays saved
        if (IntegrationTaskPayload.serverFor(servers, payload.copy(serverId = null)) != null) return true
        return IntegrationPayloads.isDone(api().deleteIntegration(DeleteIntegrationBody(payload.hostId)))
    }
}

/** What an integration task carries: the server's hostId, and for a save, the row it was queued for */
internal data class IntegrationTaskPayload(val hostId: String, val serverId: Long?) {
    companion object {
        private val gson = Gson()

        fun read(task: SyncTaskEntity): IntegrationTaskPayload? {
            val type = object : TypeToken<Map<String, Any?>>() {}.type
            val map: Map<String, Any?> = runCatching { gson.fromJson<Map<String, Any?>>(task.payload, type) }.getOrNull() ?: return null
            val hostId = (map["hostId"] as? String)?.takeIf { it.isNotBlank() } ?: return null
            return IntegrationTaskPayload(hostId, (map["serverId"] as? Number)?.toLong())
        }

        /**
         * The saved row to send for [payload]: the one it was queued for, while it still has that hostId, else any
         * row that does (two accounts on one server share it: the API keeps one connection per hostId).
         */
        suspend fun serverFor(servers: ExternalServerRepository, payload: IntegrationTaskPayload): ExternalServerEntity? {
            val all = servers.allServers.first()
            fun hasHostId(server: ExternalServerEntity) = ExternalServiceUtils.stableHostId(server).equals(payload.hostId, ignoreCase = true)
            return all.firstOrNull { it.id == payload.serverId && hasHostId(it) } ?: all.firstOrNull(::hasHostId)
        }
    }
}

/**
 * Keeps the user's media-server connections on the BookPlayer API, so a new device can reconnect a streamed item's
 * server by asking only for its password (`/v1/user/integrations`; PRO and LITE). The password or token never leaves
 * the device.
 *
 * - A connection made or changed queues its save ([onServerSaved]); one removed queues its removal ([onServerRemoved]).
 *   Both go through the sync queue, so they survive being offline.
 * - [savedServerFor] finds the saved connection an item's hostId points at, for the connect form; [savedServers] is the
 *   last list read, for the media-server list to offer the ones not connected here.
 * - [catchUp] (a sign-in, an upgrade, the app opening) reads the list and sends what the API lacks: connections made
 *   before this existed, or while FREE, or whose saves a lapse wiped.
 *
 * A failed read is never "nothing saved", and nothing here ever deletes a local connection.
 */
class IntegrationSync(
    private val servers: ExternalServerRepository,
    private val syncTasks: SyncTaskRepository,
    private val account: suspend () -> AccountEntity?,
    private val api: () -> IntegrationsApi = { NetworkClient.integrationsApi },
    private val awaitToken: suspend () -> Unit = { NetworkClient.awaitTokenLoaded() },
    private val now: () -> Long = System::currentTimeMillis,
    /** Waits between the attempts [savedServerFor] makes: someone is waiting, so it gives up after these */
    private val retryDelaysMs: List<Long> = listOf(1_000L, 3_000L),
) {
    /** What reading the saved connections gave */
    sealed interface Listing {
        data class Loaded(val servers: List<SavedIntegration>) : Listing

        /** Not for this account (no cloud sync, or the API refused it) or not on this API (404): nothing synced */
        data object Unavailable : Listing

        /** The API couldn't answer now (offline, 5xx): try again later, never read as "nothing saved" */
        data object Failed : Listing
    }

    private class Cache(val accountId: String, val servers: List<SavedIntegration>, val fetchedAt: Long)

    private val cache = MutableStateFlow<Cache?>(null)

    /** The connections last read for the account (empty until one is, and after [clear]) */
    val savedServers: Flow<List<SavedIntegration>> = cache.map { it?.servers.orEmpty() }

    /** Queue a save of [server]'s current details: it was connected, or signed into again */
    suspend fun onServerSaved(server: ExternalServerEntity) {
        if (!canSync(account())) return
        SyncTaskFactory.createPutIntegrationTask(syncTasks, ExternalServiceUtils.stableHostId(server), server.id)
    }

    /**
     * Queue the removal of [server], deleted here. Not while another saved connection here has its hostId (a second
     * account on the same server): that one is still saved under it.
     */
    suspend fun onServerRemoved(server: ExternalServerEntity) {
        if (!canSync(account())) return
        val hostId = ExternalServiceUtils.stableHostId(server)
        val remaining = servers.allServers.first()
            .firstOrNull { it.id != server.id && ExternalServiceUtils.stableHostId(it).equals(hostId, ignoreCase = true) }
        if (remaining != null) {
            // The API's copy may be the removed account's: the one left here replaces it
            SyncTaskFactory.createPutIntegrationTask(syncTasks, hostId, remaining.id)
        } else {
            SyncTaskFactory.createDeleteIntegrationTask(syncTasks, hostId)
            // Gone from the list read too, or the media-server list would offer it back at once as saved to the account
            cache.update { current ->
                current?.let { Cache(it.accountId, it.servers.filterNot { saved -> saved.hostId.equals(hostId, ignoreCase = true) }, it.fetchedAt) }
            }
        }
    }

    /**
     * The saved connection that serves items with [hostId], or null when the API has none (or can't say): the caller
     * then offers the full connect form. Read from the list fetched at sign-in when it has it; a miss reads it again,
     * since another device may have saved it since. A failed read is tried again a couple of times first. Someone is
     * waiting on the answer, so it gives up after [timeoutMs] (a slow network): null, the full connect form.
     */
    suspend fun savedServerFor(hostId: String, type: ExternalServiceType, timeoutMs: Long = LOOKUP_TIMEOUT_MS): SavedIntegration? {
        (cached(maxAgeMs = Long.MAX_VALUE) as? Listing.Loaded)
            ?.let { IntegrationPayloads.matching(it.servers, hostId, type) }
            ?.let { return it }
        return withTimeoutOrNull(timeoutMs) { readSavedServer(hostId, type) }
    }

    /** [savedServerFor]'s read: retried while the API can't answer, a couple of times */
    private suspend fun readSavedServer(hostId: String, type: ExternalServiceType): SavedIntegration? {
        var attempt = 0
        while (true) {
            when (val listing = fetch()) {
                is Listing.Loaded -> return IntegrationPayloads.matching(listing.servers, hostId, type)
                Listing.Unavailable -> return null
                Listing.Failed -> {
                    val wait = retryDelaysMs.getOrNull(attempt++) ?: return null
                    delay(wait)
                }
            }
        }
    }

    /**
     * Reads the saved connections and queues a save of every one here the API lacks or has out of date. At most once
     * per [maxAgeMs] (an hour: it runs each time the app is opened), unless [force]d (a sign-in, an upgrade).
     */
    suspend fun catchUp(force: Boolean = false, maxAgeMs: Long = CATCH_UP_INTERVAL_MS) {
        val listing = if (force) fetch() else cached(maxAgeMs) ?: fetch()
        val listed = (listing as? Listing.Loaded)?.servers ?: return
        servers.allServers.first()
            .filter { IntegrationPayloads.needsUpload(it, listed) }
            // One save per hostId: two accounts on one server share it
            .distinctBy { ExternalServiceUtils.stableHostId(it).lowercase() }
            .forEach { onServerSaved(it) }
    }

    /** Forgets the list read for the account: a sign-out or another account, so the next one's is read afresh */
    fun clear() {
        cache.value = null
    }

    /** The list read for this account within [maxAgeMs], or null */
    private suspend fun cached(maxAgeMs: Long): Listing? {
        val accountId = account()?.id ?: return null
        return cache.value?.takeIf { it.accountId == accountId && now() - it.fetchedAt <= maxAgeMs }?.let { Listing.Loaded(it.servers) }
    }

    /** Reads the list from the API, keeping it for this account when it loads */
    private suspend fun fetch(): Listing {
        val current = account()
        if (current == null || !canSync(current)) return Listing.Unavailable.also { clear() }
        awaitToken()
        val listing = try {
            val response = api().getIntegrations()
            when {
                response.isSuccessful ->
                    Listing.Loaded(response.body()?.integrations.orEmpty().mapNotNull(IntegrationPayloads::savedFrom))
                response.code() == 404 -> Listing.Unavailable
                else -> {
                    // A coded refusal is about the account (not_subscribed, tier_required), as on /v1/library: the queued
                    // saves meet it too, and their engine confirms the tier. Here it just means there's nothing to offer.
                    if (response.isCodedRefusal()) Listing.Unavailable else Listing.Failed
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't read the saved media servers: ${e.javaClass.simpleName}")
            Listing.Failed
        }
        when (listing) {
            is Listing.Loaded -> cache.value = Cache(current.id, listing.servers, now())
            // Nothing to offer this account any more; a failed read keeps what was read before
            Listing.Unavailable -> clear()
            Listing.Failed -> Unit
        }
        return listing
    }

    /** Whether a failed response carried the API's code: the request can never succeed as sent */
    private fun Response<*>.isCodedRefusal(): Boolean = try {
        throwIfCoded()
        false
    } catch (e: CodedFailureException) {
        Log.w(TAG, "Saved media servers refused: ${e.failure.code}")
        true
    }

    private fun canSync(account: AccountEntity?): Boolean = TaskAccessPolicy.canAccessSyncService(account?.tier)

    companion object {
        private const val TAG = "IntegrationSync"
        const val CATCH_UP_INTERVAL_MS = 60 * 60 * 1_000L

        /** How long [savedServerFor] may take, as a media-server stream lookup (MediaServerStreams) */
        const val LOOKUP_TIMEOUT_MS = 5_000L
    }
}
