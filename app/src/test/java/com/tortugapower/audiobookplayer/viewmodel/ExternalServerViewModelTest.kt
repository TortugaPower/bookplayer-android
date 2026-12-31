package com.tortugapower.audiobookplayer.viewmodel

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.R
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.logic.preferences.SyncedMediaServers
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.RoomSyncTaskRepository
import com.tortugapower.audiobookplayer.repository.TokenCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Renaming a saved connection: the name is the only field the details sheet may change, and only to a real one. And the
 * account's other servers, listed apart until they're signed in to.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ExternalServerViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var repository: ExternalServerRepository
    private lateinit var syncedServers: SyncedMediaServers
    private val ended = mutableListOf<Long>()

    private object PlainCipher : TokenCipher {
        override fun encrypt(plaintext: String) = plaintext
        override fun decrypt(stored: String) = stored
    }

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
        repository = ExternalServerRepository(db.externalServerDao(), PlainCipher, dispatcher)
        syncedServers = SyncedMediaServers(
            InMemoryPreferencesStore(), repository, RoomSyncTaskRepository(db.syncTaskDao()), ProAccount, endSession = { ended += it.id }
        )
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
        db.close()
    }

    private suspend fun saved(): ExternalServerEntity {
        val id = repository.saveServer(
            ExternalServerEntity(
                name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://abs.example.com",
                username = "gianni", token = "tok", userId = "u1", selectedLibraryId = "lib-1",
                customHeaders = mapOf("CF-Access-Client-Id" to "abc"),
            )
        )
        return repository.getServerById(id)!!
    }

    @Test fun `rename persists the trimmed name and nothing else`() = runTest(dispatcher) {
        val server = saved()
        val vm = ExternalServerViewModel(repository, syncedServers)

        vm.renameServer(server, "  Living room  ")
        advanceUntilIdle()

        val updated = repository.getServerById(server.id)!!
        assertEquals("Living room", updated.name)
        assertEquals(server.copy(name = "Living room"), updated)
    }

    @Test fun `a blank or unchanged name is a no-op`() = runTest(dispatcher) {
        val server = saved()
        val vm = ExternalServerViewModel(repository, syncedServers)

        vm.renameServer(server, "   ")
        vm.renameServer(server, "Home")
        advanceUntilIdle()

        assertEquals(server, repository.getServerById(server.id))
    }

    /** Its books only stop playing when no other row of the same server and user is left */
    @Test fun `the question before a removal says what stops`() = runTest(dispatcher) {
        fun row(url: String, userId: String?, type: ExternalServiceType = ExternalServiceType.JELLYFIN) = ExternalServerEntity(
            name = "Home", type = type, url = url, username = "gianni", token = "t", userId = userId, stableId = "guid".takeIf { type == ExternalServiceType.JELLYFIN },
        )
        val vm = ExternalServerViewModel(repository, syncedServers)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.servers.collect {} }
        suspend fun asked(vararg rows: ExternalServerEntity): Int? {
            repository.allServers.first().forEach { repository.deleteServer(it) }
            val first = rows.map { it.copy(id = repository.saveServer(it)) }.first()
            advanceUntilIdle()
            return vm.removalMessage(first)
        }
        val home = row("http://192.168.1.10:8096", "u1")
        val abs = row("http://192.168.1.10:13378", "u1", ExternalServiceType.AUDIOBOOKSHELF)

        val stops = R.string.media_servers_remove_message_everywhere
        assertEquals(stops, asked(home))
        assertEquals("another user's", stops, asked(home, row("https://jf.example.com", "u2")))
        assertEquals("another server's", stops, asked(abs, row("https://abs.example.com", "u2", ExternalServiceType.AUDIOBOOKSHELF)))
        val playsOn = R.string.media_servers_remove_message_other_address
        assertEquals(playsOn, asked(home, row("https://jf.example.com", "u1")))
        assertEquals(playsOn, asked(abs, row("https://abs.example.com", "u1", ExternalServiceType.AUDIOBOOKSHELF)))

        // The address is here twice, so it only goes from this phone
        val oldSignIn = home.copy(userId = "before-the-server-was-set-up-again")
        assertEquals(R.string.media_servers_remove_message, asked(home, oldSignIn))
        assertEquals("nothing to say", null, asked(home, oldSignIn, row("https://jf.example.com", "u1")))
    }

    @Test fun `the account's other servers are listed apart, and leave with the ones removed here`() = runTest(dispatcher) {
        val here = saved()
        syncedServers.put(here)
        syncedServers.put(here.copy(name = "Work", url = "https://work.example.com", userId = "u2"))
        val vm = ExternalServerViewModel(repository, syncedServers)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.offered.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.servers.collect {} }
        advanceUntilIdle()
        assertEquals(listOf("Work" to 0L), vm.offered.value.map { it.name to it.id })
        assertEquals(R.string.media_servers_remove_message_everywhere, vm.removalMessage(here))
        // The server was set up again there, and the sign-in to the old one is still beside the new one
        val again = repository.saveServer(here.copy(id = 0, userId = "new"))
        advanceUntilIdle()
        assertEquals(R.string.media_servers_remove_message, vm.removalMessage(here))
        repository.deleteServer(repository.getServerById(again)!!)
        advanceUntilIdle()

        // Renamed here, and then not here any more: the account has the new name
        vm.renameServer(here, "Cabin")
        advanceUntilIdle()
        repository.deleteServer(here)
        advanceUntilIdle()
        assertEquals(listOf("Cabin", "Work"), vm.offered.value.map { it.name })
        repository.saveServer(here)
        advanceUntilIdle()

        vm.removeServer(vm.offered.value.single())
        advanceUntilIdle()
        assertEquals(emptyList<ExternalServerEntity>(), vm.offered.value)
        assertEquals("nothing here to sign out of", emptyList<Long>(), ended)

        vm.removeServer(here)
        advanceUntilIdle()
        assertEquals("not offered again where it was removed", emptyList<ExternalServerEntity>(), vm.offered.value)
        assertEquals(emptyList<ExternalServerEntity>(), repository.allServers.first())
        assertEquals(listOf(here.id), ended)
    }
}
