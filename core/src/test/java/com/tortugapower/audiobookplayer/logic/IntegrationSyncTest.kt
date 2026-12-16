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
import com.tortugapower.audiobookplayer.network.IntegrationsApi
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.RoomSyncTaskRepository
import com.tortugapower.audiobookplayer.repository.TokenCipher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
 * Saved media-server connections on the BookPlayer API, end to end against a MockWebServer and a real in-memory Room:
 * what's queued when a connection is made or removed, what the processors send and how each answer is taken (a 422 is
 * dropped, a 500 retried, a 404 means the API doesn't have the feature), and how a new device finds the connection
 * an item's hostId points at.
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

    private object PlainCipher : TokenCipher {
        override fun encrypt(plaintext: String) = plaintext
        override fun decrypt(stored: String) = stored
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

    private fun sync(retryDelaysMs: List<Long> = listOf(0L, 0L)) = IntegrationSync(
        servers = servers,
        syncTasks = tasks,
        account = { account },
        api = { api },
        awaitToken = {},
        retryDelaysMs = retryDelaysMs,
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
            """{"hostId":"jf-1","providerName":"jellyfin","url":"https://jf.example.com:8096","username":"reader","headers":{"X-Api-Key":""}}""",
            request.body.readUtf8(),
        )
    }

    @Test fun `a save for a server removed since sends nothing`() = runBlocking {
        val done = PutIntegrationProcessor(servers) { api }
            .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"jf-1","serverId":3}"""))

        assertTrue(done)
        assertEquals(0, web.requestCount)
    }

    @Test fun `a 422 is dropped, never retried`() = runBlocking {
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

    @Test fun `a removed server leaves the account's list at once`() = runBlocking {
        val sync = sync()
        val server = save()
        web.enqueue(json(200, listing))
        sync.catchUp(force = true)
        assertEquals(listOf("jf-1"), sync.savedServers.first().map { it.hostId })

        servers.deleteServer(server)
        sync.onServerRemoved(server)

        // Not offered back as "saved to your account" while its DELETE waits in the queue
        assertTrue(sync.savedServers.first().isEmpty())
    }

    @Test fun `a server removed here and added back while signed out is sent, not removed`() = runBlocking {
        val sync = sync()
        val server = save()
        web.enqueue(json(200, listing))
        sync.catchUp(force = true)

        servers.deleteServer(server)
        sync.onServerRemoved(server)
        // Its DELETE ran
        tasks.deleteAllTasks()

        // Added back while signed out (no save queued), then the same account signs in again
        account = null
        sync.onAccountChanged(null)
        save()
        account = account(AccountTier.PRO)
        sync.onAccountChanged(account!!.id)
        Thread.sleep(5)
        web.enqueue(json(200, """{"integrations":[]}"""))
        sync.catchUp(force = true)

        assertEquals(1, servers.allServers.first().size)
        assertEquals(listOf(SyncTaskFactory.JOB_PUT_INTEGRATION), queued().map { it.jobType })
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

    // MARK: - Restoring on a new device

    @Test fun `the list read is offered until the API has nothing for the account, and a failed read keeps it`() = runBlocking {
        val sync = sync()
        assertTrue(sync.savedServers.first().isEmpty())

        web.enqueue(json(200, listing))
        sync.catchUp(force = true)
        assertEquals(listOf("jf-1"), sync.savedServers.first().map { it.hostId })

        web.enqueue(json(500, ""))
        sync.catchUp(force = true)
        assertEquals(listOf("jf-1"), sync.savedServers.first().map { it.hostId })

        web.enqueue(json(404, "Cannot GET /v1/user/integrations"))
        sync.catchUp(force = true)
        assertTrue(sync.savedServers.first().isEmpty())

        web.enqueue(json(200, listing))
        sync.catchUp(force = true)
        sync.onAccountChanged("acct-2")
        assertTrue("another account's sign-in forgets them", sync.savedServers.first().isEmpty())
    }

    /** What a [DataStoreSavedIntegrationStore] keeps, in memory */
    private class MemoryStore : SavedIntegrationStore {
        var stored: SavedIntegrationStore.Stored? = null
        override suspend fun read() = stored
        override suspend fun write(stored: SavedIntegrationStore.Stored?) { this.stored = stored }
    }

    @Test fun `a sign-out keeps the list, as the library stays, and another account's sign-in replaces it`() = runBlocking {
        val store = MemoryStore()
        val sync = IntegrationSync(servers, tasks, account = { account }, api = { api }, awaitToken = {}, store = store)
        web.enqueue(json(200, listing))
        sync.catchUp(force = true)

        account = null
        sync.onAccountChanged(null)
        sync.catchUp(force = true)
        assertEquals(listOf("jf-1"), sync.savedServers.first().map { it.hostId })
        // A streamed item's prompt still offers the sign-in, with nothing to ask the API
        assertEquals("https://jf.example.com:8096", sync.savedServerFor("jf-1", ExternalServiceType.JELLYFIN)?.url)
        assertEquals(1, web.requestCount)

        // The same account back keeps them until its own list is read
        account = account(AccountTier.PRO)
        sync.onAccountChanged("acct-1")
        assertEquals(listOf("jf-1"), sync.savedServers.first().map { it.hostId })

        account = account(AccountTier.PRO, id = "acct-2")
        sync.onAccountChanged("acct-2")
        assertTrue(sync.savedServers.first().isEmpty())
        assertNull(store.stored)
    }

    @Test fun `the list kept on the device is offered after a restart, and the next catch-up reads the API`() = runBlocking {
        val store = MemoryStore()
        web.enqueue(json(200, listing))
        IntegrationSync(servers, tasks, account = { account }, api = { api }, awaitToken = {}, store = store).catchUp(force = true)

        val restarted = IntegrationSync(servers, tasks, account = { account }, api = { api }, awaitToken = {}, store = store)
        assertEquals(listOf("jf-1"), restarted.savedServers.first().map { it.hostId })
        assertEquals(mapOf("X-Api-Key" to ""), restarted.savedServerFor("jf-1", ExternalServiceType.JELLYFIN)?.headers)
        assertEquals(1, web.requestCount)

        // A kept copy is never fresh: the first catch-up of the run reads the account's list
        web.enqueue(json(200, """{"integrations":[]}"""))
        restarted.catchUp()
        assertEquals(2, web.requestCount)
        assertTrue(restarted.savedServers.first().isEmpty())
        assertEquals(emptyList<SavedIntegration>(), store.stored?.servers)
    }

    // MARK: - Removed on another device

    private val emptyListing = """{"integrations":[]}"""

    @Test fun `a server the account listed and no longer lists was removed on another device, so it goes here too`() = runBlocking {
        val revoked = mutableListOf<Long>()
        val sync = IntegrationSync(servers, tasks, account = { account }, api = { api }, awaitToken = {}, revoke = { revoked += it.id })
        val server = save()
        web.enqueue(json(200, listing))
        sync.catchUp(force = true)
        assertEquals(1, servers.allServers.first().size)

        web.enqueue(json(200, emptyListing))
        sync.catchUp(force = true)

        assertTrue(servers.allServers.first().isEmpty())
        assertEquals(listOf(server.id), revoked)
        // The account has it no more: nothing to send
        assertTrue(queued().isEmpty())
    }

    @Test fun `a server the account never confirmed is sent, never removed`() = runBlocking {
        // Connected while signed out or FREE, or before this existed
        val sync = sync()
        save()
        web.enqueue(json(200, emptyListing))
        sync.catchUp(force = true)

        assertEquals(1, servers.allServers.first().size)
        assertEquals(listOf(SyncTaskFactory.JOB_PUT_INTEGRATION), queued().map { it.jobType })
    }

    @Test fun `a server connected again here is kept while its save waits in the queue`() = runBlocking {
        val sync = sync()
        val server = save()
        web.enqueue(json(200, listing))
        sync.catchUp(force = true)

        sync.onServerSaved(server)
        web.enqueue(json(200, emptyListing))
        sync.catchUp(force = true)

        assertEquals(1, servers.allServers.first().size)
    }

    @Test fun `a save the account took while the list was on its way is kept`() = runBlocking {
        lateinit var sync: IntegrationSync
        val server = save()
        val inFlight = object : IntegrationsApi {
            override suspend fun getIntegrations(): retrofit2.Response<com.tortugapower.audiobookplayer.network.IntegrationsResponse> {
                // The save is taken in the same millisecond, before the answer came: the list may lack it
                sync.onSavedToAccount(ExternalServiceUtils.stableHostId(server))
                return retrofit2.Response.success(com.tortugapower.audiobookplayer.network.IntegrationsResponse(emptyList()))
            }
            override suspend fun putIntegration(body: com.tortugapower.audiobookplayer.network.IntegrationBody) = api.putIntegration(body)
            override suspend fun deleteIntegration(body: com.tortugapower.audiobookplayer.network.DeleteIntegrationBody) = api.deleteIntegration(body)
        }
        sync = IntegrationSync(servers, tasks, account = { account }, api = { inFlight }, awaitToken = {}, now = { 1_000L })
        sync.catchUp(force = true)

        assertEquals(1, servers.allServers.first().size)
        // Sent again, in case the list is right
        assertEquals(listOf(SyncTaskFactory.JOB_PUT_INTEGRATION), queued().map { it.jobType })
    }

    @Test fun `a save the account took confirms the server, so a later list without it removes it`() = runBlocking {
        var clock = 1_000L
        val sync = IntegrationSync(servers, tasks, account = { account }, api = { api }, awaitToken = {}, now = { clock })
        val server = save()
        web.enqueue(json(200, """{"success":true}"""))
        assertTrue(
            PutIntegrationProcessor(servers, onSaved = sync::onSavedToAccount) { api }
                .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"jf-1","serverId":${server.id}}"""))
        )

        clock = 2_000L
        web.enqueue(json(200, emptyListing))
        sync.catchUp(force = true)
        assertTrue(servers.allServers.first().isEmpty())
    }

    @Test fun `a failed read, a 404 or no account removes nothing`() = runBlocking {
        val sync = sync()
        save()
        web.enqueue(json(200, listing))
        sync.catchUp(force = true)

        web.enqueue(json(500, ""))
        sync.catchUp(force = true)
        web.enqueue(json(404, "Cannot GET /v1/user/integrations"))
        sync.catchUp(force = true)
        account = null
        sync.catchUp(force = true)

        assertEquals(1, servers.allServers.first().size)
    }

    @Test fun `two accounts on one server send nothing while the account's copy is either of them`() = runBlocking {
        val sync = sync()
        save(username = "reader", userId = "u1")
        save(username = "other", userId = "u2")
        // The copy is the first account's
        web.enqueue(json(200, listing))
        sync.catchUp(force = true)
        web.enqueue(json(200, listing))
        sync.catchUp(force = true)

        assertTrue(queued().isEmpty())

        // A copy that's neither (changed elsewhere): one save for the hostId
        web.enqueue(json(200, listing.replace("\"username\":\"reader\"", "\"username\":\"someone-else\"")))
        sync.catchUp(force = true)
        assertEquals(listOf(SyncTaskFactory.JOB_PUT_INTEGRATION), queued().map { it.jobType })
    }

    @Test fun `a server the account lists in a form this app can't read is kept`() = runBlocking {
        val sync = sync()
        save()
        web.enqueue(json(200, listing))
        sync.catchUp(force = true)
        Thread.sleep(5)

        // Saved again elsewhere with an address this app rejects: still the account's
        web.enqueue(json(200, listing.replace("https://jf.example.com:8096", "https://user:pw@jf.example.com:8096?x=1")))
        sync.catchUp(force = true)

        assertEquals(1, servers.allServers.first().size)
    }

    @Test fun `a catch-up stopped while it ends sessions never puts a removed server back`() = runBlocking {
        save()
        save(url = "https://jf2.example.com:8096", stableId = "jf-2")
        val sync = IntegrationSync(
            servers, tasks, account = { account }, api = { api }, awaitToken = {}, retryDelaysMs = listOf(0L, 0L),
            // The screen that started it closes while the first session is being ended
            revoke = { throw kotlinx.coroutines.CancellationException("screen closed") },
        )
        val both = listing.replace("]}", """,{"hostId":"jf-2","providerName":"jellyfin","url":"https://jf2.example.com:8096","port":null,"username":"reader","headers":{"X-Api-Key":""}}]}""")
        web.enqueue(json(200, both))
        sync.catchUp(force = true)
        Thread.sleep(5)

        // Both removed on another device
        web.enqueue(json(200, """{"integrations":[]}"""))
        runCatching { sync.catchUp(force = true) }
        web.enqueue(json(200, """{"integrations":[]}"""))
        sync.catchUp(force = true)

        assertTrue(servers.allServers.first().isEmpty())
        assertTrue("nothing is sent back to the account", queued().isEmpty())
    }

    @Test fun `a 200 without the list is no answer, so it removes nothing`() = runBlocking {
        val sync = sync()
        save()
        web.enqueue(json(200, listing))
        sync.catchUp(force = true)

        // A proxy's page, a changed API: never "the account has none"
        web.enqueue(json(200, "{}"))
        sync.catchUp(force = true)
        web.enqueue(json(200, """{"data":[]}"""))
        sync.catchUp(force = true)

        assertEquals(1, servers.allServers.first().size)
        assertEquals(listOf("jf-1"), sync.savedServers.first().map { it.hostId })
    }

    // Another read meanwhile lists the server as of its own, later request, which confirms it again then: kept
    @Test fun `a save taken while a list is on its way keeps the server, whatever other read comes in between`() = runBlocking {
        var clock = 1_000L
        lateinit var sync: IntegrationSync
        val server = save()
        val hostId = ExternalServiceUtils.stableHostId(server)
        var calls = 0
        val racing = object : IntegrationsApi {
            override suspend fun getIntegrations(): retrofit2.Response<com.tortugapower.audiobookplayer.network.IntegrationsResponse> {
                calls++
                if (calls == 1) {
                    // While this list (requested at 1000, without the server) is on its way, the server's save is taken
                    // at 1500 and another read, at 2000, lists it
                    clock = 1_500L
                    sync.onSavedToAccount(hostId)
                    clock = 2_000L
                    assertNull(sync.savedServerFor("elsewhere", ExternalServiceType.JELLYFIN))
                    return retrofit2.Response.success(com.tortugapower.audiobookplayer.network.IntegrationsResponse(emptyList()))
                }
                return retrofit2.Response.success(
                    com.tortugapower.audiobookplayer.network.IntegrationsResponse(
                        listOf(com.google.gson.Gson().fromJson("""{"hostId":"jf-1","providerName":"jellyfin","url":"https://jf.example.com:8096","headers":{}}""", com.tortugapower.audiobookplayer.network.IntegrationDto::class.java))
                    )
                )
            }
            override suspend fun putIntegration(body: com.tortugapower.audiobookplayer.network.IntegrationBody) = error("unused")
            override suspend fun deleteIntegration(body: com.tortugapower.audiobookplayer.network.DeleteIntegrationBody) = error("unused")
        }
        sync = IntegrationSync(servers, tasks, account = { account }, api = { racing }, awaitToken = {}, now = { clock })

        sync.catchUp(force = true)

        assertEquals("the save taken after the list was requested keeps it", 1, servers.allServers.first().size)
    }

    @Test fun `a save taken after a list's request is never stamped before it, even when the clock steps back`() = runBlocking {
        var clock = 2_000L
        lateinit var sync: IntegrationSync
        val server = save()
        val hostId = ExternalServiceUtils.stableHostId(server)
        val api = object : IntegrationsApi {
            override suspend fun getIntegrations(): retrofit2.Response<com.tortugapower.audiobookplayer.network.IntegrationsResponse> {
                // While this list (requested at 2000, without the server) is on its way, the clock steps back an hour
                // and the server's save is taken
                clock = 2_000L - 3_600_000L
                sync.onSavedToAccount(hostId)
                return retrofit2.Response.success(com.tortugapower.audiobookplayer.network.IntegrationsResponse(emptyList()))
            }
            override suspend fun putIntegration(body: com.tortugapower.audiobookplayer.network.IntegrationBody) = error("unused")
            override suspend fun deleteIntegration(body: com.tortugapower.audiobookplayer.network.DeleteIntegrationBody) = error("unused")
        }
        sync = IntegrationSync(servers, tasks, account = { account }, api = { api }, awaitToken = {}, now = { clock })

        sync.catchUp(force = true)

        assertEquals(1, servers.allServers.first().size)
    }

    @Test fun `a save the account refused isn't sent again by a catch-up until it changes`() = runBlocking {
        val sync = sync()
        val server = save()
        web.enqueue(json(422, """{"message":"Bad","error":"invalid_request"}"""))
        val refused = runCatching {
            PutIntegrationProcessor(servers, onRejected = sync::onRejectedByAccount) { api }
                .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"jf-1","serverId":${server.id}}"""))
        }.exceptionOrNull()
        assertTrue(refused is CodedFailureException)

        web.enqueue(json(200, """{"integrations":[]}"""))
        sync.catchUp(force = true)
        assertTrue("the same body would be refused again", queued().isEmpty())

        // Changed here (signed into again under another name): sent
        servers.updateServer(server.copy(username = "renamed"))
        web.enqueue(json(200, """{"integrations":[]}"""))
        sync.catchUp(force = true)
        assertEquals(listOf(SyncTaskFactory.JOB_PUT_INTEGRATION), queued().map { it.jobType })
    }

    @Test fun `another account's list never removes this account's servers`() = runBlocking {
        val sync = sync()
        save()
        web.enqueue(json(200, listing))
        sync.catchUp(force = true)

        account = account(AccountTier.PRO, id = "acct-2")
        sync.onAccountChanged("acct-2")
        web.enqueue(json(200, emptyListing))
        sync.catchUp(force = true)

        assertEquals(1, servers.allServers.first().size)
        assertEquals("sent to the new account instead", listOf(SyncTaskFactory.JOB_PUT_INTEGRATION), queued().map { it.jobType })
    }

    @Test fun `the store seals the list and reads an unreadable one as nothing kept`() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("saved-integrations").toFile()
        val dataStore = androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(
            produceFile = { java.io.File(dir, "saved_integrations.preferences_pb") },
        )
        val sealing = object : TokenCipher {
            override fun encrypt(plaintext: String) = "sealed:" + plaintext.reversed()
            override fun decrypt(stored: String) = if (stored.startsWith("sealed:")) stored.removePrefix("sealed:").reversed() else ""
        }
        val stored = SavedIntegrationStore.Stored(
            "acct-1",
            listOf(SavedIntegration("jf-1", ExternalServiceType.JELLYFIN, "https://jf.example.com:8096", "reader", mapOf("X-Api-Key" to "k1"))),
        )
        DataStoreSavedIntegrationStore(dataStore, sealing).write(stored)

        assertFalse("header values never sit in the clear", dataStore.data.first().asMap().values.any { it.toString().contains("k1") })
        assertEquals(stored, DataStoreSavedIntegrationStore(dataStore, sealing).read())
        // Another device's key (a restored backup): nothing kept
        assertNull(DataStoreSavedIntegrationStore(dataStore, PlainCipher).read())

        DataStoreSavedIntegrationStore(dataStore, sealing).write(null)
        assertNull(DataStoreSavedIntegrationStore(dataStore, sealing).read())
        dir.deleteRecursively()
        Unit
    }

    @Test fun `a recent read is reused, an older one read again`() = runBlocking {
        var clock = 0L
        val sync = IntegrationSync(servers, tasks, account = { account }, api = { api }, awaitToken = {}, now = { clock })
        web.enqueue(json(200, listing))
        sync.catchUp(maxAgeMs = 1_000)
        clock = 1_000
        sync.catchUp(maxAgeMs = 1_000)
        assertEquals(1, web.requestCount)

        clock = 1_001
        web.enqueue(json(200, listing))
        sync.catchUp(maxAgeMs = 1_000)
        assertEquals(2, web.requestCount)
    }


    @Test fun `an item's unknown hostId finds the connection saved for it`() = runBlocking {
        web.enqueue(json(200, listing))

        val saved = sync().savedServerFor("JF-1", ExternalServiceType.JELLYFIN)

        assertEquals(
            SavedIntegration("jf-1", ExternalServiceType.JELLYFIN, "https://jf.example.com:8096", "reader", mapOf("X-Api-Key" to "")),
            saved,
        )
        assertEquals("GET", web.takeRequest(1, TimeUnit.SECONDS)!!.method)
    }

    @Test fun `the list read at sign-in serves the lookup, and a miss reads it again`() = runBlocking {
        val sync = sync()
        web.enqueue(json(200, listing))
        sync.catchUp(force = true)

        assertNotNull(sync.savedServerFor("jf-1", ExternalServiceType.JELLYFIN))
        assertEquals(1, web.requestCount)

        web.enqueue(json(200, """{"integrations":[]}"""))
        assertNull(sync.savedServerFor("other", ExternalServiceType.JELLYFIN))
        assertEquals(2, web.requestCount)
    }

    @Test fun `a failed read is tried again, then gives up without touching anything`() = runBlocking {
        val server = save()
        web.enqueue(json(500, """{"message":"Internal error"}"""))
        web.enqueue(json(200, listing))

        assertNotNull(sync().savedServerFor("jf-1", ExternalServiceType.JELLYFIN))

        repeat(3) { web.enqueue(json(503, "")) }
        assertNull(sync(retryDelaysMs = listOf(0L, 0L)).savedServerFor("missing", ExternalServiceType.JELLYFIN))
        assertEquals(5, web.requestCount)
        // A failed read is never "nothing saved": nothing here was deleted or queued
        assertEquals(listOf(server.id), servers.allServers.first().map { it.id })
        assertTrue(queued().isEmpty())
    }

    @Test fun `a lookup on a slow network gives up in time, for the full connect form`() = runBlocking {
        web.enqueue(json(200, listing).setHeadersDelay(5, TimeUnit.SECONDS))

        val started = System.nanoTime()
        assertNull(sync().savedServerFor("jf-1", ExternalServiceType.JELLYFIN, timeoutMs = 300))
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 3_000)
    }

    @Test fun `a 404 from the API reads as nothing synced`() = runBlocking {
        web.enqueue(json(404, "Cannot GET /v1/user/integrations"))

        assertNull(sync().savedServerFor("jf-1", ExternalServiceType.JELLYFIN))
        assertEquals(1, web.requestCount)
    }

    @Test fun `a catch-up sends what the API lacks, and a failed one sends nothing`() = runBlocking {
        val listed = save()
        val missing = save(type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://abs.example.com", stableId = null)
        web.enqueue(json(500, ""))
        sync().catchUp(force = true)
        assertTrue(queued().isEmpty())

        web.enqueue(json(200, listing))
        sync().catchUp(force = true)

        val task = queued().single()
        assertEquals("https://abs.example.com", task.taskID)
        assertTrue(task.payload.contains("\"serverId\":${missing.id}"))
        assertNotNull(listed)
    }

    @Test fun `a restored sign-in stores the connection under the item's hostId`() = runBlocking {
        // An AudiobookShelf book synced down with the address it was imported from as its hostId
        val resource = ExternalResourceEntity(
            providerName = "audiobookshelf", providerId = "li_1", syncStatus = ExternalResourceEntity.STATUS_STREAM,
            libraryItemUuid = "book", hostId = "https://abs.example.com",
        )
        assertNull(ExternalServiceUtils.serverForResource(servers, resource))

        // The user reached it at another address on the way in (a path behind a proxy): the items still resolve to it
        val result = ExternalServerSaver.save(
            servers,
            ExternalServerSaver.SignIn(
                type = ExternalServiceType.AUDIOBOOKSHELF, name = "Home", url = "https://abs.example.com/abs",
                username = "reader", token = "tok", headers = null, stableId = null, userId = "u1",
                restoredHostId = "https://abs.example.com",
            ),
        )

        assertEquals(result.server.id, ExternalServiceUtils.serverForResource(servers, resource)?.id)
        assertEquals("https://abs.example.com", ExternalServiceUtils.stableHostId(result.server))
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
