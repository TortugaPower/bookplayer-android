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
        suspend fun names(): List<String> = servers.allServers.first().map { it.name }

        /** As Connection Details does */
        suspend fun rename(from: String, to: String) =
            synced.rename(servers.updateServer(servers.allServers.first().single { it.name == from }.id) { it.copy(name = to) }!!)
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

    private val home = "http://192.168.1.10:13378"
    private val new = "https://books.example.com"

    /** Both kinds of server, on two devices signed in to one at home */
    private suspend fun forBothAtHome(steps: suspend (Device, Device, suspend (Device, String) -> Unit) -> Unit) {
        for (server in listOf(jellyfin, abs)) {
            api.stored.clear()
            val (phone, tablet) = Device() to Device()
            phone.signIn(server.copy(url = home))
            for (device in listOf(phone, tablet)) device.sync()
            tablet.signIn(server.copy(url = home))
            tablet.sync()
            steps(phone, tablet) { device, url -> device.signIn(server.copy(url = url)) }
        }
    }

    /** Where a device ends up: signed in, or offered to sign in */
    private suspend fun assertServers(device: Device, signedIn: List<String>, offered: List<String>) =
        assertEquals(signedIn to offered, device.saved() to device.offered().map { it.url })

    /** At home and outside: each address is there for every device, and works or not wherever that one is */
    @Test fun `a second address is listed beside the first`() = runBlocking {
        forBothAtHome { phone, tablet, signIn ->
            signIn(phone, new)
            for (device in listOf(phone, tablet)) device.sync()
            assertServers(phone, signedIn = listOf(home, new), offered = emptyList())
            assertServers(tablet, signedIn = listOf(home), offered = listOf(new))

            // One of them goes, the other stays
            assertTrue(phone.removesEverywhere(new))
            phone.remove(new)
            for (device in listOf(phone, tablet)) device.sync()
            assertServers(phone, signedIn = listOf(home), offered = emptyList())
            assertServers(tablet, signedIn = listOf(home), offered = emptyList())
        }
    }

    /** The server moved. The other device follows, whichever came first and whether it was opened in between */
    @Test fun `removing an address and adding another reaches the other device`() = runBlocking {
        for (removedFirst in listOf(true, false)) for (openedInBetween in listOf(true, false)) forBothAtHome { phone, tablet, signIn ->
            suspend fun remove() {
                assertTrue(phone.removesEverywhere(home))
                phone.remove(home)
            }
            if (removedFirst) remove() else signIn(phone, new)
            if (openedInBetween) for (device in listOf(phone, tablet)) device.sync()
            if (removedFirst) signIn(phone, new) else remove()
            for (device in listOf(phone, tablet)) device.sync()

            assertServers(phone, signedIn = listOf(new), offered = emptyList())
            assertServers(tablet, signedIn = emptyList(), offered = listOf(new))
        }
    }

    /** The dead address, cleared away on the device that didn't move with the server */
    @Test fun `removing an address leaves the other devices theirs`() = runBlocking {
        forBothAtHome { phone, tablet, signIn ->
            signIn(phone, new)
            for (device in listOf(phone, tablet)) device.sync()
            tablet.remove(home)
            for (device in listOf(tablet, phone)) device.sync()
            assertServers(phone, signedIn = listOf(new), offered = emptyList())
            assertServers(tablet, signedIn = emptyList(), offered = listOf(new))
        }
    }

    /** One Jellyfin sign-in works at both of a server's addresses: ended with the first, the other would ask for the password */
    @Test fun `a sign-in two addresses share ends with the last of them`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        for (url in listOf(home, new)) {
            phone.signIn(jellyfin.copy(url = url))
            tablet.signIn(jellyfin.copy(url = url, token = "its own"))
        }
        for (device in devices) device.sync()

        phone.remove(home)
        for (device in devices) device.sync()
        for (device in devices) assertEquals(listOf(new) to emptyList<String?>(), device.saved() to device.ended)

        phone.remove(new)
        for (device in devices) device.sync()
        for (device in devices) assertTrue(device.saved().isEmpty())
        assertEquals(listOf(listOf<String?>("s3cret-token"), listOf<String?>("its own")), devices.map { it.ended })
    }

    /** Set up again at its address, a server has new ids for its users: the old sign-in stays beside the new one */
    @Test fun `removing the sign-in to a server set up again keeps the new one`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        val old = phone.signIn(abs.copy(userId = "u-1"))
        phone.signIn(abs.copy(userId = "u-2"))
        for (device in devices) device.sync()
        tablet.signIn(abs.copy(userId = "u-2"))

        assertTrue(!phone.synced.removesEverywhere.first()(old))
        phone.synced.remove(old)
        for (device in devices) device.sync()
        assertEquals(List(2) { listOf(abs.url) }, devices.map { it.saved() })

        assertTrue(phone.removesEverywhere(abs.url))
        phone.remove(abs.url)
        for (device in devices) device.sync()
        for (device in devices) assertServers(device, signedIn = emptyList(), offered = emptyList())
    }

    /** One server at two addresses has one name, and one user: only then is the address shown */
    @Test fun `the address is shown when two read the same`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        val (atHome, outside) = jellyfin.copy(url = home) to jellyfin.copy(url = new)
        suspend fun addresses(device: Device) = device.synced.addressOf.first().let { listOf(it(atHome), it(outside)) }
        phone.signIn(atHome)
        phone.signIn(abs.copy(name = "Home", username = "Gianni"))
        assertNull(phone.synced.addressOf.first()(atHome))

        // As Quick Connect spells it
        tablet.signIn(outside.copy(username = "gianni"))
        for (device in listOf(tablet, phone, tablet)) device.sync()
        for (device in devices) assertEquals(listOf(home, new), addresses(device))

        phone.synced.remove(phone.offered().single())
        assertNull(phone.synced.addressOf.first()(atHome))
    }

    @Test fun `a server keeps the name it was given`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        val onPhone = phone.signIn(abs)
        for (device in devices) device.sync()
        phone.synced.rename(onPhone.copy(name = "Attic"))
        for (device in devices) device.sync()
        assertEquals(listOf("Attic"), tablet.offered().map { it.name })

        tablet.signIn(abs)
        assertEquals("on its own row too, at once", listOf("Attic"), tablet.names())
        tablet.sync()
        assertEquals("Attic", api.stored.values.single().value?.get("name"))
    }

    /** Every screen here reads the row's name */
    @Test fun `a server signed in to on both devices is renamed on both`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        val servers = listOf(jellyfin, jellyfin.copy(url = "https://outside.example.com"), abs)
        val onPhone = servers.map { phone.signIn(it) }
        servers.forEach { tablet.signIn(it) }
        for (device in devices) device.sync()

        phone.synced.rename(onPhone[1].copy(name = "Outside"))
        for (device in devices) device.sync()
        assertEquals("only that address", listOf("Books", "Home", "Outside"), tablet.names().sorted())
        assertTrue("the account told the tablet, not the other way round", tablet.queued().isEmpty())

        // And back
        tablet.rename("Outside", "Tunnel")
        for (device in listOf(tablet, phone)) device.sync()
        assertEquals(listOf("Books", "Home", "Tunnel"), tablet.names().sorted())
        assertEquals("s3cret-token", phone.servers.allServers.first().single { it.name == "Tunnel" }.token)
    }

    /**
     * Jellyfin has a name of its own, in Docker a string of letters and digits. This app could rename a server before the
     * list existed: what it's called here doesn't change when an iPhone tells the account first.
     */
    @Test fun `a server's own name doesn't replace the one given`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        phone.signIn(jellyfin)
        phone.sync()
        tablet.servers.saveServer(jellyfin.copy(name = "Attic"))
        tablet.sync()
        assertEquals(listOf("Attic"), tablet.names())
        phone.sync()
        assertEquals(listOf("Home"), phone.names())

        // Given again, it reaches the others. A sign-in after it keeps it, and the mark
        tablet.rename("Attic", "Cellar")
        tablet.sync()
        phone.sync()
        assertEquals(listOf("Cellar"), phone.names())
        val third = Device()
        third.sync()
        third.signIn(jellyfin.copy(customHeaders = null))
        third.sync()
        assertNull("the sign-in wrote the entry again", api.stored.values.single().value?.get("headers"))
        assertEquals(listOf("Cellar"), third.names())
        assertEquals(true, api.stored.values.single().value?.get("named"))
    }

    /** AudiobookShelf has no name, so its host stands in for one. "NAS" for http://nas is still what somebody typed */
    @Test fun `the host in capitals is a name`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        val nas = abs.copy(name = "nas", url = "http://nas:13378")
        for (device in devices) { device.signIn(nas); device.sync() }

        phone.rename("nas", "NAS")
        for (device in devices) device.sync()
        assertEquals(listOf("NAS"), tablet.names())

        // A name from before the list, on a phone that updates last, doesn't replace it
        val last = Device()
        last.servers.saveServer(nas.copy(name = "Attic"))
        for (device in listOf(last, phone)) device.sync()
        assertEquals(listOf("NAS"), last.names())
        assertEquals(listOf("NAS"), phone.names())
    }

    /** AudiobookShelf's only name is the one given here before the list existed: the account gets it, though it knew the server */
    @Test fun `a name given before the list existed reaches the others when they have none`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        phone.signIn(abs.copy(name = "192.168.1.10"))
        phone.sync()
        tablet.servers.saveServer(abs.copy(name = "Attic"))
        for (device in listOf(tablet, phone)) device.sync()

        assertEquals(listOf("Attic"), tablet.names())
        assertEquals(listOf("Attic"), phone.names())
    }

    @Test fun `a name isn't replaced by an older one`() = runBlocking {
        val phone = Device()
        phone.signIn(abs)
        phone.sync()

        // Given while this device was offline: the pull that comes first still has the old one
        phone.rename("Books", "Cellar")
        phone.pull()
        assertEquals(listOf("Cellar"), phone.names())
    }

    /** Its books carry the id: without it, connecting their server starts at an empty form */
    @Test fun `what another device knows of a server stays`() = runBlocking {
        val (phone, tablet) = Device() to Device()
        phone.signIn(jellyfin)
        for (device in devices) device.sync()
        fun entry() = api.stored.values.single().value!!

        val onTablet = tablet.signIn(jellyfin.copy(stableId = null))
        tablet.sync()
        assertEquals("82F33A82", entry()["stableId"])

        tablet.synced.rename(onTablet.copy(name = "Attic", customHeaders = null))
        tablet.sync()
        assertEquals(listOf("Attic", "82F33A82", listOf("CF-Access-Client-Id", "CF-Access-Client-Secret")), listOf("name", "stableId", "headers").map { entry()[it] })
    }

    /** The usual way to fix a connection: the others hear of both at once */
    @Test fun `removed and added again, the other devices stay signed in, new to the account or back on it`() = runBlocking {
        for (server in listOf(jellyfin, abs)) {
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
        val anas = phone.signIn(abs.copy(username = "ana"))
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
        // Nor over what the account knows of them
        val updatedLater = Device()
        updatedLater.servers.saveServer(abs.copy(name = "Other", customHeaders = mapOf("X-Old" to "1")))
        updatedLater.sync()
        assertTrue(updatedLater.queued().isEmpty())
        assertEquals(listOf("Books" to null), api.stored.values.map { it.value?.get("name") to it.value?.get("headers") })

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
    @Test fun `the key is the hash of the address and username`() {
        assertEquals("media_server:91b71192ebb720661a9316ad40fb4c2ed7de12391191adc6b632e30f9fde6f4d", SyncedMediaServers.keyOf(abs))
        assertEquals("media_server:215347edabb7d297c5180a13b39ff2c98f9396d565fc592a65d837c0beda29f5", SyncedMediaServers.keyOf(jellyfin))
        val same = abs.copy(id = 3, url = "HTTP://192.168.1.10:13378/", username = "Gianni ", name = "Other", userId = "another")
        assertEquals(SyncedMediaServers.keyOf(abs), SyncedMediaServers.keyOf(same))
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
