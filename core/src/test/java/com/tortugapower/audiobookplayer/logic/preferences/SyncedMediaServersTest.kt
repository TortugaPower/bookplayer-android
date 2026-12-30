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

        suspend fun remove(url: String) = synced.remove(row(url))
        suspend fun removesEverywhere(url: String) = synced.removesEverywhere.first()(row(url))
        private suspend fun row(url: String) = servers.allServers.first().single { it.url == url }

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
        name = "Books", type = ExternalServiceType.AUDIOBOOKSHELF, url = "http://192.168.1.10:13378", username = "gianni", token = "abs-token", userId = "u-gianni",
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
        assertEquals("all that's left of it", setOf<Map<String, Any?>?>(mapOf("removed" to true)), api.stored.values.map { it.value }.toSet())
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




    /** It moved, or one address only works at home. AudiobookShelf has no id for the server, but it has one for the user */
    @Test fun `a server is one at any address`() = runBlocking {
        val (home, away) = "http://192.168.1.10:13378" to "https://books.example.com"
        for (server in listOf(jellyfin, abs)) {
            api.stored.clear()
            val (phone, tablet, new) = listOf(Device(), Device(), Device())
            phone.signIn(server.copy(url = home))
            for (device in listOf(phone, tablet)) device.sync()
            tablet.signIn(server.copy(url = away))
            for (device in listOf(tablet, phone, new)) device.sync()
            assertEquals(listOf(0, 0, 1), listOf(phone, tablet, new).map { it.offered().size })
            assertEquals("the last one it was signed in to at", away, new.offered().single().url)
            assertEquals(1, api.stored.size)

            // Added there by hand too, then the one that no longer answers is cleared away
            phone.signIn(server.copy(url = away, token = "away-token"))
            assertTrue(!phone.removesEverywhere(home))
            phone.remove(home)
            for (device in listOf(phone, tablet, new)) device.sync()
            assertEquals(listOf(listOf(away), listOf(away)), listOf(phone, tablet).map { it.saved() })
            assertEquals(listOf(server.token), phone.ended)

            val updatedLater = Device().also { it.servers.saveServer(server.copy(url = home)) }
            assertTrue(phone.removesEverywhere(away))
            phone.remove(away)
            for (device in listOf(phone, tablet, new, updatedLater, phone)) device.sync()
            for (device in listOf(phone, tablet, new, updatedLater)) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())
        }
    }

    /** Signed in to again on one device, it's cleared away on the other, which hears of the new address that way */
    @Test fun `clearing away the address a server left keeps it on the other devices`() = runBlocking {
        val (home, moved) = "http://192.168.1.10:13378" to "https://books.example.com"
        for (server in listOf(jellyfin, abs)) {
            api.stored.clear()
            val (phone, tablet) = Device() to Device()
            phone.signIn(server.copy(url = home))
            for (device in listOf(phone, tablet)) device.sync()
            tablet.signIn(server.copy(url = home))
            phone.remove(home)
            phone.signIn(server.copy(url = moved))
            for (device in listOf(phone, tablet)) device.sync()

            assertEquals(listOf(home), tablet.saved())
            assertTrue(!tablet.removesEverywhere(home))
            tablet.remove(home)
            assertEquals("at once", listOf(moved), tablet.offered().map { it.url })
            for (device in listOf(tablet, phone)) device.sync()
            assertEquals(listOf(moved) to emptyList<String>(), phone.saved() to tablet.saved())
            val offered = tablet.offered().single()
            assertEquals(moved, offered.url)

            // From there it does go from both
            assertTrue(tablet.synced.removesEverywhere.first()(offered))
            tablet.synced.remove(offered)
            for (device in listOf(tablet, phone)) device.sync()
            for (device in listOf(phone, tablet)) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())
        }
    }

    /** Home and outside here, and it moved again: the other device is signed in where it is now */
    @Test fun `clearing away both addresses a server left keeps it on the other devices`() = runBlocking {
        val (home, away, moved) = listOf("http://192.168.1.10:13378", "https://books.example.com", "https://new.example.com")
        for (server in listOf(jellyfin, abs)) {
            api.stored.clear()
            val (phone, tablet) = Device() to Device()
            for (url in listOf(home, away)) phone.signIn(server.copy(url = url))
            phone.sync()
            tablet.signIn(server.copy(url = moved))
            for (device in listOf(tablet, phone)) device.sync()

            for (url in listOf(home, away)) {
                assertTrue(!phone.removesEverywhere(url))
                phone.remove(url)
                for (device in listOf(phone, tablet)) device.sync()
                assertEquals(listOf<Any?>(moved), api.stored.values.map { it.value?.get("url") })
            }
            assertEquals(listOf(moved), tablet.saved())
            assertEquals(listOf(moved), phone.offered().map { it.url })
        }
    }

    /** AudiobookShelf tells no name, so its host is one: not for the server at another address, where a given one stays */
    @Test fun `a server keeps the name it was given, wherever it is`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        val home = phone.signIn(abs.copy(name = "192.168.1.10"))
        for (device in devices) device.sync()
        tablet.signIn(abs.copy(name = "books.example.com", url = "https://books.example.com"))
        for (device in listOf(tablet, phone)) device.sync()
        fun entry() = api.stored.values.single().value!!.let { it["name"] to it["url"] }
        assertEquals("books.example.com" to "https://books.example.com", entry())

        phone.synced.rename(home.copy(name = "Attic"))
        for (device in devices) device.sync()
        assertEquals("only its name", "Attic" to "https://books.example.com", entry())
        tablet.signIn(abs.copy(name = "books.example.com", url = "https://books.example.com"))
        tablet.sync()
        assertEquals("Attic" to "https://books.example.com", entry())
    }

    /** Two servers can have been at one address, and each has a "gianni" */
    @Test fun `another server at the same address is another server`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        phone.signIn(abs.copy(userId = "u-1"))
        for (device in devices) device.sync()
        tablet.signIn(abs.copy(userId = "u-2"))
        for (device in listOf(tablet, phone)) device.sync()
        assertEquals(listOf<String?>("u-2"), phone.offered().map { it.userId })

        phone.remove(abs.url)
        for (device in devices) device.sync()
        assertEquals(listOf(abs.url), tablet.saved())
    }

    /** Its app hasn't been updated yet, so the account never heard of that sign-in */
    @Test fun `a removal reaches a sign-in without its id once its device updates`() = runBlocking {
        for ((server, withoutId) in listOf(jellyfin to jellyfin.copy(stableId = null), abs to abs.copy(userId = null))) {
            api.stored.clear()
            val (phone, updatedLater) = Device() to Device()
            phone.signIn(server)
            phone.sync()
            phone.remove(server.url)
            phone.sync()

            updatedLater.servers.saveServer(withoutId)
            for (device in listOf(updatedLater, phone)) device.sync()
            for (device in listOf(phone, updatedLater)) assertTrue(device.saved().isEmpty() && device.offered().isEmpty())
        }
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
        val anas = phone.signIn(abs.copy(username = "ana", userId = "u-ana"))
        phone.sync()
        tablet.sync()
        tablet.signIn(abs.copy(username = "Bruno", userId = "u-bruno"))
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
        val added = phone.signIn(abs.copy(username = "ana", userId = "u-ana"))
        phone.synced.remove(onPhone)
        phone.synced.remove(added)
        phone.signInToBookPlayer()
        for (device in listOf(phone, tablet)) device.sync()

        assertEquals(listOf(abs.url), tablet.saved())
        assertEquals(listOf("gianni"), phone.offered().map { it.username })
    }

    /** A new phone: the server is added first, then the account it was removed from once */
    @Test fun `a server signed in to while signed out is the account's next`() = runBlocking {
        val (old, new) = Device() to Device(tier = null)
        old.signIn(abs)
        old.remove(abs.url)
        old.sync()

        new.signIn(abs)
        new.signInToBookPlayer()
        for (device in listOf(new, old)) device.sync()
        assertEquals(listOf(abs.url), new.saved())
        assertEquals(listOf("Books"), old.offered().map { it.name })
    }

    /** Signed in to at two addresses, and removed at both, before signing in to BookPlayer */
    @Test fun `a server removed while signed out stays removed`() = runBlocking {
        val phone = Device(tier = null)
        val away = "https://books.example.com"
        phone.signIn(abs)
        phone.signIn(abs.copy(url = away))
        phone.remove(away)
        phone.remove(abs.url)
        assertTrue(phone.offered().isEmpty())

        phone.signInToBookPlayer()
        phone.sync()
        assertTrue(phone.offered().isEmpty() && api.stored.isEmpty())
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
        val withPassword = abs.copy(url = "https://gianni:hunter2@books.example.com")
        phone.signIn(withPassword)
        assertTrue(phone.queued().isEmpty())
        // Removed and added again, the account can't tell that it's back
        phone.remove(withPassword.url)
        phone.signIn(withPassword)
        phone.sync()
        assertEquals(listOf(withPassword.url), phone.saved())
        phone.remove(withPassword.url)
        phone.sync()

        phone.signIn(abs.copy(customHeaders = mapOf("X-Api-Key: hunter2" to "", "X-Api-Key" to "hunter2")))
        assertTrue("hunter2" !in phone.queued().single().payload)
        phone.sync()
        assertEquals(listOf(listOf("X-Api-Key")), api.stored.values.mapNotNull { it.value?.get("headers") })
    }

    // Pinned: iOS has to make the same ones, or each platform lists the other's servers twice
    @Test fun `the key is the hash of the server's identity`() {
        assertEquals("media_server:682e2ba23d115c894a5ad0ae8f5b07152a2cadb1921f28f4e4d673cf4e99a0fb", SyncedMediaServers.keyOf(jellyfin))
        assertEquals(SyncedMediaServers.keyOf(jellyfin), SyncedMediaServers.keyOf(jellyfin.copy(url = "http://10.0.0.2", stableId = "82f33a82")))
        val onAbs = abs.copy(userId = "108A9D33-10a4-47ee-bf33-6a9153913ab5")
        assertEquals("media_server:862f0018e495b02324c23b8ee3bb60af8ec9e9401d6d626c16d2d4731081dc5b", SyncedMediaServers.keyOf(onAbs))
        assertEquals(SyncedMediaServers.keyOf(onAbs), SyncedMediaServers.keyOf(onAbs.copy(url = "https://books.example.com", username = "g")))

        // Saved without its id: by its address and username
        val withoutId = abs.copy(userId = null)
        assertEquals("media_server:91b71192ebb720661a9316ad40fb4c2ed7de12391191adc6b632e30f9fde6f4d", SyncedMediaServers.keyOf(withoutId))
        val same = withoutId.copy(id = 3, url = "HTTP://192.168.1.10:13378/", username = "Gianni ", name = "Other")
        assertEquals(SyncedMediaServers.keyOf(withoutId), SyncedMediaServers.keyOf(same))
        assertNotEquals(SyncedMediaServers.keyOf(withoutId), SyncedMediaServers.keyOf(withoutId.copy(username = "ana")))
        assertNotEquals(SyncedMediaServers.keyOf(withoutId), SyncedMediaServers.keyOf(withoutId.copy(type = ExternalServiceType.JELLYFIN)))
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
