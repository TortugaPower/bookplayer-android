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
        "port":null,"username":"reader","headers":{"X-Api-Key":"k1"},"updatedAt":"2026-12-11T10:00:00Z"}]}"""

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
            """{"hostId":"jf-1","providerName":"jellyfin","url":"https://jf.example.com:8096","username":"reader","headers":{"X-Api-Key":"k1"}}""",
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

    @Test fun `a save whose header values can't be read here sends nothing`() = runBlocking {
        val server = save().copy(customHeaders = mapOf("X-Api-Key" to "")).also { servers.updateServer(it) }

        val done = PutIntegrationProcessor(servers) { api }
            .process(task(SyncTaskFactory.JOB_PUT_INTEGRATION, """{"hostId":"jf-1","serverId":${server.id}}"""))

        assertTrue(done)
        assertEquals(0, web.requestCount)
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
        sync.clear()
        assertTrue("a sign-out forgets them", sync.savedServers.first().isEmpty())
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
            SavedIntegration("jf-1", ExternalServiceType.JELLYFIN, "https://jf.example.com:8096", "reader", mapOf("X-Api-Key" to "k1")),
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
