package com.tortugapower.audiobookplayer.logic.preferences

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.AccountEntity
import com.tortugapower.audiobookplayer.database.entities.AccountTier
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.logic.PreferenceFetchProcessor
import com.tortugapower.audiobookplayer.logic.PreferenceUploadProcessor
import com.tortugapower.audiobookplayer.logic.SyncTaskFactory
import com.tortugapower.audiobookplayer.network.PreferenceEntryDto
import com.tortugapower.audiobookplayer.network.PreferencesApi
import com.tortugapower.audiobookplayer.network.PreferencesResponse
import com.tortugapower.audiobookplayer.repository.AccountRepository
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.RoomSyncTaskRepository
import com.tortugapower.audiobookplayer.repository.TokenCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.Response
import java.time.Instant

/** The account's list of media servers across its devices: each a real store, database, upload and pull, on one API. */
@RunWith(RobolectricTestRunner::class)
class SyncedMediaServersTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val gson = Gson()

    /** One tick per change, whichever device or server it's on */
    private var time = 1_000L

    private val api = object : PreferencesApi {
        val stored = mutableMapOf<String, PreferenceEntryDto>()

        override suspend fun getPreferences(prefix: String?) = Response.success(PreferencesResponse(stored.values.sortedBy { it.key }))

        override suspend fun setPreferences(body: Map<String, Any?>): Response<Unit> {
            (body["entries"] as List<*>).map { it as Map<*, *> }.forEach { entry ->
                val key = entry["key"] as String
                assertTrue("the API takes no other keys: $key", key.matches(Regex("[a-z0-9_:.-]{1,128}", RegexOption.IGNORE_CASE)))
                // Through JSON as on the wire, its fields in another order, as the database gives them back
                val value: Map<String, Any?> = gson.fromJson(gson.toJson(entry["value"]), object : TypeToken<Map<String, Any?>>() {}.type)
                stored[key] = PreferenceEntryDto(key, value.toSortedMap(), Instant.ofEpochMilli(++time).toString())
            }
            return Response.success(Unit)
        }

        override suspend fun deletePreferences(body: Map<String, Any?>): Response<Unit> = error("a removal is a change, not a delete")
    }

    private object PlainCipher : TokenCipher {
        override fun encrypt(plaintext: String) = plaintext
        override fun decrypt(stored: String) = stored
    }

    private inner class Device(tier: AccountTier? = AccountTier.PRO) {
        private val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries().setQueryExecutor { it.run() }.setTransactionExecutor { it.run() }.build()
        private val tasks = RoomSyncTaskRepository(db.syncTaskDao())
        private val account = MutableStateFlow(tier?.let(::account))
        val servers = ExternalServerRepository(db.externalServerDao(), PlainCipher, Dispatchers.Unconfined)
        val store = FakePreferencesStore()
        val changes = PreferenceChanges(store) { ++time }
        val ended = mutableListOf<String?>()
        val synced = SyncedMediaServers(store, servers, tasks, object : AccountRepository {
            override fun getAccountFlow(): Flow<AccountEntity?> = account
            override suspend fun getAccount(): AccountEntity? = account.value
            override suspend fun saveAccount(account: AccountEntity) = error("not here")
            override suspend fun deleteAccount() = error("not here")
        }, changes) { ended += it.token }

        init { devices += this }

        private fun account(tier: AccountTier) = AccountEntity(id = "u", email = "e", apiToken = "t", tier = tier)

        /** What a sign-in does once the server took it */
        suspend fun signIn(server: ExternalServerEntity): ExternalServerEntity =
            server.copy(id = servers.saveServer(server.copy(id = 0))).also { synced.put(it) }

        /** Signed in to again at another address, corrected on the way */
        suspend fun moved(server: ExternalServerEntity, url: String) {
            val moved = server.copy(url = url, oldAddresses = server.oldAddresses.orEmpty() + server.url)
            servers.replaceServer(moved)
            synced.put(moved)
        }

        /** The preferences lane: what's queued goes up, then the pull */
        suspend fun sync() {
            queued().forEach { task -> assertTrue(PreferenceUploadProcessor(api, changes).process(task)); tasks.deleteTask(task) }
            pull()
            queued().forEach { task -> assertTrue(PreferenceUploadProcessor(api, changes).process(task)); tasks.deleteTask(task) }
        }

        suspend fun pull() {
            SyncTaskFactory.createFetchPreferencesTask(tasks, force = true)
            val fetch = tasks.getPendingTasks().single { it.jobType == SyncTaskFactory.JOB_FETCH_PREFERENCES }
            assertTrue(PreferenceFetchProcessor(context, tasks, api, store = store, changes = changes, afterPull = synced::afterPull).process(fetch))
            tasks.deleteTask(fetch)
        }

        suspend fun queued() = tasks.getPendingTasks().filter { it.jobType == SyncTaskFactory.JOB_UPLOAD_PREFERENCE }

        suspend fun signOut() {
            account.value = null
            tasks.deleteAllTasks()
            changes.clearAll()
            synced.clearLocal()
        }

        fun lapse() { account.value = account(AccountTier.FREE) }

        fun signInToBookPlayer() { account.value = account(AccountTier.PRO) }

        suspend fun saved(): List<String> = servers.allServers.first().map { it.url }
        suspend fun offered(): List<ExternalServerEntity> = synced.offered.first()
        fun closeDatabase() = db.close()
    }

    private val devices = mutableListOf<Device>()

    @After fun tearDown() = devices.forEach { it.closeDatabase() }

    private val jellyfin = ExternalServerEntity(
        name = "Home", type = ExternalServiceType.JELLYFIN, url = "https://media.example.com:8920/jf/", username = "Gianni",
        token = "s3cret-token", refreshToken = "s3cret-refresh", stableId = "82F33A82", userId = "u1",
        customHeaders = mapOf("CF-Access-Client-Secret" to "s3cret-header", "CF-Access-Client-Id" to "s3cret-id"),
    )
    private val abs = ExternalServerEntity(
        name = "Books", type = ExternalServiceType.AUDIOBOOKSHELF, url = "http://192.168.1.10:13378", username = "gianni", token = "abs-token",
    )

    @Test fun `a server reaches the other device with everything but its secrets`() = runBlocking {
        val (phone, tablet) = Device() to Device()

        phone.signIn(jellyfin)
        assertTrue("the queue is in the database, and in a support report", phone.queued().none { "s3cret" in it.payload })
        phone.sync()
        tablet.sync()

        assertEquals(
            listOf(
                ExternalServerEntity(
                    name = "Home", type = ExternalServiceType.JELLYFIN, url = "https://media.example.com:8920/jf", username = "Gianni",
                    stableId = "82F33A82", customHeaders = mapOf("CF-Access-Client-Id" to "", "CF-Access-Client-Secret" to ""),
                )
            ),
            tablet.offered(),
        )
        assertTrue("another device's sign-in is its own", tablet.saved().isEmpty())
        assertTrue("signed in to here", phone.offered().isEmpty())

        tablet.signIn(tablet.offered().single().copy(token = "tablet-token"))
        assertTrue(tablet.offered().isEmpty())
        assertTrue("nothing the account doesn't know", tablet.queued().isEmpty())
    }

    @Test fun `removed on one device, it goes from all`() = runBlocking {
        val (phone, tablet, offered) = listOf(Device(), Device(), Device())
        val onPhone = phone.signIn(abs)
        for (device in listOf(phone, tablet, offered)) device.sync()
        tablet.signIn(abs.copy(token = "its own"))
        assertEquals(1, offered.offered().size)

        phone.synced.remove(onPhone)
        phone.sync()
        assertEquals("all that's left of it", listOf<Map<String, Any?>?>(mapOf("removed" to true)), api.stored.values.map { it.value })
        for (device in listOf(tablet, offered)) device.sync()

        for (device in devices) {
            assertTrue(device.saved().isEmpty())
            assertTrue(device.offered().isEmpty())
        }
        assertEquals(listOf(listOf<String?>("abs-token"), listOf<String?>("its own"), emptyList<String?>()), devices.map { it.ended })
    }

    @Test fun `a removed server comes back only when it's added again`() = runBlocking {
        val (phone, tablet, updatedLater) = listOf(Device(), Device(), Device())
        val onPhone = phone.signIn(abs)
        phone.sync()
        tablet.sync()
        val onTablet = tablet.signIn(abs)
        // Signed in to before servers were synced
        updatedLater.servers.saveServer(abs)

        phone.synced.remove(onPhone)
        phone.sync()
        // Its session expired before it heard
        tablet.synced.put(onTablet.copy(token = "renewed"))
        for (device in listOf(tablet, updatedLater, phone)) device.sync()

        for (device in devices) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())

        tablet.signIn(abs)
        for (device in listOf(tablet, phone, updatedLater)) device.sync()
        assertEquals(listOf(abs.url), tablet.saved())
        assertEquals(listOf("Books"), phone.offered().map { it.name })
        assertEquals(listOf("Books"), updatedLater.offered().map { it.name })
    }

    @Test fun `one server the devices reach at different addresses is one, by its id`() = runBlocking {
        val (phone, tablet, new) = listOf(Device(), Device(), Device())
        val onPhone = phone.signIn(jellyfin)
        phone.sync()
        tablet.sync()
        tablet.signIn(jellyfin.copy(url = "http://192.168.1.10:8096"))
        for (device in listOf(tablet, phone, new)) device.sync()
        assertTrue(phone.offered().isEmpty() && tablet.offered().isEmpty())
        assertEquals(1, new.offered().size)

        phone.synced.remove(onPhone)
        for (device in listOf(phone, tablet, new)) device.sync()
        for (device in devices) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())
    }

    @Test fun `a server that moved is offered where it is now, and a device at the old address stays signed in`() = runBlocking {
        // The API gives them back by key: for the first the old address comes first, for the second the new one
        for (server in listOf(abs.copy(username = "bruno"), abs.copy(username = "gianni"))) {
            api.stored.clear()
            val (phone, tablet, new) = listOf(Device(), Device(), Device())
            val onPhone = phone.signIn(server)
            phone.sync()
            tablet.sync()
            tablet.signIn(server)

            val moved = onPhone.copy(url = "https://books.example.com", oldAddresses = listOf(abs.url))
            phone.servers.replaceServer(moved)
            phone.synced.put(moved)
            for (device in listOf(phone, tablet, new)) device.sync()

            assertEquals(listOf(abs.url), tablet.saved())
            assertTrue(tablet.offered().isEmpty() && phone.offered().isEmpty())
            assertEquals("https://books.example.com" to listOf(abs.url), new.offered().single().let { it.url to it.oldAddresses })

            phone.synced.remove(moved)
            for (device in listOf(phone, tablet, new)) device.sync()
            for (device in listOf(phone, tablet, new)) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())
        }
    }

    /** A home address and one for outside, on one phone: taking one away isn't taking the server away */
    @Test fun `removing one of a server's two addresses keeps the other, here and elsewhere`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        val away = phone.signIn(jellyfin)
        val home = phone.signIn(jellyfin.copy(url = "http://192.168.1.10:8096", token = "home-token"))
        phone.sync()
        tablet.sync()
        tablet.signIn(jellyfin)

        phone.synced.remove(home)
        for (device in listOf(phone, tablet)) device.sync()
        assertEquals(listOf(away.url) to listOf(away.url), phone.saved() to tablet.saved())
        assertEquals(listOf<String?>("home-token"), phone.ended)

        phone.synced.remove(away)
        for (device in listOf(phone, tablet)) device.sync()
        for (device in devices) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())
    }

    /** Jellyfin's from before 1.1.3 have no id and never expire: such a device knows the server by its address alone */
    @Test fun `a sign-in without the server's id is the same server at the same address`() = runBlocking {
        for (removedOnOld in listOf(true, false)) {
            api.stored.clear()
            val (old, tablet, new) = listOf(Device(), Device(), Device())
            old.servers.saveServer(jellyfin.copy(stableId = null))
            old.sync()
            tablet.servers.saveServer(jellyfin)
            for (device in listOf(tablet, old, new)) device.sync()
            assertTrue(old.offered().isEmpty() && tablet.offered().isEmpty())
            assertEquals("with the id, so its books find it", listOf<String?>("82F33A82"), new.offered().map { it.stableId })

            val remover = if (removedOnOld) old else tablet
            remover.synced.remove(remover.servers.allServers.first().single())
            for (device in listOf(remover, old, tablet, new)) device.sync()
            for (device in listOf(old, tablet, new)) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())
        }
    }

    @Test fun `removed and added again, a device without the server's id stays signed in`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        for (device in devices) device.servers.saveServer(jellyfin.copy(stableId = null))
        for (device in devices) device.sync()

        phone.synced.remove(phone.servers.allServers.first().single())
        val again = phone.signIn(jellyfin)
        for (device in devices) device.sync()
        assertEquals(List(2) { listOf(jellyfin.url) }, devices.map { it.saved() })

        phone.synced.remove(again)
        for (device in devices) device.sync()
        for (device in devices) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())
    }

    /** The usual way to fix a connection. The marks it left on the account are still there when the others pull it all */
    @Test fun `removed and added again, the other devices stay signed in, new to the account or back on it`() = runBlocking {
        for (server in listOf(jellyfin, jellyfin.copy(username = "ana"), jellyfin.copy(username = "bruno"), jellyfin.copy(username = "c"), abs)) {
            api.stored.clear()
            val (phone, updated, back) = listOf(Device(), Device(), Device())
            val first = phone.signIn(server)
            phone.sync()
            for (device in listOf(updated, back)) device.servers.saveServer(server)
            back.sync()
            back.signOut()

            phone.synced.remove(first)
            phone.signIn(server)
            phone.sync()
            back.signInToBookPlayer()
            for (device in listOf(updated, back)) device.sync()

            assertEquals(List(3) { listOf(server.url) }, listOf(phone, updated, back).map { it.saved() })
        }
    }

    @Test fun `a removal reaches a device that only knows the address the server had`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        val moved = phone.signIn(abs.copy(url = "https://books.example.com", oldAddresses = listOf(abs.url)))
        phone.sync()
        tablet.servers.saveServer(abs)
        val updatedLater = Device().also { it.servers.saveServer(abs) }
        tablet.sync()
        assertTrue("it's the same one", tablet.offered().isEmpty())

        phone.synced.remove(moved)
        for (device in listOf(phone, tablet, updatedLater, phone)) device.sync()
        for (device in devices) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())
    }

    /** Added there by hand, that device never knew the address it had before. The account does */
    @Test fun `a device that only knows the new address counts the old one too`() = runBlocking {
        val (phone, tablet, new) = listOf(Device(), Device(), Device())
        phone.moved(phone.signIn(abs), "https://books.example.com")
        for (device in listOf(phone, tablet)) device.sync()

        val onTablet = tablet.signIn(abs.copy(url = "https://books.example.com"))
        for (device in listOf(tablet, phone, new)) device.sync()
        assertEquals(listOf(0, 0, 1), devices.map { it.offered().size })
        assertEquals(listOf(abs.url), new.offered().single().oldAddresses)

        assertTrue(tablet.synced.removesEverywhere.first()(onTablet))
        tablet.synced.remove(onTablet)
        for (device in listOf(tablet, phone, new)) device.sync()
        for (device in devices) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())
    }

    /** It moved, was added at its new address by hand, and the sign-in at the old one is cleared away */
    @Test fun `clearing away the old address keeps the server`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        val onPhone = phone.signIn(abs)
        phone.sync()
        tablet.sync()
        val onTablet = tablet.signIn(abs)
        phone.moved(onPhone, "https://books.example.com")
        for (device in listOf(phone, tablet)) device.sync()
        tablet.signIn(abs.copy(url = "https://books.example.com"))
        for (device in listOf(tablet, phone, tablet)) device.sync()

        assertTrue(!tablet.synced.removesEverywhere.first()(onTablet))
        tablet.synced.remove(onTablet)
        for (device in listOf(tablet, phone)) device.sync()
        assertEquals(List(2) { listOf("https://books.example.com") }, devices.map { it.saved() })
        assertEquals(listOf(0, 0), devices.map { it.offered().size })
    }

    /** Moved on one device, then again on another that hadn't known of the first time */
    @Test fun `a server that moved twice is still one`() = runBlocking {
        for (server in listOf("ana", "bruno", "gianni").map { abs.copy(username = it) }) {
            api.stored.clear()
            val (phone, tablet, new) = listOf(Device(), Device(), Device())
            phone.moved(phone.signIn(server), "https://books.example.com")
            for (device in listOf(phone, tablet)) device.sync()
            val onTablet = tablet.signIn(server.copy(url = "https://abs.example.com", oldAddresses = listOf("https://books.example.com")))
            for (device in listOf(tablet, phone, new)) device.sync()
            assertEquals(listOf(0, 0, 1), listOf(phone, tablet, new).map { it.offered().size })
            val offered = new.offered().single()
            assertEquals("https://abs.example.com", offered.url)
            assertEquals("books added at any of them find it", setOf(abs.url, "https://books.example.com"), offered.oldAddresses?.toSet())

            tablet.synced.remove(onTablet)
            for (device in listOf(tablet, phone, new)) device.sync()
            for (device in listOf(phone, tablet, new)) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())
        }
    }

    /** Home and away, and an old sign-in that knows the server by its home address alone */
    @Test fun `each address of a server with an id stays known`() = runBlocking {
        val (phone, tablet, old) = listOf(Device(), Device(), Device())
        val home = jellyfin.copy(url = "http://192.168.1.10:8096")
        phone.signIn(home)
        for (device in listOf(phone, tablet)) device.sync()
        val onTablet = tablet.signIn(jellyfin)
        tablet.sync()
        old.servers.saveServer(home.copy(stableId = null))
        for (device in listOf(old, phone, tablet)) device.sync()
        assertEquals(listOf(0, 0, 0), devices.map { it.offered().size })

        tablet.synced.remove(onTablet)
        for (device in listOf(tablet, phone, old)) device.sync()
        for (device in devices) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())
    }

    /** Typed with the space a keyboard adds, AudiobookShelf's sign-in works, and versions before kept it */
    @Test fun `a space after the username doesn't make another server`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        phone.servers.saveServer(abs.copy(username = "gianni "))
        phone.sync()
        tablet.sync()
        tablet.signIn(abs)
        assertTrue(phone.offered().isEmpty() && tablet.offered().isEmpty())

        tablet.synced.remove(tablet.servers.allServers.first().single())
        for (device in listOf(tablet, phone)) device.sync()
        for (device in devices) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())
    }

    @Test fun `another account on the same server is another server`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        val anas = phone.signIn(abs.copy(username = "ana"))
        phone.sync()
        tablet.sync()
        tablet.signIn(abs.copy(username = "Bruno"))
        assertEquals(listOf("ana"), tablet.offered().map { it.username })

        tablet.sync()
        phone.synced.remove(anas)
        for (device in listOf(phone, tablet)) device.sync()

        assertEquals(listOf(abs.url), tablet.saved())
        assertEquals(listOf("Bruno"), phone.offered().map { it.username })
    }

    /** The account isn't there to be changed: its other devices keep the server */
    @Test fun `signed out of BookPlayer, a removal stays on the device`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        val onPhone = phone.signIn(abs)
        phone.sync()
        tablet.sync()
        tablet.signIn(abs)
        assertTrue(phone.synced.removesEverywhere.first()(onPhone))

        phone.signOut()
        assertEquals("a sign-in is the device's", listOf(abs.url), phone.saved())
        assertTrue(!phone.synced.removesEverywhere.first()(onPhone))
        val added = phone.signIn(abs.copy(username = "ana"))
        phone.synced.remove(onPhone)
        phone.synced.remove(added)
        phone.signInToBookPlayer()
        for (device in listOf(phone, tablet)) device.sync()

        assertEquals(listOf(abs.url), tablet.saved())
        assertEquals(listOf("gianni"), phone.offered().map { it.username })
    }

    @Test fun `the servers saved before go up once, never to the next account`() = runBlocking {
        val phone = Device()
        phone.servers.saveServer(abs)
        phone.sync()
        assertEquals(1, api.stored.size)

        // Another person signs in on this phone, where the servers of the first stay
        phone.signOut()
        api.stored.clear()
        phone.signInToBookPlayer()
        phone.sync()

        assertEquals(listOf(abs.url), phone.saved())
        assertTrue(api.stored.isEmpty())

        // Nor by removing one of a server's two addresses before they sign in
        phone.signOut()
        val home = phone.servers.saveServer(jellyfin.copy(url = "http://192.168.1.10:8096"))
        phone.servers.saveServer(jellyfin)
        phone.synced.remove(phone.servers.getServerById(home)!!)
        phone.signInToBookPlayer()
        phone.sync()
        assertEquals(listOf(abs.url, jellyfin.url), phone.saved())
        assertTrue(api.stored.isEmpty())
    }

    /** As the question before it says. The account still has the server: subscribed again, it's offered here */
    @Test fun `without a subscription a removal stays on the device, later too`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        val onPhone = phone.signIn(abs)
        phone.sync()
        tablet.sync()
        tablet.signIn(abs)

        phone.lapse()
        assertTrue(!phone.synced.removesEverywhere.first()(onPhone))
        phone.synced.remove(onPhone)
        assertTrue(phone.saved().isEmpty() && phone.offered().isEmpty())

        phone.signInToBookPlayer()
        for (device in listOf(phone, tablet)) device.sync()
        assertEquals(listOf(abs.url), tablet.saved())
        assertEquals(listOf("Books"), phone.offered().map { it.name })
    }

    /** Added while signed out or FREE: it goes up with the first pull that finds a subscription */
    @Test fun `without a subscription a server waits to go up`() = runBlocking {
        val phone = Device(tier = AccountTier.FREE)
        phone.signIn(abs)
        assertTrue(phone.queued().isEmpty())

        phone.signInToBookPlayer()
        phone.sync()
        assertEquals("Books", api.stored.values.single().value?.get("name"))
    }

    @Test fun `what could hold a password stays here`() = runBlocking {
        val phone = Device()
        phone.signIn(abs.copy(url = "https://gianni:hunter2@books.example.com"))
        assertTrue(phone.queued().isEmpty())

        phone.signIn(abs.copy(customHeaders = mapOf("X-Api-Key: hunter2" to "", "X-Api-Key" to "hunter2"), oldAddresses = listOf("https://gianni:hunter2@books")))
        assertTrue("hunter2" !in phone.queued().single().payload)
        phone.sync()
        assertEquals(listOf("X-Api-Key"), api.stored.values.single().value?.get("headers"))
    }

    // Pinned: iOS has to make the same ones, or each platform lists the other's servers twice
    @Test fun `the key is the hash of type, server and username`() {
        assertEquals("media_server:682e2ba23d115c894a5ad0ae8f5b07152a2cadb1921f28f4e4d673cf4e99a0fb", SyncedMediaServers.keyOf(jellyfin))
        assertEquals("media_server:91b71192ebb720661a9316ad40fb4c2ed7de12391191adc6b632e30f9fde6f4d", SyncedMediaServers.keyOf(abs))

        val sameAbs = abs.copy(id = 3, url = "HTTP://192.168.1.10:13378/", username = "Gianni", name = "Other")
        assertEquals(SyncedMediaServers.keyOf(abs), SyncedMediaServers.keyOf(sameAbs))
        assertEquals(SyncedMediaServers.keyOf(jellyfin), SyncedMediaServers.keyOf(jellyfin.copy(url = "http://10.0.0.2", stableId = "82f33a82")))
        assertNotEquals(SyncedMediaServers.keyOf(abs), SyncedMediaServers.keyOf(abs.copy(username = "ana")))
        assertNotEquals(SyncedMediaServers.keyOf(abs), SyncedMediaServers.keyOf(abs.copy(type = ExternalServiceType.JELLYFIN)))
    }

    @Test fun `a pulled value nobody can sign in with is refused`() {
        fun decode(vararg fields: Pair<String, Any?>) = PreferenceFamily.MediaServer.decode(mapOf(*fields))
        assertNull(PreferenceFamily.MediaServer.decode(null))
        assertNull(decode())
        assertNull(decode("type" to "plex", "url" to "https://plex.example.com"))
        assertNull(decode("type" to "jellyfin", "url" to "javascript:alert(1)"))
        assertNull(decode("type" to "jellyfin", "url" to listOf("https://jf.example.com")))
        assertNull(decode("removed" to "yes"))
        assertEquals("""{"removed":true}""", decode("removed" to true))
        assertEquals("""{"type":"jellyfin","url":"https://jf.example.com"}""", decode("type" to "jellyfin", "url" to "https://jf.example.com"))
    }
}
