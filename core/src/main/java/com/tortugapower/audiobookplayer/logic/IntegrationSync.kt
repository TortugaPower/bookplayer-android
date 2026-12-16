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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
    /** The uuid the account keeps for it, lowercase; a restore stores the connection under it */
    val uuid: String? = null,
)

/** The wire shapes of `/v1/user/integrations` and what they mean here: pure, so they're pinned by unit tests. */
object IntegrationPayloads {

    /** The provider name a server's external resources carry, which the API stores as `providerName` */
    fun providerName(type: ExternalServiceType): String = type.name.lowercase()

    /**
     * PUT's body for [server]: its hostId (the one its external resources carry), address, account and its custom
     * headers by name. A header's value never goes (they're often a proxy's credentials): the device that restores
     * the server asks for it along with the password, as iOS does. The port is part of the address, so it isn't sent
     * apart. A blank username is an anonymous connection: none.
     */
    fun bodyFor(server: ExternalServerEntity): IntegrationBody = IntegrationBody(
        uuid = server.uuid.lowercase(),
        hostId = ExternalServiceUtils.stableHostId(server),
        providerName = providerName(server.type),
        url = sentUrl(server.url),
        port = null,
        username = server.username?.takeIf { it.isNotBlank() },
        headers = ExternalServiceUtils.sanitizeCustomHeaders(server.customHeaders).orEmpty().mapValues { "" },
    )

    /** The address a save sends: without a user and password, query or fragment, and with no trailing `/` */
    fun sentUrl(url: String): String {
        val uri = try {
            java.net.URI(url.trim())
        } catch (e: java.net.URISyntaxException) {
            return url.trim().trimEnd('/')
        }
        if (uri.scheme == null || uri.host == null) return url.trim().trimEnd('/')
        return java.net.URI(uri.scheme, null, uri.host, uri.port, uri.path, null, null).toString().trimEnd('/')
    }

    /**
     * The hostId older builds saved for every AudiobookShelf server (`serverSettings.id`, the same on all of them):
     * no item carries it, so such an entry is never offered or looked up.
     */
    const val LEGACY_ABS_HOST_ID = "server-settings"

    /**
     * A listed server as the connect form takes it, or null when this app can't connect it (a provider it doesn't
     * know, Hardcover among them) or the entry lacks what a connection needs. A port the API keeps apart goes into
     * the address when the address has none.
     */
    fun savedFrom(dto: IntegrationDto): SavedIntegration? {
        val hostId = dto.hostId?.takeIf { it.isNotBlank() && !it.equals(LEGACY_ABS_HOST_ID, ignoreCase = true) } ?: return null
        val type = dto.providerName?.let(ExternalServiceUtils::serviceTypeFor) ?: return null
        val parsed = dto.url?.let(ServerAddress::parse) ?: return null
        val url = (if (parsed.port == null && dto.port != null) parsed.withPort(dto.port) else parsed).url ?: return null
        return SavedIntegration(
            hostId = hostId,
            type = type,
            url = url,
            username = dto.username?.takeIf { it.isNotBlank() },
            headers = dto.headers.orEmpty(),
            uuid = validUuid(dto.uuid),
        )
    }

    /** The error a save gets for a uuid another of the account's servers has: nothing was saved */
    const val UUID_CONFLICT = "uuid_conflict"

    /** [raw] as a lowercase uuid, or null when it isn't one */
    fun validUuid(raw: String?): String? = raw?.trim()?.takeIf {
        it.length == 36 && runCatching { java.util.UUID.fromString(it) }.isSuccess
    }?.lowercase()

    /** A new server uuid: random v4, lowercase, as library items get */
    fun newUuid(): String = java.util.UUID.randomUUID().toString()

    /**
     * Gives every row saved here under [hostId] the [uuid] (two accounts on one server share the host, and the
     * account keeps one uuid for it). Uuids compare case-insensitively: a row that has it already is left alone.
     */
    suspend fun setUuid(servers: ExternalServerRepository, hostId: String, uuid: String) {
        servers.allServers.first()
            .filter { ExternalServiceUtils.stableHostId(it).equals(hostId, ignoreCase = true) && !it.uuid.equals(uuid, ignoreCase = true) }
            .forEach { servers.updateServer(it.copy(uuid = uuid.lowercase())) }
    }

