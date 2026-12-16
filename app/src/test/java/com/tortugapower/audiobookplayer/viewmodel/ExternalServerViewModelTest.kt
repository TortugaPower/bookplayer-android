package com.tortugapower.audiobookplayer.viewmodel

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.TokenCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import com.tortugapower.audiobookplayer.logic.SavedIntegration
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Renaming a saved connection: the name is the only field the details sheet may change, and only to a real one. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ExternalServerViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var repository: ExternalServerRepository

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
        val vm = ExternalServerViewModel(repository)

        vm.renameServer(server, "  Living room  ")
        advanceUntilIdle()

        val updated = repository.getServerById(server.id)!!
        assertEquals("Living room", updated.name)
        assertEquals(server.copy(name = "Living room"), updated)
    }

    @Test fun `a blank or unchanged name is a no-op`() = runTest(dispatcher) {
        val server = saved()
        val vm = ExternalServerViewModel(repository)

        vm.renameServer(server, "   ")
        vm.renameServer(server, "Home")
        advanceUntilIdle()

        assertEquals(server, repository.getServerById(server.id))
    }

    @Test fun `deleting a server removes it here, then queues its removal from the BookPlayer API`() = runTest(dispatcher) {
        // No token: nothing to revoke on the media server
        val server = saved().copy(token = null).also { repository.updateServer(it) }
        val removed = mutableListOf<Pair<Long, Int>>()
        val vm = ExternalServerViewModel(repository, onServerRemoved = {
            // Called after the local delete, which decides whether another connection still has its hostId
            removed += it.id to repository.allServers.first().size
        })

        vm.deleteServer(server)
        advanceUntilIdle()

        assertEquals(listOf(server.id to 0), removed)
    }

    @Test fun `the servers saved to the account and not connected here are offered, and read again on opening`() = runTest(dispatcher) {
        val here = saved()
        val restorable = SavedIntegration("jf-1", ExternalServiceType.JELLYFIN, "https://jf.example.com", "gianni", emptyMap())
        // The same server as the one connected here, by address
        val connected = SavedIntegration("https://abs.example.com", ExternalServiceType.AUDIOBOOKSHELF, here.url, "gianni", emptyMap())
        var refreshed = 0
        val vm = ExternalServerViewModel(
            repository,
            savedServers = flowOf(listOf(connected, restorable)),
            refreshSaved = { refreshed++ },
        )
        backgroundScope.launch { vm.savedElsewhere.collect {} }
        advanceUntilIdle()

        assertEquals(listOf(restorable), vm.savedElsewhere.value)
        // On Dispatchers.IO
        withTimeout(5_000) { while (refreshed == 0) kotlinx.coroutines.yield() }
    }

    @Test fun `a failure to queue the removal never crashes the delete`() = runTest(dispatcher) {
        val server = saved().copy(token = null).also { repository.updateServer(it) }
        val vm = ExternalServerViewModel(repository, onServerRemoved = { throw android.database.sqlite.SQLiteFullException("disk full") })

        vm.deleteServer(server)
        advanceUntilIdle()

        assertTrue(repository.allServers.first().isEmpty())
    }
}
