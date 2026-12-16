package com.tortugapower.audiobookplayer.logic

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.AccountEntity
import com.tortugapower.audiobookplayer.database.entities.AccountTier
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.database.entities.SyncTaskEntity
import com.tortugapower.audiobookplayer.database.entities.SyncTaskStatus
import com.tortugapower.audiobookplayer.network.DeleteIntegrationBody
import com.tortugapower.audiobookplayer.network.IntegrationBody
import com.tortugapower.audiobookplayer.network.IntegrationResponse
import com.tortugapower.audiobookplayer.network.IntegrationsApi
import com.tortugapower.audiobookplayer.network.IntegrationsResponse
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.RoomSyncTaskRepository
import com.tortugapower.audiobookplayer.repository.TokenCipher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.TimeUnit

/**
 * Saved media-server connections on the BookPlayer API, end to end against a MockWebServer and a real in-memory Room,
 * as iOS ships them (TortugaPower/BookPlayer#1730): what's queued when a connection is made or removed, what the
 * processors send and how each answer is taken, the one-time send of this device's servers, the account check that
 * keeps them in step with the account, and how a new device finds the connection an item's hostId points at.
 */
@RunWith(RobolectricTestRunner::class)
class IntegrationSyncTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var servers: ExternalServerRepository
    private lateinit var tasks: RoomSyncTaskRepository
    private lateinit var web: MockWebServer
    private lateinit var api: IntegrationsApi
    private var account: AccountEntity? = account(AccountTier.PRO)
    private var clock = 0L
    private val store = MemoryStore()

    private object PlainCipher : TokenCipher {
        override fun encrypt(plaintext: String) = plaintext
        override fun decrypt(stored: String) = stored
    }

    /** What the device keeps across launches, in memory: a second IntegrationSync over it is the next launch */
    private class MemoryStore : SavedIntegrationStore {
        var stored: SavedIntegrationStore.Stored? = null
        override suspend fun read() = stored
        override suspend fun write(stored: SavedIntegrationStore.Stored?) {
            this.stored = stored
        }
    }

    private fun account(tier: AccountTier, id: String = "acct-1") =
        AccountEntity(id = id, email = "reader@example.com", apiToken = "api-token", tier = tier)

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        servers = ExternalServerRepository(db.externalServerDao(), PlainCipher)
        tasks = RoomSyncTaskRepository(db.syncTaskDao())
        web = MockWebServer().apply { start() }
        api = retrofit2.Retrofit.Builder()
            .baseUrl(web.url("/"))
            .addConverterFactory(retrofit2.converter.gson.GsonConverterFactory.create())
            .build()
            .create(IntegrationsApi::class.java)
    }

    @After fun tearDown() {
        web.shutdown()
        db.close()
    }

    private fun sync(api: IntegrationsApi = this.api) = IntegrationSync(
        servers = servers,
        syncTasks = tasks,
        account = { account },
        api = { api },
        awaitToken = {},
        now = { clock },
        store = store,
    )

    private suspend fun save(
        type: ExternalServiceType = ExternalServiceType.JELLYFIN,
        url: String = "https://jf.example.com:8096",
        stableId: String? = "jf-1",
        username: String? = "reader",
        userId: String = "u1",
    ): ExternalServerEntity {
        val server = ExternalServerEntity(
            name = "Home", type = type, url = url, username = username, token = "tok",
            customHeaders = mapOf("X-Api-Key" to "k1"), stableId = stableId, userId = userId,
        )
        return server.copy(id = servers.saveServer(server))
    }

    private suspend fun queued(): List<SyncTaskEntity> = SyncTaskStatus.entries.flatMap { tasks.getTasksByStatus(it) }

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setBody(body)

    private val listing = """{"integrations":[{"hostId":"jf-1","providerName":"jellyfin","url":"https://jf.example.com:8096",
        "port":null,"username":"reader","headers":{"X-Api-Key":""},"updatedAt":"2026-12-11T10:00:00Z"}]}"""
    private val emptyListing = """{"integrations":[]}"""

    /** Sync turned on for the account (the one-time send ran) and the queue it filled has gone out */
    private suspend fun ready(sync: IntegrationSync) {
        sync.onAccountState(account!!.id, syncActive = true)
        tasks.deleteAllTasks()
    }

    /** An account check, past the interval since the last one, answered with [body] */
    private suspend fun check(sync: IntegrationSync, body: String) {
        clock += IntegrationSync.CHECK_INTERVAL_MS
        web.enqueue(json(200, body))
        sync.checkAccount()
    }

    // MARK: - Queueing

    @Test fun `connecting a server queues its save in the preferences lane, once`() = runBlocking {
        val server = save()

        sync().onServerSaved(server)
        sync().onServerSaved(server)

        val task = queued().single()
        assertEquals(SyncTaskFactory.JOB_PUT_INTEGRATION, task.jobType)
        assertEquals(SyncTaskFactory.QUEUE_PREFERENCES, task.queueKey)
        assertEquals("jf-1", task.taskID)
        // The task names the server; its details (the headers' values among them) stay in the servers table
        assertFalse(task.payload.contains("k1"))
    }

    @Test fun `nothing is queued without cloud sync`() = runBlocking {
        account = account(AccountTier.FREE)
        val server = save()

        sync().onServerSaved(server)
        sync().onAccountState(account!!.id, syncActive = false)
        servers.deleteServer(server)
        sync().onServerRemoved(server)

        assertTrue(queued().isEmpty())
    }

    @Test fun `removing a server queues its removal, superseding its queued save`() = runBlocking {
        val server = save()
        sync().onServerSaved(server)

        servers.deleteServer(server)
        sync().onServerRemoved(server)

        val task = queued().single()
        assertEquals(SyncTaskFactory.JOB_DELETE_INTEGRATION, task.jobType)
        assertEquals("jf-1", task.taskID)
    }

    @Test fun `removing one of two accounts on a server saves the other instead`() = runBlocking {
        val first = save(userId = "u1")
        val second = save(userId = "u2", username = "other")

        servers.deleteServer(first)
        sync().onServerRemoved(first)

        val task = queued().single()
        assertEquals(SyncTaskFactory.JOB_PUT_INTEGRATION, task.jobType)
        assertTrue(task.payload.contains("\"serverId\":${second.id}"))
    }

    // MARK: - Processors

    private fun task(jobType: String, payload: String) = SyncTaskEntity(
        id = "t", taskID = "jf-1", queueKey = SyncTaskFactory.QUEUE_PREFERENCES, jobType = jobType, position = 0, payload = payload,
    )

    @Test fun `the save PUTs the server's current details`() = runBlocking {
        val server = save()
        web.enqueue(json(200, """{"integration":{"hostId":"jf-1"}}"""))

        val done = PutIntegrationProcessor(servers) { api }
            .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"jf-1","serverId":${server.id}}"""))

        assertTrue(done)
        val request = web.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("PUT", request.method)
        assertEquals("/v1/user/integrations", request.path)
        assertEquals(
            """{"uuid":"${server.uuid}","hostId":"jf-1","providerName":"jellyfin","url":"https://jf.example.com:8096","username":"reader",""" +
                """"headers":{"X-Api-Key":""}}""",
            request.body.readUtf8(),
        )
    }

    @Test fun `a save for a host with nothing saved here any more sends nothing, so the host stays on the account`() = runBlocking {
        // The server was signed in to again at a new address before its queued save ran: the old host stays
        val moved = save(type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://moved.example.com", stableId = null)

        val done = PutIntegrationProcessor(servers) { api }
            .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"https://old.example.com","serverId":${moved.id}}"""))

        assertTrue(done)
        assertEquals(0, web.requestCount)
    }

    @Test fun `a 422 is dropped, never retried or parked`() = runBlocking {
        val server = save()
        web.enqueue(json(422, """{"message":"url must be a valid http(s) URL","error":"invalid_request"}"""))

        val error = try {
            PutIntegrationProcessor(servers) { api }
                .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"jf-1","serverId":${server.id}}"""))
            null
        } catch (e: CodedFailureException) {
            e
        }

        assertNotNull(error)
        // On the phone, where a coded failure would otherwise park
        assertSame(SyncFailureAction.Drop, SyncFailurePolicy.action(error, SyncTaskFactory.JOB_PUT_INTEGRATION, parkingEnabled = true))
        assertSame(SyncFailureAction.Drop, SyncFailurePolicy.action(error, SyncTaskFactory.JOB_DELETE_INTEGRATION, parkingEnabled = true))
    }

    @Test fun `an account refusal is handled as on the library`() = runBlocking {
        val server = save()
        web.enqueue(json(403, """{"message":"Upgrade","error":"tier_required"}"""))

        try {
            PutIntegrationProcessor(servers) { api }
                .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"jf-1","serverId":${server.id}}"""))
            fail("a coded refusal is thrown")
        } catch (e: CodedFailureException) {
            assertSame(SyncFailureAction.VerifyAccount, SyncFailurePolicy.action(e, SyncTaskFactory.JOB_PUT_INTEGRATION, parkingEnabled = true))
        }
    }

    @Test fun `a 500 is retried and leaves the servers here alone`() = runBlocking {
        val server = save()
        web.enqueue(json(500, """{"message":"Internal error"}"""))

        val done = PutIntegrationProcessor(servers) { api }
            .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"jf-1","serverId":${server.id}}"""))

        assertFalse(done)
        assertSame(SyncFailureAction.Retry, SyncFailurePolicy.action(RuntimeException(), SyncTaskFactory.JOB_PUT_INTEGRATION, true))
        assertEquals(listOf(server.id), servers.allServers.first().map { it.id })
    }

    @Test fun `a 404 means the API doesn't have the feature, so the task is done`() = runBlocking {
        val server = save()
        web.enqueue(json(404, "Cannot PUT /v1/user/integrations"))
        web.enqueue(json(404, "Cannot DELETE /v1/user/integrations"))

        assertTrue(
            PutIntegrationProcessor(servers) { api }
                .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"jf-1","serverId":${server.id}}"""))
        )
        servers.deleteServer(server)
        assertTrue(DeleteIntegrationProcessor(servers) { api }.process(task(SyncTaskFactory.JOB_DELETE_INTEGRATION, """{"hostId":"jf-1"}""")))
    }

    @Test fun `the removal DELETEs the hostId, unless the server was connected again`() = runBlocking {
        web.enqueue(json(200, """{"success":true}"""))

        assertTrue(DeleteIntegrationProcessor(servers) { api }.process(task(SyncTaskFactory.JOB_DELETE_INTEGRATION, """{"hostId":"jf-1"}""")))
        val request = web.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("DELETE", request.method)
        assertEquals("""{"hostId":"jf-1"}""", request.body.readUtf8())

        save()
        assertTrue(DeleteIntegrationProcessor(servers) { api }.process(task(SyncTaskFactory.JOB_DELETE_INTEGRATION, """{"hostId":"jf-1"}""")))
        assertEquals(1, web.requestCount)
    }

    // MARK: - The server's uuid

    private val accountUuid = "0b6a5e2c-9d41-4f8e-a3c7-5e1d2f9b8a70"

    private suspend fun uuids(): Map<String?, String> = servers.allServers.first().associate { it.userId to it.uuid }

    @Test fun `a save answered with another uuid adopts it, for every account here on the host`() = runBlocking {
        val first = save(userId = "u1")
        save(userId = "u2", username = "other")
        val elsewhere = save(url = "https://other.example.com", stableId = "jf-9", userId = "u3")
        // Another device connected the server first: the account keeps its uuid
        web.enqueue(json(200, """{"integration":{"uuid":"${accountUuid.uppercase()}","hostId":"jf-1"}}"""))

        assertTrue(
            PutIntegrationProcessor(servers) { api }
                .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"jf-1","serverId":${first.id}}"""))
        )

        assertEquals(mapOf("u1" to accountUuid, "u2" to accountUuid, "u3" to elsewhere.uuid), uuids())
    }

    @Test fun `uuids compare without case, so the same one in capitals isn't adopted`() = runBlocking {
        val server = save()
        servers.updateServer(server.copy(uuid = accountUuid.uppercase()))
        web.enqueue(json(200, """{"integration":{"uuid":"$accountUuid","hostId":"jf-1"}}"""))

        PutIntegrationProcessor(servers) { api }
            .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"jf-1","serverId":${server.id}}"""))

        assertEquals(accountUuid.uppercase(), servers.allServers.first().single().uuid)
        assertTrue(web.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8().contains("\"uuid\":\"$accountUuid\""))
    }

    @Test fun `a uuid conflict gets a new uuid and the save goes once more`() = runBlocking {
        val server = save()
        web.enqueue(json(409, """{"message":"uuid already used","error":"uuid_conflict"}"""))
        web.enqueue(json(200, """{"integration":{"hostId":"jf-1"}}"""))

        assertTrue(
            PutIntegrationProcessor(servers) { api }
                .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"jf-1","serverId":${server.id}}"""))
        )

        val uuidSent = Regex("\"uuid\":\"([^\"]+)\"")
        val first = uuidSent.find(web.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())!!.groupValues[1]
        val second = uuidSent.find(web.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8())!!.groupValues[1]
        assertEquals(server.uuid, first)
        val kept = servers.allServers.first().single().uuid
        assertEquals("the new one is kept here and sent", kept, second)
        assertFalse(kept.equals(server.uuid, ignoreCase = true))
        assertNotNull(IntegrationPayloads.validUuid(kept))
    }

    @Test fun `a second uuid conflict is dropped, not sent forever`() = runBlocking {
        val server = save()
        web.enqueue(json(409, """{"message":"uuid already used","error":"uuid_conflict"}"""))
        web.enqueue(json(409, """{"message":"uuid already used","error":"uuid_conflict"}"""))

        try {
            PutIntegrationProcessor(servers) { api }
                .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"jf-1","serverId":${server.id}}"""))
            fail("the second conflict is thrown")
        } catch (e: CodedFailureException) {
            assertSame(SyncFailureAction.Drop, SyncFailurePolicy.action(e, SyncTaskFactory.JOB_PUT_INTEGRATION, parkingEnabled = true))
        }
        assertEquals(2, web.requestCount)
    }

    private fun signIn(
        type: ExternalServiceType = ExternalServiceType.JELLYFIN,
        url: String = "https://jf.example.com:8096",
        stableId: String? = "jf-1",
        userId: String = "u1",
        restoredHostId: String? = null,
        restoredUuid: String? = null,
        replacingId: Long? = null,
    ) = ExternalServerSaver.SignIn(
        type = type, name = "Home", url = url, username = "reader", token = "tok", headers = null, stableId = stableId,
        userId = userId, replacingId = replacingId, restoredHostId = restoredHostId, restoredUuid = restoredUuid,
    )

    @Test fun `a restored server is stored under the account's uuid and hostId`() = runBlocking {
        val result = ExternalServerSaver.save(servers, signIn(stableId = null, restoredHostId = "jf-1", restoredUuid = accountUuid.uppercase()))

        assertEquals(accountUuid, result.server.uuid)
        assertEquals("jf-1", ExternalServiceUtils.stableHostId(result.server))
        assertEquals(accountUuid, servers.allServers.first().single().uuid)
    }

    @Test fun `a restore that lands on another host makes its own uuid`() = runBlocking {
        // The user corrected the AudiobookShelf address on the way in: the old entry keeps its uuid on the account
        val result = ExternalServerSaver.save(
            servers,
            signIn(
                type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://abs.example.com/abs", stableId = null,
                restoredHostId = "https://abs.example.com", restoredUuid = accountUuid,
            ),
        )

        assertFalse(result.server.uuid.equals(accountUuid, ignoreCase = true))
        assertNotNull(IntegrationPayloads.validUuid(result.server.uuid))
    }

    @Test fun `a second account on a server takes the host's uuid, and signing in again keeps it`() = runBlocking {
        val first = ExternalServerSaver.save(servers, signIn(userId = "u1")).server
        val second = ExternalServerSaver.save(servers, signIn(userId = "u2")).server
        val again = ExternalServerSaver.save(servers, signIn(userId = "u1")).server

        assertEquals(first.uuid, second.uuid)
        assertEquals(first.uuid, again.uuid)
        assertEquals(first.id, again.id)
    }

    @Test fun `signing in again at a new address gets a new uuid`() = runBlocking {
        val before = ExternalServerSaver.save(
            servers, signIn(type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://old.example.com", stableId = null),
        ).server

        val after = ExternalServerSaver.save(
            servers,
            signIn(type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://moved.example.com", stableId = null, replacingId = before.id),
        ).server

        assertEquals(before.id, after.id)
        assertFalse(after.uuid.equals(before.uuid, ignoreCase = true))
    }

    @Test fun `the account's empty header values never replace the ones here, nor its token`() = runBlocking {
        val server = save()
        val sync = sync()
        ready(sync)

        check(sync, listing)
        check(sync, listing)

        val here = servers.allServers.first().single()
        assertEquals(mapOf("X-Api-Key" to "k1"), here.customHeaders)
        assertEquals("tok", here.token)
        assertEquals(server.uuid, here.uuid)
    }

    // MARK: - Sending the servers saved before

    @Test fun `sync turning on sends this device's servers once for the account`() = runBlocking {
        save()
        save(type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://abs.example.com", stableId = null)

        sync().onAccountState("acct-1", syncActive = true)
        assertEquals(setOf("jf-1", "https://abs.example.com"), queued().map { it.taskID }.toSet())

        tasks.deleteAllTasks()
        // The next launch: sent already
        sync().onAccountState("acct-1", syncActive = true)
        assertTrue(queued().isEmpty())
    }

    @Test fun `the one-time send leaves out the hosts the account was already seen to list`() = runBlocking {
        save()
        save(type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://abs.example.com", stableId = null)
        store.stored = SavedIntegrationStore.Stored("acct-1", confirmed = listOf("jf-1"), initialSentFor = null)

        sync().onAccountState("acct-1", syncActive = true)

        // After a lapse, a confirmed one may have been removed on another device: sent again, it would come back
        assertEquals(listOf("https://abs.example.com"), queued().map { it.taskID })
    }

    @Test fun `a lapse sends them again on the return, and a sign-out forgets the confirmed hosts too`() = runBlocking {
        save()
        val sync = sync()
        ready(sync)
        check(sync, listing)
        assertEquals(listOf("jf-1"), store.stored?.confirmed)

        sync.onAccountState("acct-1", syncActive = false)
        assertNull(store.stored?.initialSentFor)
        assertEquals("a lapse keeps the confirmed hosts", listOf("jf-1"), store.stored?.confirmed)
        sync.onAccountState("acct-1", syncActive = true)
        assertTrue("confirmed: not sent again", queued().isEmpty())

        sync.onAccountState(null, syncActive = false)
        assertEquals(emptyList<String>(), store.stored?.confirmed)

        sync.onAccountState("acct-1", syncActive = true)
        assertEquals(listOf("jf-1"), queued().map { it.taskID })
    }

    // MARK: - The account check

    @Test fun `a server the account lists is confirmed, and kept across launches`() = runBlocking {
        save()
        val sync = sync()
        ready(sync)

        check(sync, listing)

        assertEquals(listOf("jf-1"), store.stored?.confirmed)
        assertTrue(queued().isEmpty())
        assertEquals(listOf("jf-1"), sync.savedServers.first().map { it.hostId })
    }

    @Test fun `a confirmed server is removed here only once two checks in a row miss it, quietly`() = runBlocking {
        save()
        val sync = sync()
        ready(sync)
        check(sync, listing)

        check(sync, emptyListing)
        assertEquals("one miss keeps it", 1, servers.allServers.first().size)
        assertEquals(listOf("jf-1"), store.stored?.confirmed)

        check(sync, emptyListing)
        assertTrue("removed on another device", servers.allServers.first().isEmpty())
        // Nothing for the API (it's gone there already), and no longer confirmed
        assertTrue(queued().isEmpty())
        assertEquals(emptyList<String>(), store.stored?.confirmed)
    }

    @Test fun `a server listed again between two misses is kept`() = runBlocking {
        save()
        val sync = sync()
        ready(sync)
        check(sync, listing)

        check(sync, emptyListing)
        check(sync, listing)
        check(sync, emptyListing)

        assertEquals(1, servers.allServers.first().size)
    }

    @Test fun `a server the account never confirmed is sent, once per launch, never removed`() = runBlocking {
        save()
        val sync = sync()
        ready(sync)

        check(sync, emptyListing)
        assertEquals(listOf(SyncTaskFactory.JOB_PUT_INTEGRATION), queued().map { it.jobType })

        // The API refused it (the task dropped): not sent on every check
        tasks.deleteAllTasks()
        check(sync, emptyListing)
        check(sync, emptyListing)
        assertTrue(queued().isEmpty())
        assertEquals(1, servers.allServers.first().size)

        // The next launch sends it again
        check(sync(), emptyListing)
        assertEquals(listOf(SyncTaskFactory.JOB_PUT_INTEGRATION), queued().map { it.jobType })
    }

    @Test fun `the check waits for the one-time send, a server here and an empty queue, and runs at most every 5 minutes`() = runBlocking {
        val sync = sync()
        clock = IntegrationSync.CHECK_INTERVAL_MS
        sync.checkAccount()
        assertEquals("not before the one-time send", 0, web.requestCount)

        ready(sync)
        sync.checkAccount()
        assertEquals("not without a server here", 0, web.requestCount)

        val server = save()
        sync.onServerSaved(server)
        sync.checkAccount()
        assertEquals("not with the queue busy", 0, web.requestCount)

        tasks.deleteAllTasks()
        web.enqueue(json(200, listing))
        sync.checkAccount()
        assertEquals(1, web.requestCount)

        clock += IntegrationSync.CHECK_INTERVAL_MS - 1
        sync.checkAccount()
        assertEquals("within 5 minutes", 1, web.requestCount)
    }

    @Test fun `a root refresh's own listing owes the check, which runs once the sync lane empties`() = runBlocking {
        save()
        val sync = sync()
        ready(sync)
        // The refresh queues its listing, then asks for the check
        assertTrue(SyncTaskFactory.createFetchContentsTask(tasks, null, force = true, canDelete = true))
        clock += IntegrationSync.CHECK_INTERVAL_MS
        sync.checkAccount()
        assertEquals(0, web.requestCount)

        // A book's upload in its own lane doesn't hold it back
        tasks.saveTask(
            SyncTaskEntity(id = "up", taskID = "book", queueKey = SyncTaskFactory.QUEUE_UPLOAD, jobType = "upload_file", position = 0, payload = "{}")
        )
        tasks.getTasksInQueueByStatus(SyncTaskFactory.QUEUE_SYNC, SyncTaskStatus.PENDING).forEach { tasks.deleteTask(it) }
        web.enqueue(json(200, listing))
        sync.onSyncLaneDrained()

        assertEquals(1, web.requestCount)
        assertEquals(listOf("jf-1"), store.stored?.confirmed)
        // Owed once: a later drain without a refresh reads nothing
        sync.onSyncLaneDrained()
        assertEquals(1, web.requestCount)
    }

    @Test fun `two checks that overlap count one miss, not two`() = runBlocking {
        save()
        store.stored = SavedIntegrationStore.Stored("acct-1", confirmed = listOf("jf-1"), initialSentFor = "acct-1")
        // The first check waits on its first read of what's kept, past the interval already: the second starts then
        val reading = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slowStore = object : SavedIntegrationStore {
            override suspend fun read(): SavedIntegrationStore.Stored? {
                reading.await()
                return store.read()
            }
            override suspend fun write(stored: SavedIntegrationStore.Stored?) = store.write(stored)
        }
        val sync = IntegrationSync(servers, tasks, { account }, { api }, {}, { clock }, slowStore)
        clock = IntegrationSync.CHECK_INTERVAL_MS
        web.enqueue(json(200, emptyListing))
        web.enqueue(json(200, emptyListing))

        val first = launch { sync.checkAccount() }
        val second = launch { sync.checkAccount() }
        yield()
        reading.complete(Unit)
        first.join()
        second.join()

        assertEquals(1, web.requestCount)
        assertEquals("one miss keeps it", 1, servers.allServers.first().size)
    }

    @Test fun `a check stops when something was queued while the list was on its way`() = runBlocking {
        val server = save()
        store.stored = SavedIntegrationStore.Stored("acct-1", confirmed = listOf("jf-1"), initialSentFor = "acct-1")
        lateinit var sync: IntegrationSync
        var queueDuringRead = true
        val busy = object : IntegrationsApi {
            override suspend fun getIntegrations(): retrofit2.Response<IntegrationsResponse> {
                if (queueDuringRead) sync.onServerSaved(server)
                return retrofit2.Response.success(IntegrationsResponse(emptyList()))
            }
            override suspend fun putIntegration(body: IntegrationBody): retrofit2.Response<IntegrationResponse> = error("unused")
            override suspend fun deleteIntegration(body: DeleteIntegrationBody): retrofit2.Response<Unit> = error("unused")
        }
        sync = sync(api = busy)

        clock += IntegrationSync.CHECK_INTERVAL_MS
        sync.checkAccount()
        tasks.deleteAllTasks()
        queueDuringRead = false
        clock += IntegrationSync.CHECK_INTERVAL_MS
        sync.checkAccount()

        // The first read didn't count as a miss: this was the first, so the server stays
        assertEquals(1, servers.allServers.first().size)
    }

    @Test fun `a failed read, a 404, a body without the list or no account changes nothing`() = runBlocking {
        save()
        val sync = sync()
        ready(sync)
        check(sync, listing)

        clock += IntegrationSync.CHECK_INTERVAL_MS
        web.enqueue(json(500, ""))
        sync.checkAccount()
        clock += IntegrationSync.CHECK_INTERVAL_MS
        web.enqueue(json(404, "Cannot GET /v1/user/integrations"))
        sync.checkAccount()
        check(sync, "{}")
        check(sync, """{"data":[]}""")
        account = null
        clock += IntegrationSync.CHECK_INTERVAL_MS
        sync.checkAccount()
        account = account(AccountTier.PRO)

        assertEquals(1, servers.allServers.first().size)
        assertTrue(queued().isEmpty())
        // None of them counted as a miss: one empty list now is the first
        check(sync, emptyListing)
        assertEquals(1, servers.allServers.first().size)
    }

    @Test fun `a server the account lists in a form this app can't read counts as listed`() = runBlocking {
        save()
        val sync = sync()
        ready(sync)
        check(sync, listing)

        val unreadable = listing.replace("https://jf.example.com:8096", "not an address")
        check(sync, unreadable)
        check(sync, unreadable)

        assertEquals(1, servers.allServers.first().size)
    }

    @Test fun `a server removed by hand is no longer confirmed, so added back it's sent`() = runBlocking {
        val server = save()
        val sync = sync()
        ready(sync)
        check(sync, listing)

        servers.deleteServer(server)
        sync.onServerRemoved(server)
        assertEquals(emptyList<String>(), store.stored?.confirmed)
        tasks.deleteAllTasks()

        save()
        check(sync, emptyListing)
        assertEquals(listOf(SyncTaskFactory.JOB_PUT_INTEGRATION), queued().map { it.jobType })
    }

    // MARK: - Restoring on a new device

    @Test fun `Media Servers offers the account's servers while sync is active`() = runBlocking {
        val sync = sync()
        web.enqueue(json(200, listing))
        sync.refreshSaved()
        assertEquals(listOf("jf-1"), sync.savedServers.first().map { it.hostId })

        // A failed read keeps what was read
        web.enqueue(json(500, ""))
        sync.refreshSaved()
        assertEquals(listOf("jf-1"), sync.savedServers.first().map { it.hostId })

        // Sync off: nothing offered, so removing one always reaches the API
        sync.onAccountState("acct-1", syncActive = false)
        assertTrue(sync.savedServers.first().isEmpty())
    }

    @Test fun `a removal reaches the account only while sync is active`() = runBlocking {
        val sync = sync()
        assertFalse(sync.syncActive.first())

        sync.onAccountState("acct-1", syncActive = true)
        assertTrue(sync.syncActive.first())
        sync.onAccountState("acct-1", syncActive = false)
        assertFalse("a lapse", sync.syncActive.first())
        sync.onAccountState("acct-1", syncActive = true)
        sync.onAccountState(null, syncActive = true)
        assertFalse("signed out", sync.syncActive.first())
    }

    @Test fun `removing a saved server from Media Servers queues its removal and stops offering it`() = runBlocking {
        val sync = sync()
        web.enqueue(json(200, listing))
        sync.refreshSaved()

        sync.removeSaved(sync.savedServers.first().single())

        assertTrue(sync.savedServers.first().isEmpty())
        val task = queued().single()
        assertEquals(SyncTaskFactory.JOB_DELETE_INTEGRATION, task.jobType)
        assertEquals("jf-1", task.taskID)
    }

    @Test fun `an item's hostId finds the connection saved for it, read from the API every time`() = runBlocking {
        val sync = sync()
        web.enqueue(json(200, listing))
        web.enqueue(json(200, listing))

        assertEquals(
            SavedIntegration("jf-1", ExternalServiceType.JELLYFIN, "https://jf.example.com:8096", "reader", mapOf("X-Api-Key" to "")),
            sync.savedServerFor("JF-1", ExternalServiceType.JELLYFIN),
        )
        assertNotNull(sync.savedServerFor("jf-1", ExternalServiceType.JELLYFIN))
        assertEquals("never a kept copy", 2, web.requestCount)
    }

    @Test fun `a failed lookup is no answer, and changes nothing`() = runBlocking {
        val server = save()
        web.enqueue(json(503, ""))
        web.enqueue(json(404, "Cannot GET /v1/user/integrations"))

        assertNull(sync().savedServerFor("jf-1", ExternalServiceType.JELLYFIN))
        assertNull(sync().savedServerFor("jf-1", ExternalServiceType.JELLYFIN))
        assertEquals(listOf(server.id), servers.allServers.first().map { it.id })
        assertTrue(queued().isEmpty())
    }

    @Test fun `a lookup on a slow network gives up in time, for the full connect form`() = runBlocking {
        web.enqueue(json(200, listing).setHeadersDelay(5, TimeUnit.SECONDS))

        val started = System.nanoTime()
        assertNull(sync().savedServerFor("jf-1", ExternalServiceType.JELLYFIN, timeoutMs = 300))
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 3_000)
    }

    @Test fun `the store seals what it keeps and reads an unreadable copy as nothing kept`() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("saved-integrations").toFile()
        val dataStore = androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(
            produceFile = { java.io.File(dir, "saved_integrations.preferences_pb") },
        )
        val sealing = object : TokenCipher {
            override fun encrypt(plaintext: String) = "sealed:" + plaintext.reversed()
            override fun decrypt(stored: String) = if (stored.startsWith("sealed:")) stored.removePrefix("sealed:").reversed() else ""
        }
        val stored = SavedIntegrationStore.Stored("acct-1", confirmed = listOf("jf-1"), initialSentFor = "acct-1")
        DataStoreSavedIntegrationStore(dataStore, sealing).write(stored)

        assertFalse(dataStore.data.first().asMap().values.any { it.toString().contains("jf-1") })
        assertEquals(stored, DataStoreSavedIntegrationStore(dataStore, sealing).read())
        // Another device's key (a restored backup): nothing kept
        assertNull(DataStoreSavedIntegrationStore(dataStore, PlainCipher).read())
        dir.deleteRecursively()
        Unit
    }

    @Test fun `a restored AudiobookShelf server never takes an id from the account's entry`() = runBlocking {
        val result = ExternalServerSaver.save(
            servers,
            ExternalServerSaver.SignIn(
                type = ExternalServiceType.AUDIOBOOKSHELF, name = "Home", url = "https://abs.example.com/abs",
                username = "reader", token = "tok", headers = null, stableId = null, userId = "u1",
                restoredHostId = "https://abs.example.com",
            ),
        )

        assertNull(result.server.stableId)
        assertEquals("https://abs.example.com/abs", ExternalServiceUtils.stableHostId(result.server))
    }

    @Test fun `an AudiobookShelf id an older build stored is ignored`() {
        val server = ExternalServerEntity(
            name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://abs.example.com", username = "reader",
            token = "tok", stableId = "server-settings", userId = "u1",
        )
        assertEquals("https://abs.example.com", ExternalServiceUtils.stableHostId(server))
    }

    @Test fun `once its server is signed in to from the prompt, the book is no longer missing it, so it plays`() = runBlocking {
        val resource = ExternalResourceEntity(
            providerName = "jellyfin", providerId = "item-1", syncStatus = ExternalResourceEntity.STATUS_STREAM,
            libraryItemUuid = "book", hostId = "jf-1",
        )
        fun prompt() = runBlocking {
            ExternalServiceUtils.missingServerPrompt(servers, listOf(resource), hasLocalFile = false, hasRemoteUrl = false)
        }
        assertEquals("jf-1", prompt()?.hostId)

        // The server didn't report its id this time: the restore pins the item's
        ExternalServerSaver.save(
            servers,
            ExternalServerSaver.SignIn(
                type = ExternalServiceType.JELLYFIN, name = "Home", url = "https://jf.example.com:8096",
                username = "reader", token = "tok", headers = null, stableId = null, userId = "u1",
                restoredHostId = "jf-1",
            ),
        )

        assertNull(prompt())
        // And it streams with the new token at once: the player's headers were read before this server existed
        assertEquals(
            "MediaBrowser Token=\"tok\"",
            PlaybackManager.getHeadersForUri(android.net.Uri.parse("https://jf.example.com:8096/Items/item-1/Download"))
                ?.get("Authorization"),
        )
    }
}