    /**
     * The listed servers this app can connect, one per hostId (the first kept). An entry under the legacy
     * AudiobookShelf id is left out ([LEGACY_ABS_HOST_ID]).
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
    fun stableIdForRestore(type: ExternalServiceType, restoredHostId: String, reportedStableId: String?, url: String): String? {
        // AudiobookShelf has no id of its own: none is ever stored, whatever the account's entry says
        if (type == ExternalServiceType.AUDIOBOOKSHELF) return null
        if (reportedStableId != null) return reportedStableId
        return if (ExternalServiceUtils.canonicalServerKey(url).equals(restoredHostId, ignoreCase = true)) null else restoredHostId
    }

    /**
     * Whether a response from `/v1/user/integrations` is done with: a success, or a 404, which means the API has no
     * such route yet (nothing is synced, and the app works on locally). A coded failure (`invalid_request`,
     * `not_subscribed`, `tier_required`) is thrown for the engine's policy: dropped, or the account checked. Anything
     * else, a 500 included, retries.
     */
    fun isDone(response: Response<*>): Boolean {
        response.throwIfCoded()
        return response.isSuccessful || response.code() == 404
    }
}

/**
 * Sends what's saved here under a hostId (`PUT /v1/user/integrations`), read when it runs; see
 * [SyncTaskFactory.createPutIntegrationTask]. Nothing saved under it any more: the task is done, and the host stays on
 * the account. Only a removal by hand removes one ([DeleteIntegrationProcessor]; its task supersedes a queued save):
 * a host that's gone here because the server's hostId changed (signed in again at a new address, or a Jellyfin server
 * reporting its id) stays, since another device may still reach the server there.
 */
