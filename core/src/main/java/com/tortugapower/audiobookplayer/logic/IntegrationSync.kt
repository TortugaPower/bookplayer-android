package com.tortugapower.audiobookplayer.logic

import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.tortugapower.audiobookplayer.database.entities.AccountEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.database.entities.SyncTaskEntity
import com.tortugapower.audiobookplayer.database.entities.SyncTaskStatus
import com.tortugapower.audiobookplayer.network.DeleteIntegrationBody
import com.tortugapower.audiobookplayer.network.IntegrationBody
import com.tortugapower.audiobookplayer.network.IntegrationDto
import com.tortugapower.audiobookplayer.network.IntegrationsApi
import com.tortugapower.audiobookplayer.network.NetworkClient
import com.tortugapower.audiobookplayer.network.throwIfCoded
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.SyncTaskRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
     * PUT's body for [server]: its hostId (the one its external resources carry), address, account and its custom
     * headers by name. A header's value never goes (they're often a proxy's credentials): the device that restores
     * the server asks for it along with the password, as iOS does for a value not set to sync. The port is part of the
     * address, so it isn't sent apart. A blank username is an anonymous connection: none.
     */
    fun bodyFor(server: ExternalServerEntity): IntegrationBody = IntegrationBody(
        hostId = ExternalServiceUtils.stableHostId(server),
        providerName = providerName(server.type),
        url = server.url,
        port = null,
        username = server.username?.takeIf { it.isNotBlank() },
        headers = ExternalServiceUtils.sanitizeCustomHeaders(server.customHeaders).orEmpty().mapValues { "" },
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
            hostId = hostIdFor(type, hostId, url),
            type = type,
            url = url,
            username = dto.username?.takeIf { it.isNotBlank() },
            headers = dto.headers.orEmpty(),
        )
    }

    /**
     * The hostId a listed server is known by here: the one it was saved under, except an AudiobookShelf one that isn't
     * an address. AudiobookShelf has no instance id, so its hostId is always its address key; an iOS connection saved
     * before that was fixed still sends `serverSettings.id`, the constant "server-settings" on every server, which
     * no item carries and which would put every such server under one id.
     */
    private fun hostIdFor(type: ExternalServiceType, hostId: String, url: String): String =
        if (type == ExternalServiceType.AUDIOBOOKSHELF && !hostId.contains("://")) ExternalServiceUtils.canonicalServerKey(url) else hostId

    /**
     * The listed servers this app can connect, one per server: two entries for one server (an iOS legacy id next to
     * the address key) are one here, the first kept.
     */
    fun savedList(dtos: List<IntegrationDto>): List<SavedIntegration> =
        dtos.mapNotNull(::savedFrom).distinctBy { it.type to it.hostId.lowercase() }

    /**
     * The saved server an item's [hostId] points at, for its provider [type]: by its hostId (ids compare as the
     * resolver's do), else by its address, as the resolver falls back to (a Jellyfin item imported before the
     * server's id was known carries the address key, while the server was saved under its id).
     */
    fun matching(saved: List<SavedIntegration>, hostId: String, type: ExternalServiceType): SavedIntegration? {
        val ofType = saved.filter { it.type == type }
        return ofType.firstOrNull { it.hostId.equals(hostId, ignoreCase = true) }
            ?: ofType.firstOrNull { ExternalServiceUtils.canonicalServerKey(it.url).equals(hostId, ignoreCase = true) }
    }

    /**
     * Whether the API's copy of [server] is out of date, or missing: what a catch-up sends again. Compared on what
     * PUT sends; the API returns the headers it was sent. A copy holding a header's value (sent before values stopped
     * going) is sent again, without it.
     */
    fun needsUpload(server: ExternalServerEntity, listed: List<SavedIntegration>): Boolean {
        val body = bodyFor(server)
        val copy = listed.firstOrNull { it.type == server.type && it.hostId.equals(body.hostId, ignoreCase = true) }
            ?: return true
        return ExternalServiceUtils.canonicalServerKey(copy.url) != ExternalServiceUtils.canonicalServerKey(body.url) ||
            copy.username != body.username ||
            copy.headers != body.headers
    }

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
    /** What a save sends, as one string: a refused save is sent again only once this changes */
    fun fingerprint(body: IntegrationBody): String = Gson().toJson(body)

    fun isDone(response: Response<*>): Boolean {
        response.throwIfCoded()
        return response.isSuccessful || response.code() == 404
    }
}