class PutIntegrationProcessor(
    private val servers: ExternalServerRepository,
    private val api: () -> IntegrationsApi = { NetworkClient.integrationsApi },
) : TaskProcessor {
    override fun canHandle(jobType: String): Boolean = jobType == SyncTaskFactory.JOB_PUT_INTEGRATION

    override suspend fun process(task: SyncTaskEntity): Boolean {
        val payload = IntegrationTaskPayload.read(task) ?: return true // malformed → drop
        val server = IntegrationTaskPayload.serverFor(servers, payload) ?: return true
        return try {
            send(server)
        } catch (e: CodedFailureException) {
            if (e.failure.code != IntegrationPayloads.UUID_CONFLICT) throw e
            // The uuid is another of the account's servers' (only a bug gets here): a new one, sent once more. A
            // second conflict is thrown, and the engine drops it
            val hostId = ExternalServiceUtils.stableHostId(server)
            val fresh = IntegrationPayloads.newUuid()
            IntegrationPayloads.setUuid(servers, hostId, fresh)
            send(server.copy(uuid = fresh))
        }
    }

    /** PUTs [server]; the account keeps the first uuid it got for the host, so an answer with another is adopted */
    private suspend fun send(server: ExternalServerEntity): Boolean {
        val response = api().putIntegration(IntegrationPayloads.bodyFor(server))
        val done = IntegrationPayloads.isDone(response)
        if (response.isSuccessful) {
            IntegrationPayloads.validUuid(response.body()?.integration?.uuid)
                ?.takeIf { !it.equals(server.uuid, ignoreCase = true) }
                ?.let { IntegrationPayloads.setUuid(servers, ExternalServiceUtils.stableHostId(server), it) }
        }
        return done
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
 * server by asking only for its password (`/v1/user/integrations`; PRO and LITE). The password, the token and header
 * values never leave the device. iOS's `IntegrationServerSync` (TortugaPower/BookPlayer#1730); every client matches it.
 *
 * - A connection made or signed into again queues its save ([onServerSaved]); one removed by hand queues its removal
 *   ([onServerRemoved]), which removes it on every device. Both go through the sync queue.
 * - Once per signed-in account, the servers saved here before go up ([onAccountState]), except the ones the account
 *   was already seen to list.
 * - The account check ([checkAccount], on a library root refresh): the account is the source of truth, as for library
 *   items. A server here the account lists is confirmed; one it confirmed and no longer lists, two checks in a row,
 *   was removed on another device and is removed here too, quietly (nothing queued, its session left alone); one it
 *   never confirmed is sent, once per launch.
 * - [savedServers] is what Media Servers offers to sign in to again; [savedServerFor] looks a streamed item's server
 *   up for its prompt.
 *
 * A failed read is never "nothing saved", and changes nothing.
 */
class IntegrationSync(
    private val servers: ExternalServerRepository,
    private val syncTasks: SyncTaskRepository,
    private val account: suspend () -> AccountEntity?,
    private val api: () -> IntegrationsApi = { NetworkClient.integrationsApi },
    private val awaitToken: suspend () -> Unit = { NetworkClient.awaitTokenLoaded() },
    private val now: () -> Long = System::currentTimeMillis,
    /** Keeps the confirmed hosts and the one-time send across launches */
    private val store: SavedIntegrationStore = SavedIntegrationStore.None,
) {
    /** What reading the saved connections gave */
    sealed interface Listing {
        /** [hostIds]: every hostId listed (lowercased), the entries this app can't read too: still the account's */
        data class Loaded(val servers: List<SavedIntegration>, val hostIds: Set<String>) : Listing

        /** Not for this account (no cloud sync, or the API refused it) or not on this API (404): nothing synced */
        data object Unavailable : Listing

        /** The API couldn't answer now (offline, 5xx): try again later, never read as "nothing saved" */
        data object Failed : Listing
    }

    /** What's kept across launches; [accountId] is whose it is */
    private data class State(
        val accountId: String? = null,
        val confirmed: Set<String> = emptySet(),
        val initialSentFor: String? = null,
    )

    /** One change at a time: every update reads, changes and writes the state */
    private val stateLock = Mutex()
    /**
     * One account check at a time: two that overlapped would both pass the interval before either recorded its time,
     * and one empty list would count as both misses
     */
    private val checkLock = Mutex()
    private var state: State? = null

    /** The account's servers, as last read for Media Servers: empty while sync isn't active */
    private val saved = MutableStateFlow<List<SavedIntegration>>(emptyList())
    val savedServers: Flow<List<SavedIntegration>> = saved
    private val syncing = MutableStateFlow(false)
    /** Whether connections go to the account (a signed-in PRO or LITE account): removing one removes it everywhere */
    val syncActive: Flow<Boolean> = syncing

    // This launch only, as on iOS
    /** Confirmed hosts the last check found missing: removed if the next one does too */
    private val missingOnce = mutableSetOf<String>()
    /** Hosts sent by a check this launch: a server the API refuses isn't sent on every check */
    private val sentThisLaunch = mutableSetOf<String>()
    @Volatile private var lastCheckAt: Long? = null
    /** A root refresh asked for a check while the queue was busy: it runs once the sync lane empties */
    @Volatile private var checkOwed = false

    private suspend fun loadedState(): State =
        state ?: store.read()
            ?.let { State(it.accountId, it.confirmed.orEmpty().map(String::lowercase).toSet(), it.initialSentFor) }
            .let { it ?: State() }
            .also { state = it }

    private suspend fun keep(value: State) {
        state = value
        store.write(SavedIntegrationStore.Stored(value.accountId, value.confirmed.toList(), value.initialSentFor))
    }

    private suspend fun update(change: (State) -> State) = stateLock.withLock { keep(change(loadedState())) }

    /**
     * The account is [accountId] (null: signed out), with sync [syncActive] or not. A sign-out (or another account)
     * forgets the confirmed hosts and the one-time send; a lapse forgets the send, so it runs again on the return.
     * With sync active, the servers saved here go up once for this account, except the hosts the account was already
     * seen to list: after a lapse, one of those may have been removed on another device meanwhile.
     */
    suspend fun onAccountState(accountId: String?, syncActive: Boolean) {
        syncing.value = accountId != null && syncActive
        val toSend = stateLock.withLock {
            var current = loadedState()
            if (accountId == null || current.accountId != accountId) {
                current = State(accountId = accountId)
                synchronized(missingOnce) { missingOnce.clear() }
            }
            if (accountId == null || !syncActive) {
                saved.value = emptyList()
                keep(current.copy(initialSentFor = null))
                return@withLock emptyList()
            }
            if (current.initialSentFor == accountId) {
                keep(current)
                return@withLock emptyList()
            }
            val confirmed = current.confirmed
            keep(current.copy(initialSentFor = accountId))
            servers.allServers.first()
                .filter { ExternalServiceUtils.stableHostId(it).lowercase() !in confirmed }
                .distinctBy { ExternalServiceUtils.stableHostId(it).lowercase() }
        }
        toSend.forEach { onServerSaved(it) }
    }

    /** Queue a save of [server]'s current details: it was connected, or signed into again */
    suspend fun onServerSaved(server: ExternalServerEntity) {
        if (!canSync(account())) return
        SyncTaskFactory.createPutIntegrationTask(syncTasks, ExternalServiceUtils.stableHostId(server), server.id)
    }

    /**
     * Queue the removal of [server], deleted here by hand: it goes from the account, and so from every device. Not while
     * another saved connection here has its hostId (a second account on the same server): that one is saved instead.
     */
    suspend fun onServerRemoved(server: ExternalServerEntity) {
        if (!canSync(account())) return
        val hostId = ExternalServiceUtils.stableHostId(server)
        val remaining = servers.allServers.first()
            .firstOrNull { it.id != server.id && ExternalServiceUtils.stableHostId(it).equals(hostId, ignoreCase = true) }
        if (remaining != null) {
            SyncTaskFactory.createPutIntegrationTask(syncTasks, hostId, remaining.id)
        } else {
            forget(hostId)
        }
    }

    /** Removes [entry], a server saved to the account that isn't connected here, from the account (Media Servers) */
    suspend fun removeSaved(entry: SavedIntegration) {
        if (!canSync(account())) return
        forget(entry.hostId)
    }

    /**
     * Queues [hostId]'s removal and forgets it here: gone from the list Media Servers offers, and no longer confirmed,
     * so the same server added back before a save reaches the account is sent, never taken for one removed elsewhere.
     */
    private suspend fun forget(hostId: String) {
        SyncTaskFactory.createDeleteIntegrationTask(syncTasks, hostId)
        saved.value = saved.value.filterNot { it.hostId.equals(hostId, ignoreCase = true) }
        synchronized(missingOnce) { missingOnce.remove(hostId.lowercase()) }
        update { it.copy(confirmed = it.confirmed - hostId.lowercase()) }
    }

    /** Reads the account's servers for Media Servers, which offers the ones not connected here */
    suspend fun refreshSaved() {
        when (val listing = fetch()) {
            is Listing.Loaded -> saved.value = listing.servers
            Listing.Unavailable -> saved.value = emptyList()
            Listing.Failed -> Unit
        }
    }

    /**
     * The saved connection that serves items with [hostId]: by its hostId, else by its address (an item imported
     * before its Jellyfin server reported an id). Read from the API every time, never a kept copy; null when the
     * account has none, or the read failed or took longer than [timeoutMs] (someone is waiting): the caller then
     * offers the full connect form.
     */
    suspend fun savedServerFor(hostId: String, type: ExternalServiceType, timeoutMs: Long = LOOKUP_TIMEOUT_MS): SavedIntegration? =
        withTimeoutOrNull(timeoutMs) {
            (fetch() as? Listing.Loaded)?.let { IntegrationPayloads.matching(it.servers, hostId, type) }
        }

    /**
     * The account check, on a library root refresh (iOS `syncWithAccount`): at most every [CHECK_INTERVAL_MS], with
     * sync active, after the one-time send, with a server saved here, and with nothing in the sync queue (a save or a
     * removal on its way would make the list out of date). The queue is looked at again once the list is in. The
     * refresh has just queued its own listing, so a busy queue owes the check, run when the sync lane empties
     * ([onSyncLaneDrained]). One that starts while another runs does nothing: that one covers it.
     */
    suspend fun checkAccount() {
        if (!checkLock.tryLock()) return
        try {
            checkAccountNow()
        } finally {
            checkLock.unlock()
        }
    }

    private suspend fun checkAccountNow() {
        val current = account() ?: return
        if (!canSync(current)) return
        val last = lastCheckAt
        if (last != null && now() - last in 0 until CHECK_INTERVAL_MS) return
        if (stateLock.withLock { loadedState() }.initialSentFor != current.id) return
        if (servers.allServers.first().isEmpty()) return
        if (queueBusy()) {
            checkOwed = true
            return
        }
        checkOwed = false
        lastCheckAt = now()
        val listing = fetch() as? Listing.Loaded ?: return
        saved.value = listing.servers
        if (queueBusy()) {
            checkOwed = true
            return
        }
        if (account()?.id != current.id) return

        val listed = listing.hostIds + listing.servers.map { it.hostId.lowercase() }
        val toSend = mutableListOf<ExternalServerEntity>()
        // The rows and the confirmations change together, even if the screen that asked closes meanwhile
        withContext(NonCancellable) {
            stateLock.withLock {
                val state = loadedState()
                val confirmed = state.confirmed.toMutableSet()
                val missingNow = mutableSetOf<String>()
                val byHost = servers.allServers.first().groupBy { ExternalServiceUtils.stableHostId(it).lowercase() }
                byHost.forEach { (hostId, rows) ->
                    when {
                        hostId in listed -> confirmed += hostId
                        hostId in confirmed -> {
                            val missedBefore = synchronized(missingOnce) { hostId in missingOnce }
                            if (missedBefore) {
                                // Removed on another device: gone here too. Nothing queued (the account has it no
                                // more), and the session is left alone, so a mistaken removal costs only the password
                                rows.forEach { servers.deleteServer(it) }
                                confirmed -= hostId
                            } else {
                                missingNow += hostId
                            }
                        }
                        synchronized(sentThisLaunch) { sentThisLaunch.add(hostId) } -> toSend += rows.first()
                    }
                }
                synchronized(missingOnce) {
                    missingOnce.clear()
                    missingOnce += missingNow
                }
                keep(state.copy(confirmed = confirmed))
            }
        }
        toSend.forEach { onServerSaved(it) }
    }

    /** The engine's sync lane emptied: a check a root refresh owes runs now */
    suspend fun onSyncLaneDrained() {
        if (checkOwed) checkAccount()
    }

    /**
     * Whether the sync queue has work waiting: the library's lane, or the preferences lane the saves and removals ride.
     * A book's upload or download doesn't change the list.
     */
    private suspend fun queueBusy(): Boolean =
        syncTasks.countActiveTasksInQueue(SyncTaskFactory.QUEUE_SYNC) > 0 ||
            syncTasks.countActiveTasksInQueue(SyncTaskFactory.QUEUE_PREFERENCES) > 0

    /** Reads the list from the API */
    private suspend fun fetch(): Listing {
        val current = account()
        if (current == null || !canSync(current)) return Listing.Unavailable
        awaitToken()
        return try {
            val response = api().getIntegrations()
            when {
                response.isSuccessful -> {
                    // Only an explicit list is one: a body without it (a proxy, a changed API) is no answer, never "the
                    // account has none"
                    val integrations = response.body()?.integrations
                    if (integrations == null) {
                        Log.w(TAG, "The saved media servers came back without their list")
                        Listing.Failed
                    } else {
                        Listing.Loaded(
                            IntegrationPayloads.savedList(integrations),
                            integrations.mapNotNull { it.hostId?.takeIf(String::isNotBlank)?.lowercase() }.toSet(),
                        )
                    }
                }
                response.code() == 404 -> Listing.Unavailable
                // A coded refusal is about the account (not_subscribed, tier_required), as on /v1/library
                response.isCodedRefusal() -> Listing.Unavailable
                else -> Listing.Failed
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't read the saved media servers: ${e.javaClass.simpleName}")
            Listing.Failed
        }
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

        /** The account check runs at most this often */
        const val CHECK_INTERVAL_MS = 5 * 60 * 1_000L

        /** How long [savedServerFor] may take, as a media-server stream lookup (MediaServerStreams) */
        const val LOOKUP_TIMEOUT_MS = 5_000L
    }
}