/** Sends a saved connection's current details (`PUT /v1/user/integrations`); see [SyncTaskFactory.createPutIntegrationTask] */
class PutIntegrationProcessor(
    private val servers: ExternalServerRepository,
    /** The account took the save of this hostId: [IntegrationSync.onSavedToAccount] */
    private val onSaved: suspend (hostId: String) -> Unit = {},
    /** The account refused this save as sent (`invalid_request`): [IntegrationSync.onRejectedByAccount] */
    private val onRejected: suspend (hostId: String, fingerprint: String) -> Unit = { _, _ -> },
    private val api: () -> IntegrationsApi = { NetworkClient.integrationsApi },
) : TaskProcessor {
    override fun canHandle(jobType: String): Boolean = jobType == SyncTaskFactory.JOB_PUT_INTEGRATION

    override suspend fun process(task: SyncTaskEntity): Boolean {
        val payload = IntegrationTaskPayload.read(task) ?: return true // malformed → drop
        val server = IntegrationTaskPayload.serverFor(servers, payload)
            // Removed since it was queued: its removal is queued too
            ?: return true
        val body = IntegrationPayloads.bodyFor(server)
        val response = api().putIntegration(body)
        val done = try {
            IntegrationPayloads.isDone(response)
        } catch (e: CodedFailureException) {
            // Dropped by the engine's policy; remembered so a catch-up doesn't send the same body again
            if (e.failure.code == INVALID_REQUEST) onRejected(body.hostId, IntegrationPayloads.fingerprint(body))
            throw e
        }
        if (response.isSuccessful) onSaved(body.hostId)
        return done
    }

    private companion object {
        const val INVALID_REQUEST = "invalid_request"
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
 * - [catchUp] (a root refresh, a sign-in, an upgrade, the app opening) reads the list and syncs the connections here
 *   with it, as a library listing does: the account is the source of truth. A connection the account confirmed (it
 *   was listed, or its save was taken) and no longer lists was removed on another device, so it's removed here too.
 *   One it never confirmed is sent: made before this existed, or while signed out or FREE, or whose save a lapse wiped.
 *
 * A failed read is never "nothing saved", and removes nothing.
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
    /** Keeps the list read across launches and sign-outs */
    private val store: SavedIntegrationStore = SavedIntegrationStore.None,
    /** Ends the session of a connection removed here because another device removed it (as a removal by hand does) */
    private val revoke: suspend (ExternalServerEntity) -> Unit = {},
) {
    /** What reading the saved connections gave */
    sealed interface Listing {
        data class Loaded(val servers: List<SavedIntegration>) : Listing

        /** Not for this account (no cloud sync, or the API refused it) or not on this API (404): nothing synced */
        data object Unavailable : Listing

        /** The API couldn't answer now (offline, 5xx): try again later, never read as "nothing saved" */
        data object Failed : Listing
    }

    /**
     * [confirmed]: the hostIds (lowercased) the account is known to hold, with when that was learned: listed by it, or
     * a save it took. Only those are removed here when a listing lacks them.
     */
    private data class Cache(
        val accountId: String,
        val servers: List<SavedIntegration>,
        val fetchedAt: Long,
        val confirmed: Map<String, Long> = emptyMap(),
        /** hostId → the [IntegrationPayloads.fingerprint] of a save the API refused (422): not sent again unchanged */
        val rejected: Map<String, String> = emptyMap(),
    )

    /** The last time stamp handed out: stamps never go back, whatever the wall clock does (an NTP step, a user change) */
    private var lastStamp = Long.MIN_VALUE
    private val stampLock = Any()

    /**
     * A time for ordering confirmations against list requests: the wall clock, but always after the last one, so a
     * save taken after a request is never stamped before it.
     */
    private fun stamp(): Long = synchronized(stampLock) {
        maxOf(now(), lastStamp + 1).also { lastStamp = it }
    }

    private fun noteStamps(value: Cache?) {
        val latest = value?.let { (it.confirmed.values + it.fetchedAt).maxOrNull() } ?: return
        synchronized(stampLock) { if (latest > lastStamp) lastStamp = latest }
    }

    private val cache = MutableStateFlow<Cache?>(null)
    private val loadLock = Mutex()
    @Volatile private var loaded = false

    /**
     * The connections last read for an account: kept after a sign-out, as the library is, and replaced when another
     * account signs in ([onAccountChanged]). Empty until one is read.
     */
    val savedServers: Flow<List<SavedIntegration>> = flow {
        ensureLoaded()
        emitAll(cache.map { it?.servers.orEmpty() })
    }

    /** Reads what the store kept, once: a kept copy is never fresh, so the next catch-up reads the API */
    private suspend fun ensureLoaded() {
        if (loaded) return
        loadLock.withLock {
            if (loaded) return
            val stored = store.read()
            if (stored != null && cache.value == null) {
                // Gson skips Kotlin's defaults: a copy kept before confirmations existed has none
                cache.value = Cache(
                    stored.accountId, stored.servers, fetchedAt = Long.MIN_VALUE, stored.confirmed.orEmpty(), stored.rejected.orEmpty(),
                )
                noteStamps(cache.value)
            }
            loaded = true
        }
    }

    /** Sets the list and keeps it in the store */
    private suspend fun keep(value: Cache?) {
        ensureLoaded()
        cache.value = value
        noteStamps(value)
        store.write(value?.let { SavedIntegrationStore.Stored(it.accountId, it.servers, it.confirmed, it.rejected) })
    }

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
            // Gone from the list read too, or the media-server list would offer it back at once as saved to the account. And
            // no longer confirmed: the same server added back before a save reaches the account is new, to be sent, never
            // a connection removed elsewhere
            ensureLoaded()
            cache.value?.let { current ->
                keep(
                    current.copy(
                        servers = current.servers.filterNot { saved -> saved.hostId.equals(hostId, ignoreCase = true) },
                        confirmed = current.confirmed - hostId.lowercase(),
                        rejected = current.rejected - hostId.lowercase(),
                    )
                )
            }
        }
    }

    /**
     * The saved connection that serves items with [hostId], or null when the API has none (or can't say): the caller
     * then offers the full connect form. Read from the list fetched at sign-in when it has it; a miss reads it again,
     * since another device may have saved it since. A failed read is tried again a couple of times first. Someone is
     * waiting on the answer, so it gives up after [timeoutMs] (a slow network): null, the full connect form. Signed out,
     * the list kept from the last account still answers.
     */
    suspend fun savedServerFor(hostId: String, type: ExternalServiceType, timeoutMs: Long = LOOKUP_TIMEOUT_MS): SavedIntegration? {
        ensureLoaded()
        cache.value?.servers
            ?.let { IntegrationPayloads.matching(it, hostId, type) }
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
        val readAt = cache.value?.fetchedAt ?: return
        val local = servers.allServers.first()
        val removed = removedElsewhere(local, listed, readAt)
        if (removed.isNotEmpty()) {
            // Not queued for removal: the account doesn't have them any more. The rows go first, then their
            // confirmations, and both finish even if the caller's screen closes meanwhile: a row left here without its
            // confirmation would read as never sent, and the next catch-up would put it back on the account
            val gone = removed.map { ExternalServiceUtils.stableHostId(it).lowercase() }.toSet()
            withContext(NonCancellable) {
                removed.forEach { servers.deleteServer(it) }
                cache.value?.let { keep(it.copy(confirmed = it.confirmed - gone)) }
            }
        }
        // Ending their sessions is a request each, best-effort, so it comes last
        removed.forEach { server ->
            try {
                revoke(server)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't end a removed server's session: ${e.javaClass.simpleName}")
            }
        }
        val rejectedNow = cache.value?.rejected.orEmpty()
        local.filter { it !in removed }
            // One save per hostId: two accounts on one server share it, and the account's copy is up to date when it
            // matches either of them (else each catch-up would send the other, flipping the copy back and forth)
            .groupBy { ExternalServiceUtils.stableHostId(it).lowercase() }
            .values
            .filter { group -> group.all { IntegrationPayloads.needsUpload(it, listed) } }
            // A save the account refused as it is would be refused again: sent once it changes
            .filterNot { group ->
                val sent = group.first()
                rejectedNow[ExternalServiceUtils.stableHostId(sent).lowercase()] == IntegrationPayloads.fingerprint(IntegrationPayloads.bodyFor(sent))
            }
            .forEach { group -> onServerSaved(group.first()) }
    }

    /**
     * The connections here that another device removed: the account confirmed them before the list was requested at
     * [readAt] (a save it took since may be missing from it), the list lacks them, and nothing about them waits in the queue (a
     * connection made again here, or a removal on its way).
     */
    private suspend fun removedElsewhere(local: List<ExternalServerEntity>, listed: List<SavedIntegration>, readAt: Long): List<ExternalServerEntity> {
        val confirmed = cache.value?.confirmed.orEmpty()
        val queued = SyncTaskStatus.entries.flatMap { syncTasks.getTasksByStatus(it) }
            .filter { it.jobType == SyncTaskFactory.JOB_PUT_INTEGRATION || it.jobType == SyncTaskFactory.JOB_DELETE_INTEGRATION }
            .map { it.taskID.lowercase() }
            .toSet()
        return local.filter { server ->
            val hostId = ExternalServiceUtils.stableHostId(server).lowercase()
            val confirmedAt = confirmed[hostId] ?: return@filter false
            confirmedAt < readAt &&
                hostId !in queued &&
                listed.none { it.type == server.type && it.hostId.equals(hostId, ignoreCase = true) }
        }
    }

    /** The account took a save of [hostId] (the PUT succeeded): it's the account's from now on */
    suspend fun onSavedToAccount(hostId: String) {
        val accountId = account()?.id ?: return
        ensureLoaded()
        val current = cache.value?.takeIf { it.accountId == accountId }
        val confirmed = current?.confirmed.orEmpty() + (hostId.lowercase() to stamp())
        keep(
            Cache(
                accountId, current?.servers.orEmpty(), current?.fetchedAt ?: Long.MIN_VALUE, confirmed,
                current?.rejected.orEmpty() - hostId.lowercase(),
            )
        )
    }

    /** The account refused a save of [hostId] as sent ([fingerprint]): catch-ups don't send it again until it changes */
    suspend fun onRejectedByAccount(hostId: String, fingerprint: String) {
        val accountId = account()?.id ?: return
        ensureLoaded()
        val current = cache.value?.takeIf { it.accountId == accountId } ?: Cache(accountId, emptyList(), Long.MIN_VALUE)
        keep(current.copy(rejected = current.rejected + (hostId.lowercase() to fingerprint)))
    }

    /**
     * The signed-in account is now [accountId]. Another account than the one the list was read for forgets it, so the
     * next one's is read afresh; a sign-out (null) keeps it, as the library stays.
     */
    suspend fun onAccountChanged(accountId: String?) {
        if (accountId == null) return
        ensureLoaded()
        val current = cache.value ?: return
        if (current.accountId != accountId) keep(null)
    }

    /** The list read for this account within [maxAgeMs], or null */
    private suspend fun cached(maxAgeMs: Long): Listing? {
        val accountId = account()?.id ?: return null
        ensureLoaded()
        return cache.value
            ?.takeIf { it.accountId == accountId && it.fetchedAt != Long.MIN_VALUE && kotlin.math.abs(now() - it.fetchedAt) <= maxAgeMs }
            ?.let { Listing.Loaded(it.servers) }
    }

    /** Reads the list from the API, keeping it for this account when it loads */
    private suspend fun fetch(): Listing {
        val current = account()
        // Signed out, or no cloud sync now: nothing to read, and what was kept stays, as the library does
        if (current == null || !canSync(current)) return Listing.Unavailable
        awaitToken()
        // The list is as of the request: a save the account takes while it's on its way may be missing from it
        val requestedAt = stamp()
        // Every hostId the account listed, the entries this app can't use too: those are still the account's
        var listedIds = emptySet<String>()
        val listing = try {
            val response = api().getIntegrations()
            when {
                response.isSuccessful -> {
                    // Only an explicit list is one: a body without it (a proxy, a changed API) is no answer, never "the
                    // account has none", which would remove every server here
                    val integrations = response.body()?.integrations
                    if (integrations == null) {
                        Log.w(TAG, "The saved media servers came back without their list")
                        Listing.Failed
                    } else {
                        listedIds = integrations.mapNotNull { it.hostId?.takeIf(String::isNotBlank)?.lowercase() }.toSet()
                        Listing.Loaded(IntegrationPayloads.savedList(integrations))
                    }
                }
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
            is Listing.Loaded -> {
                // What was confirmed before stays so (a connection this list lacks was removed elsewhere: catchUp acts
                // on it), and the listed ones are confirmed as of the request. Listed counts by the account's own
                // hostIds, so an entry this app can't read (an address it rejects, say) never reads as removed
                val before = cache.value?.takeIf { it.accountId == current.id }?.confirmed.orEmpty()
                val listedNow = listing.servers.map { it.hostId.lowercase() } + listedIds
                val rejected = cache.value?.takeIf { it.accountId == current.id }?.rejected.orEmpty()
                keep(Cache(current.id, listing.servers, requestedAt, before + listedNow.associateWith { requestedAt }, rejected))
            }
            // The API has nothing to offer this account any more; a failed read keeps what was read before
            Listing.Unavailable -> keep(null)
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
