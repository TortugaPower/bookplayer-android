package com.tortugapower.audiobookplayer.viewmodel

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.R
import com.tortugapower.audiobookplayer.core.R as CoreR
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.logic.ExternalServiceUtils
import com.tortugapower.audiobookplayer.logic.JellyfinQuickConnect
import com.tortugapower.audiobookplayer.logic.SavedIntegration
import com.tortugapower.audiobookplayer.logic.ServerAddress
import com.tortugapower.audiobookplayer.network.AlternativeSignIn
import com.tortugapower.audiobookplayer.network.ConnectionError
import com.tortugapower.audiobookplayer.network.ConnectionResult
import com.tortugapower.audiobookplayer.network.ExternalLibraryInfo
import com.tortugapower.audiobookplayer.network.ExternalService
import com.tortugapower.audiobookplayer.network.LibraryResult
import com.tortugapower.audiobookplayer.network.PendingServer
import com.tortugapower.audiobookplayer.network.ProbeResult
import com.tortugapower.audiobookplayer.network.QuickConnectCapable
import com.tortugapower.audiobookplayer.network.SsoCapable
import com.tortugapower.audiobookplayer.network.SsoResult
import com.tortugapower.audiobookplayer.network.WebAuthResult
import com.tortugapower.audiobookplayer.network.WebAuthenticator
import com.tortugapower.audiobookplayer.network.ServerCapabilities
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.repository.TokenCipher
import com.tortugapower.audiobookplayer.ui.UiText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The flow's decisions, driven end to end against a fake server and a real in-memory Room: what
 * Connect lands on, what a failed Connect leaves behind, that credentials only go to the probed
 * address, that sign-in persists and ends the flow, and that re-auth prefills and updates in place.
 * Mirrors the iOS connection view-model tests (routing matrix, reauth, cancel clears the path).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ConnectionFlowViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var repository: ExternalServerRepository
    private lateinit var service: FakeService
    private val revoked = mutableListOf<ExternalServerEntity>()
    /** The connections whose save on the BookPlayer API was queued (IntegrationSync.onServerSaved) */
    private val savedToApi = mutableListOf<ExternalServerEntity>()
    /** The connections whose removal from the BookPlayer API was queued (IntegrationSync.onServerRemoved) */
    private val removedFromApi = mutableListOf<ExternalServerEntity>()

    private object PlainCipher : TokenCipher {
        override fun encrypt(plaintext: String) = plaintext
        override fun decrypt(stored: String) = stored
    }

    /** A media server that answers whatever the test loaded into it; records what sign-in was asked. */
    private class FakeService : ExternalService, QuickConnectCapable, SsoCapable {
        var probeResult: ProbeResult = ProbeResult.Found(pending())
        var connectResult: ConnectionResult = ConnectionResult.Success(token = "tok", name = "Home", stableId = "srv-1", userId = "u1")
        var probeGate: CompletableDeferred<Unit>? = null
        val connectCalls = mutableListOf<Triple<String, String?, String?>>()

        /** Quick Connect: the poller's transport, and the exchange the approved secret runs through. */
        val quickConnectTransport = FakeTransport()
        var quickConnectResult: ConnectionResult = ConnectionResult.Success(token = "qc-tok", name = "Home", stableId = "srv-1", userId = "u1", userName = "hana")
        var quickConnectGate: CompletableDeferred<Unit>? = null
        val quickConnectSecrets = mutableListOf<String>()

        override fun quickConnect(url: String, headers: Map<String, String>?) = JellyfinQuickConnect(quickConnectTransport, pollIntervalMs = 5_000, maxPolls = 3)

        /** SSO: what the handshake returns, and what it was asked for. */
        var ssoResult: SsoResult = SsoResult.Success(ConnectionResult.Success(token = "sso-tok", name = "Home", stableId = "srv-1", userId = "u1", userName = "gianni"))
        val ssoCalls = mutableListOf<Pair<String, Boolean>>()

        override suspend fun signInWithSso(url: String, headers: Map<String, String>?, webAuth: WebAuthenticator, ephemeral: Boolean): SsoResult {
            ssoCalls += url to ephemeral
            return ssoResult
        }

        override suspend fun signInWithQuickConnect(url: String, secret: String, headers: Map<String, String>?): ConnectionResult {
            quickConnectSecrets += secret
            quickConnectGate?.await()
            return quickConnectResult
        }

        val probeCalls = mutableListOf<String>()

        val probeHeaders = mutableListOf<Map<String, String>?>()
        val connectHeaders = mutableListOf<Map<String, String>?>()

        override suspend fun probe(url: String, headers: Map<String, String>?): ProbeResult {
            probeCalls += url
            probeHeaders += headers
            probeGate?.await()
            return probeResult
        }

        override suspend fun connect(url: String, username: String?, password: String?, headers: Map<String, String>?): ConnectionResult {
            connectCalls += Triple(url, username, password)
            connectHeaders += headers
            return connectResult
        }

        override suspend fun getLibraries(url: String, token: String, headers: Map<String, String>?): List<ExternalLibraryInfo> = error("unused")
        override suspend fun getLibrary(url: String, token: String, startIndex: Int, limit: Int, headers: Map<String, String>?, libraryId: String?): LibraryResult = error("unused")
        override suspend fun getFileExtensions(url: String, token: String, ids: List<String>, headers: Map<String, String>?): Map<String, String> = error("unused")
        override suspend fun getStreamUrl(url: String, token: String, item: LibraryItemEntity): String = error("unused")
        override suspend fun getThumbnailUrl(url: String, token: String, item: LibraryItemEntity): String? = error("unused")
        override suspend fun revokeToken(url: String, token: String, headers: Map<String, String>?) = Unit

        companion object {
            fun pending(
                url: String = "https://abs.example.com",
                capabilities: ServerCapabilities = ServerCapabilities(),
            ) = PendingServer(url = url, serverName = "Home", stableId = null, capabilities = capabilities)
        }
    }

    private class FakeTransport : JellyfinQuickConnect.Transport {
        var ticket: JellyfinQuickConnect.Ticket? = JellyfinQuickConnect.Ticket("s3cr3t", "7H2K9Q")
        var approvedAfterPolls = Int.MAX_VALUE
        var polls = 0
        override suspend fun initiate() = ticket
        override suspend fun isAuthorized(secret: String): Boolean { polls++; return polls > approvedAfterPolls }
    }

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        // Everything stays on the test scheduler: Room's executors run inline and the repository's
        // decryption hop uses the test dispatcher, so advanceUntilIdle() really means "done".
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
        repository = ExternalServerRepository(db.externalServerDao(), PlainCipher, dispatcher)
        service = FakeService()
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
        db.close()
    }

    private fun viewModel(
        type: ExternalServiceType = ExternalServiceType.AUDIOBOOKSHELF,
        mode: ConnectionFlowMode = ConnectionFlowMode.AddServer,
        ssoAvailable: Boolean = false,
    ) = ConnectionFlowViewModel(
        type = type,
        mode = mode,
        repository = repository,
        service = service,
        ssoAvailableOnDevice = { ssoAvailable },
        revokeStaleToken = { revoked += it },
        onServerSaved = { savedToApi += it },
        onServerRemoved = { removedFromApi += it },
    )

    /** A Jellyfin view model that has already probed a Quick-Connect-enabled server and landed on the method screen. */
    private fun TestScope.jellyfinOnMethodScreen(): Pair<ConnectionFlowViewModel, MutableList<ConnectionFlowEvent>> {
        service.probeResult = ProbeResult.Found(FakeService.pending(url = "http://jf.example.com:8096", capabilities = ServerCapabilities(quickConnectEnabled = true)))
        val vm = viewModel(type = ExternalServiceType.JELLYFIN)
        val events = eventsOf(vm)
        vm.onHostChanged("http://jf.example.com:8096")
        vm.connect()
        advanceUntilIdle()
        assertEquals(listOf<ConnectionFlowEvent>(ConnectionFlowEvent.NavigateTo(ConnectionFlowStep.METHOD)), events)
        assertEquals(AlternativeSignIn.QuickConnect, vm.uiState.value.alternativeSignIn)
        return vm to events
    }

    /** Collects the one-shot events on the test's background scope. */
    private fun TestScope.eventsOf(viewModel: ConnectionFlowViewModel): MutableList<ConnectionFlowEvent> {
        val events = mutableListOf<ConnectionFlowEvent>()
        // Eager collector, per the coroutines-test recipe for observing flows from a test.
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.events.collect { events += it } }
        return events
    }

    private fun ConnectionFlowViewModel.typeAddress(host: String = "abs.example.com") {
        onSchemeChanged(ServerAddress.Scheme.HTTPS)
        onHostChanged(host)
    }

    private fun errorResId(vm: ConnectionFlowViewModel): Int? = (vm.uiState.value.error as? UiText.StringResource)?.resId

    // MARK: - Routing

    @Test fun `a password-only server routes straight to the password screen`() = runTest(dispatcher) {
        val vm = viewModel()
        val events = eventsOf(vm)
        vm.typeAddress()

        vm.connect()
        advanceUntilIdle()

        assertEquals(listOf<ConnectionFlowEvent>(ConnectionFlowEvent.NavigateTo(ConnectionFlowStep.PASSWORD)), events)
        assertNotNull(vm.uiState.value.pending)
        assertNull(vm.uiState.value.alternativeSignIn)
        assertFalse(vm.uiState.value.isLoading)
        assertNull(vm.uiState.value.error)
    }

    @Test fun `a jellyfin server with quick connect routes to the method screen with password still offered`() = runTest(dispatcher) {
        val (vm, _) = jellyfinOnMethodScreen()
        assertTrue(vm.uiState.value.supportsPassword)
        assertNull(vm.uiState.value.quickConnectStatus)
    }

    /** The dead-end config: SSO-only over plaintext. Connect fails with the reason, and no screen is pushed. */
    @Test fun `an sso-only server over http blocks connect on the address screen`() = runTest(dispatcher) {
        service.probeResult = ProbeResult.Found(FakeService.pending(url = "http://abs.example.com", capabilities = ServerCapabilities(supportsPassword = false, supportsOidc = true)))
        val vm = viewModel(ssoAvailable = true)
        val events = eventsOf(vm)
        vm.onHostChanged("http://abs.example.com")

        vm.connect()
        advanceUntilIdle()

        assertTrue(events.isEmpty())
        assertNull(vm.uiState.value.pending)
        assertEquals(CoreR.string.media_servers_error_sso_requires_https, errorResId(vm))
    }

    @Test fun `an sso-only server without auth tab names the browser requirement`() = runTest(dispatcher) {
        service.probeResult = ProbeResult.Found(FakeService.pending(capabilities = ServerCapabilities(supportsPassword = false, supportsOidc = true)))
        val vm = viewModel(ssoAvailable = false)
        vm.typeAddress()

        vm.connect()
        advanceUntilIdle()

        assertEquals(CoreR.string.media_servers_error_sso_requires_chrome, errorResId(vm))
        assertNull(vm.uiState.value.pending)
    }

    @Test fun `a failed probe surfaces its error and pushes nothing`() = runTest(dispatcher) {
        service.probeResult = ProbeResult.Failure(ConnectionError.UnexpectedResponse(404))
        val vm = viewModel()
        val events = eventsOf(vm)
        vm.typeAddress()

        vm.connect()
        advanceUntilIdle()

        assertTrue(events.isEmpty())
        assertNull(vm.uiState.value.pending)
        assertEquals(CoreR.string.media_servers_error_unexpected_response_with_code, errorResId(vm))
        assertFalse(vm.uiState.value.isLoading)
    }

    @Test fun `connect is a no-op without an assemblable address`() = runTest(dispatcher) {
        val vm = viewModel()
        val events = eventsOf(vm)
        vm.onHostChanged("http://")
        assertFalse(vm.uiState.value.canConnect)

        vm.connect()
        advanceUntilIdle()

        assertTrue(events.isEmpty())
        assertNull(vm.uiState.value.pending)
    }

    // MARK: - Sign-in

    @Test fun `sign-in goes to the probed address, persists the row and ends the flow`() = runTest(dispatcher) {
        val vm = viewModel()
        val events = eventsOf(vm)
        vm.typeAddress()
        vm.onHeaderAdded()
        vm.onHeaderChanged(vm.uiState.value.headers.single().id, "CF-Access-Client-Id", "abc")
        vm.connect()
        advanceUntilIdle()
        // An edit between Connect and Sign In must not redirect the credentials.
        vm.onHostChanged("evil.example.com")

        vm.onUsernameChanged("gianni")
        vm.onPasswordChanged("pw")
        vm.signIn()
        advanceUntilIdle()

        assertEquals(Triple("https://abs.example.com", "gianni", "pw"), service.connectCalls.single())
        val signedIn = events.filterIsInstance<ConnectionFlowEvent.SignedIn>().single()
        val stored = repository.allServers.first().single()
        assertEquals(stored.id, signedIn.server.id)
        assertEquals("https://abs.example.com", stored.url)
        assertEquals("Home", stored.name)
        assertEquals("tok", stored.token)
        assertEquals("u1", stored.userId)
        assertEquals("srv-1", stored.stableId)
        assertEquals(mapOf("CF-Access-Client-Id" to "abc"), stored.customHeaders)
        assertNull(vm.uiState.value.pending)
        assertEquals("", vm.uiState.value.password)
        assertTrue(revoked.isEmpty())
        // Saved on the BookPlayer API too, through the sync queue
        assertEquals(listOf(stored.id), savedToApi.map { it.id })
    }

    @Test fun `a wrong password keeps the pending server so a retry works`() = runTest(dispatcher) {
        val vm = viewModel()
        val events = eventsOf(vm)
        vm.typeAddress()
        vm.connect()
        advanceUntilIdle()
        vm.onUsernameChanged("gianni")
        vm.onPasswordChanged("wrong")

        service.connectResult = ConnectionError.Unauthorized.toFailure()
        vm.signIn()
        advanceUntilIdle()

        assertEquals(CoreR.string.media_servers_error_unauthorized, errorResId(vm))
        assertNotNull("the validated server is still good for another attempt", vm.uiState.value.pending)
        assertTrue(events.filterIsInstance<ConnectionFlowEvent.SignedIn>().isEmpty())

        service.connectResult = ConnectionResult.Success(token = "tok", name = "Home", userId = "u1")
        vm.onPasswordChanged("right")
        vm.signIn()
        advanceUntilIdle()
        assertEquals(1, events.filterIsInstance<ConnectionFlowEvent.SignedIn>().size)
        assertEquals(2, service.connectCalls.size)
    }

    // MARK: - Re-auth

    @Test fun `re-auth prefills from the saved row and updates it in place at a new address`() = runTest(dispatcher) {
        val id = repository.saveServer(
            ExternalServerEntity(
                name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://old.example.com:8443/abs",
                username = "gianni", token = "stale", userId = "u1", selectedLibraryId = "lib-7",
                customHeaders = mapOf("X-Zed" to "1", "CF-Access-Client-Id" to "abc"),
            )
        )
        val saved = repository.getServerById(id)!!
        val vm = viewModel(mode = ConnectionFlowMode.Reauth(saved))
        val events = eventsOf(vm)

        val state = vm.uiState.value
        assertTrue(state.isReauth)
        assertEquals(ServerAddress.Scheme.HTTPS, state.address.scheme)
        assertEquals("old.example.com/abs", state.hostText)
        assertEquals("8443", state.portText)
        assertEquals("gianni", state.username)
        assertEquals("headers prefill sorted case-insensitively by key", listOf("CF-Access-Client-Id", "X-Zed"), state.headers.map { it.key })

        // The server moved host: the user edits the address before reconnecting.
        vm.onHostChanged("moved.example.com/abs")
        service.probeResult = ProbeResult.Found(FakeService.pending(url = "https://moved.example.com:8443/abs"))
        vm.connect()
        advanceUntilIdle()
        vm.onPasswordChanged("pw")
        service.connectResult = ConnectionResult.Success(token = "fresh", name = "Home", userId = "u1")
        vm.signIn()
        advanceUntilIdle()

        val rows = repository.allServers.first()
        assertEquals("the moved server must update its row, not fork", 1, rows.size)
        assertEquals(id, rows.single().id)
        assertEquals("https://moved.example.com:8443/abs", rows.single().url)
        assertEquals("fresh", rows.single().token)
        assertEquals("lib-7", rows.single().selectedLibraryId)
        assertEquals(listOf("stale"), revoked.map { it.token })
        assertEquals(id, events.filterIsInstance<ConnectionFlowEvent.SignedIn>().single().server.id)
        // The address is ABS's identity: the new host is saved to the account and the old one leaves it
        assertEquals(listOf("https://moved.example.com:8443/abs"), savedToApi.map { it.url })
        assertEquals(listOf("https://old.example.com:8443/abs"), removedFromApi.map { it.url })
    }

    // MARK: - Restore (a connection another device saved)

    @Test fun `a restore prefills the saved server and asks only for the password`() = runTest(dispatcher) {
        val saved = SavedIntegration(
            hostId = "jf-1", type = ExternalServiceType.JELLYFIN, url = "https://jf.example.com:8096",
            username = "reader", headers = mapOf("X-Zed" to "1", "CF-Access-Client-Id" to "abc"),
        )
        val vm = viewModel(type = ExternalServiceType.JELLYFIN, mode = ConnectionFlowMode.Restore(saved))

        val state = vm.uiState.value
        assertFalse(state.isReauth)
        assertEquals(ServerAddress.Scheme.HTTPS, state.address.scheme)
        assertEquals("jf.example.com", state.hostText)
        assertEquals("8096", state.portText)
        assertEquals("reader", state.username)
        assertEquals("", state.password)
        assertEquals(listOf("CF-Access-Client-Id", "X-Zed"), state.headers.map { it.key })
        assertTrue(state.canConnect)
    }

    @Test fun `a restored connection is stored under the hostId its items carry`() = runTest(dispatcher) {
        val saved = SavedIntegration(
            hostId = "jf-1", type = ExternalServiceType.JELLYFIN, url = "https://jf.example.com:8096",
            username = "reader", headers = emptyMap(),
        )
        // A streamed book synced down from another device: its server isn't set up here
        val resource = ExternalResourceEntity(
            providerName = "jellyfin", providerId = "item-1", syncStatus = ExternalResourceEntity.STATUS_STREAM,
            libraryItemUuid = "book", hostId = "jf-1",
        )
        assertNull(ExternalServiceUtils.serverForResource(repository, resource))
        service.probeResult = ProbeResult.Found(FakeService.pending(url = "https://jf.example.com:8096"))
        // The server's info call failed this time: no id reported
        service.connectResult = ConnectionResult.Success(token = "tok", name = "Home", stableId = null, userId = "u1")
        val vm = viewModel(type = ExternalServiceType.JELLYFIN, mode = ConnectionFlowMode.Restore(saved))
        val events = eventsOf(vm)

        vm.connect()
        advanceUntilIdle()
        vm.onPasswordChanged("pw")
        vm.signIn()
        advanceUntilIdle()

        assertEquals(Triple("https://jf.example.com:8096", "reader", "pw"), service.connectCalls.single())
        val stored = repository.allServers.first().single()
        assertEquals(stored.id, events.filterIsInstance<ConnectionFlowEvent.SignedIn>().single().server.id)
        assertEquals("jf-1", ExternalServiceUtils.stableHostId(stored))
        assertEquals(stored.id, ExternalServiceUtils.serverForResource(repository, resource)?.id)
        assertEquals(listOf(stored.id), savedToApi.map { it.id })
    }

    @Test fun `a restore connects to the saved address by itself and lands on the sign-in step`() = runTest(dispatcher) {
        val saved = SavedIntegration("jf-1", ExternalServiceType.JELLYFIN, "https://jf.example.com:8096", "reader", emptyMap())
        service.probeResult = ProbeResult.Found(FakeService.pending(url = "https://jf.example.com:8096"))
        val vm = viewModel(type = ExternalServiceType.JELLYFIN, mode = ConnectionFlowMode.Restore(saved))
        val events = eventsOf(vm)
        assertTrue("the sheet shows it connecting, not the address form", vm.uiState.value.isRestoreConnecting)

        vm.startRestore()
        advanceUntilIdle()
        vm.startRestore()
        advanceUntilIdle()

        assertEquals(listOf<ConnectionFlowEvent>(ConnectionFlowEvent.NavigateTo(ConnectionFlowStep.PASSWORD)), events)
        assertFalse(vm.uiState.value.isRestoreConnecting)
        assertEquals("reader", vm.uiState.value.username)
    }

    @Test fun `a restore that can't reach the saved address shows the form with the error`() = runTest(dispatcher) {
        val saved = SavedIntegration("jf-1", ExternalServiceType.JELLYFIN, "https://jf.example.com:8096", "reader", emptyMap())
        service.probeResult = ProbeResult.Failure(ConnectionError.UnexpectedResponse(404))
        val vm = viewModel(type = ExternalServiceType.JELLYFIN, mode = ConnectionFlowMode.Restore(saved))
        val events = eventsOf(vm)

        vm.startRestore()
        advanceUntilIdle()

        assertTrue(events.isEmpty())
        assertFalse(vm.uiState.value.isRestoreConnecting)
        assertEquals(CoreR.string.media_servers_error_unexpected_response_with_code, errorResId(vm))
        assertEquals("jf.example.com", vm.uiState.value.hostText)
    }

    // The account keeps header names only: their values are asked for with the password, before connecting

    private val savedWithHeader = SavedIntegration(
        "jf-1", ExternalServiceType.JELLYFIN, "https://jf.example.com:8096", "reader",
        mapOf("CF-Access-Client-Id" to "", "X-Synced" to "kept"),
    )

    private fun ConnectionFlowViewModel.fillHeader(name: String, value: String) {
        val row = uiState.value.headers.single { it.key == name }
        onHeaderChanged(row.id, row.key, value)
    }

    @Test fun `a restore with headers asks for their values before connecting`() = runTest(dispatcher) {
        val vm = viewModel(type = ExternalServiceType.JELLYFIN, mode = ConnectionFlowMode.Restore(savedWithHeader))

        val state = vm.uiState.value
        assertTrue(state.isRestoreCredentials)
        assertFalse("it can't reach the server without them", state.isRestoreConnecting)
        // A value the account kept (an iOS one set to sync) isn't asked for
        assertEquals(setOf("CF-Access-Client-Id"), state.headersToAsk)
        assertFalse(state.canRestoreSignIn)
        vm.startRestore()
        advanceUntilIdle()
        assertTrue(service.probeCalls.isEmpty())

        vm.fillHeader("CF-Access-Client-Id", "id-1")
        assertTrue("the password isn't required", vm.uiState.value.canRestoreSignIn)
    }

    @Test fun `the header values and the password connect and sign in at once`() = runTest(dispatcher) {
        service.probeResult = ProbeResult.Found(FakeService.pending(url = "https://jf.example.com:8096"))
        val vm = viewModel(type = ExternalServiceType.JELLYFIN, mode = ConnectionFlowMode.Restore(savedWithHeader))
        val events = eventsOf(vm)

        vm.fillHeader("CF-Access-Client-Id", "id-1")
        vm.onPasswordChanged("pw")
        vm.restoreSignIn()
        advanceUntilIdle()

        val headers = mapOf("CF-Access-Client-Id" to "id-1", "X-Synced" to "kept")
        assertEquals(listOf<Map<String, String>?>(headers), service.probeHeaders)
        assertEquals(Triple("https://jf.example.com:8096", "reader", "pw"), service.connectCalls.single())
        assertEquals(listOf<Map<String, String>?>(headers), service.connectHeaders)
        assertEquals(headers, repository.allServers.first().single().customHeaders)
        assertEquals(1, events.filterIsInstance<ConnectionFlowEvent.SignedIn>().size)
    }

    @Test fun `without a password, the header values connect and the flow goes on from the server's step`() = runTest(dispatcher) {
        service.probeResult = ProbeResult.Found(FakeService.pending(url = "https://jf.example.com:8096"))
        val vm = viewModel(type = ExternalServiceType.JELLYFIN, mode = ConnectionFlowMode.Restore(savedWithHeader))
        val events = eventsOf(vm)

        vm.fillHeader("CF-Access-Client-Id", "id-1")
        vm.restoreSignIn()
        advanceUntilIdle()

        assertEquals(listOf<ConnectionFlowEvent>(ConnectionFlowEvent.NavigateTo(ConnectionFlowStep.PASSWORD)), events)
        assertFalse(vm.uiState.value.isRestoreCredentials)
        assertTrue(service.connectCalls.isEmpty())
    }

    @Test fun `a wrong password stays on the header values screen, and an unreachable server shows the address form`() = runTest(dispatcher) {
        service.probeResult = ProbeResult.Found(FakeService.pending(url = "https://jf.example.com:8096"))
        service.connectResult = ConnectionResult.Failure("Invalid username or password")
        val vm = viewModel(type = ExternalServiceType.JELLYFIN, mode = ConnectionFlowMode.Restore(savedWithHeader))
        vm.fillHeader("CF-Access-Client-Id", "id-1")
        vm.onPasswordChanged("wrong")
        vm.restoreSignIn()
        advanceUntilIdle()

        assertTrue(vm.uiState.value.isRestoreCredentials)
        assertNotNull(vm.uiState.value.error)
        assertTrue(repository.allServers.first().isEmpty())

        vm.clearError()
        service.probeResult = ProbeResult.Failure(ConnectionError.UnexpectedResponse(404))
        vm.restoreSignIn()
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isRestoreCredentials)
        assertEquals(CoreR.string.media_servers_error_unexpected_response_with_code, errorResId(vm))
    }

    @Test fun `only a restore connects by itself`() = runTest(dispatcher) {
        val vm = viewModel()
        vm.typeAddress()

        assertFalse(vm.uiState.value.isRestoreConnecting)
        vm.startRestore()
        advanceUntilIdle()

        assertTrue(service.probeCalls.isEmpty())
    }

    // MARK: - Address field behavior

    @Test fun `a pasted URL redistributes across the fields`() = runTest(dispatcher) {
        val vm = viewModel()

        vm.onHostChanged("http://100.81.227.12:13378/abs")

        val state = vm.uiState.value
        assertEquals(ServerAddress.Scheme.HTTP, state.address.scheme)
        assertEquals("100.81.227.12/abs", state.hostText)
        assertEquals("13378", state.portText)
        assertEquals("http://100.81.227.12:13378/abs", state.url)
    }

    @Test fun `a scheme-less host with a port peels the port into its own field`() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onHostChanged("jf.example.com:8096")
        assertEquals("jf.example.com", vm.uiState.value.hostText)
        assertEquals("8096", vm.uiState.value.portText)
        assertEquals("https://jf.example.com:8096", vm.uiState.value.url)
    }

    /** What the user types is never rewritten under the cursor; the model normalizes on its own. */
    @Test fun `typing is shown verbatim while the model normalizes`() = runTest(dispatcher) {
        val vm = viewModel()

        vm.onHostChanged("media.example.com/")
        assertEquals("media.example.com/", vm.uiState.value.hostText)
        assertEquals("https://media.example.com", vm.uiState.value.url)

        vm.onHostChanged("host:")
        assertEquals("host:", vm.uiState.value.hostText)
        assertFalse(vm.uiState.value.canConnect)

        vm.onHostChanged("host")
        vm.onPortChanged("80a96")
        assertEquals("only digits reach the port field", "8096", vm.uiState.value.portText)
        assertEquals(8096, vm.uiState.value.address.port)
        vm.onPortChanged("")
        assertNull(vm.uiState.value.address.port)
        assertEquals("https://host", vm.uiState.value.url)
    }

    @Test fun `headers are trimmed, blanks dropped and Authorization refused`() = runTest(dispatcher) {
        val vm = viewModel()
        repeat(4) { vm.onHeaderAdded() }
        val ids = vm.uiState.value.headers.map { it.id }
        vm.onHeaderChanged(ids[0], " CF-Access-Client-Id ", " abc ")
        vm.onHeaderChanged(ids[1], "", "orphan value")
        vm.onHeaderChanged(ids[2], "Authorization", "Bearer evil")
        vm.onHeaderChanged(ids[3], "X-Dup", "first")
        vm.onHeaderAdded()
        vm.onHeaderChanged(vm.uiState.value.headers.last().id, "X-Dup", "second")

        assertEquals(mapOf("CF-Access-Client-Id" to "abc", "X-Dup" to "second"), vm.headersMap())

        vm.onHeaderRemoved(ids[0])
        assertEquals(mapOf("X-Dup" to "second"), vm.headersMap())
    }

    // MARK: - SSO

    private val fakeWebAuth = object : WebAuthenticator {
        override suspend fun authenticate(url: String, callbackScheme: String, ephemeral: Boolean): WebAuthResult = WebAuthResult.Callback("audiobookshelf://oauth?code=c&state=s")
    }

    /** An ABS view model that has probed an SSO-capable server on an Auth-Tab-capable device and landed on the method screen. */
    private fun TestScope.absOnMethodScreen(buttonText: String? = "Login with Pocket ID"): Pair<ConnectionFlowViewModel, MutableList<ConnectionFlowEvent>> {
        service.probeResult = ProbeResult.Found(FakeService.pending(capabilities = ServerCapabilities(supportsPassword = true, supportsOidc = true, oidcButtonText = buttonText)))
        val vm = viewModel(ssoAvailable = true)
        vm.attachWebAuthenticator(fakeWebAuth)
        val events = eventsOf(vm)
        vm.typeAddress()
        vm.connect()
        advanceUntilIdle()
        assertEquals(listOf<ConnectionFlowEvent>(ConnectionFlowEvent.NavigateTo(ConnectionFlowStep.METHOD)), events)
        assertEquals(AlternativeSignIn.Oidc(buttonText), vm.uiState.value.alternativeSignIn)
        return vm to events
    }

    @Test fun `an sso server routes to the method screen only when auth tab is available`() = runTest(dispatcher) {
        absOnMethodScreen()

        service.probeResult = ProbeResult.Found(FakeService.pending(capabilities = ServerCapabilities(supportsOidc = true)))
        val without = viewModel(ssoAvailable = false)
        val events = eventsOf(without)
        without.typeAddress()
        without.connect()
        advanceUntilIdle()
        assertEquals(listOf<ConnectionFlowEvent>(ConnectionFlowEvent.NavigateTo(ConnectionFlowStep.PASSWORD)), events)
        assertNull(without.uiState.value.alternativeSignIn)
    }

    @Test fun `sso sign-in persists the response's identity and ends the flow`() = runTest(dispatcher) {
        val (vm, events) = absOnMethodScreen()

        vm.startAlternativeSignIn()
        advanceUntilIdle()

        assertEquals(listOf("https://abs.example.com" to false), service.ssoCalls)
        val stored = repository.allServers.first().single()
        assertEquals("gianni", stored.username)
        assertEquals("sso-tok", stored.token)
        assertEquals("u1", stored.userId)
        assertEquals("srv-1", stored.stableId)
        assertEquals("Home", stored.name)
        assertEquals(stored.id, events.filterIsInstance<ConnectionFlowEvent.SignedIn>().single().server.id)
        assertFalse(vm.uiState.value.isLoading)
    }

    @Test fun `sso asks for an ephemeral browser when the server already has a connection`() = runTest(dispatcher) {
        repository.saveServer(ExternalServerEntity(name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://ABS.example.com:443/", username = "first", userId = "u0", token = "t0"))
        val (vm, _) = absOnMethodScreen()

        vm.startAlternativeSignIn()
        advanceUntilIdle()

        assertEquals(listOf("https://abs.example.com" to true), service.ssoCalls)
        assertEquals("a different account is a second row, not a replacement", 2, repository.allServers.first().size)
    }

    @Test fun `a cancelled sso is silent and keeps the pending server`() = runTest(dispatcher) {
        val (vm, events) = absOnMethodScreen()
        service.ssoResult = SsoResult.Cancelled

        vm.startAlternativeSignIn()
        advanceUntilIdle()

        assertNull(vm.uiState.value.error)
        assertNotNull(vm.uiState.value.pending)
        assertTrue(events.filterIsInstance<ConnectionFlowEvent.SignedIn>().isEmpty())
        assertTrue(repository.allServers.first().isEmpty())
    }

    @Test fun `a failed sso shows the reason and keeps the pending server`() = runTest(dispatcher) {
        val (vm, _) = absOnMethodScreen()
        service.ssoResult = SsoResult.Failure(ConnectionError.SsoNoAuthorizationCode("https://abs.example.com/auth/openid/mobile-redirect").toFailure())

        vm.startAlternativeSignIn()
        advanceUntilIdle()

        assertEquals(CoreR.string.media_servers_error_sso_no_code, errorResId(vm))
        assertNotNull(vm.uiState.value.pending)
        assertTrue(repository.allServers.first().isEmpty())
    }

    @Test fun `sso is a no-op without a web authenticator attached`() = runTest(dispatcher) {
        val (vm, _) = absOnMethodScreen()
        vm.attachWebAuthenticator(null)

        vm.startAlternativeSignIn()
        advanceUntilIdle()

        assertTrue(service.ssoCalls.isEmpty())
        assertFalse(vm.uiState.value.isLoading)
    }

    // MARK: - Reset between presentations

    /** The view model outlives the sheet, so leaving the flow must forget the form — a reopened Add Server starts empty. */
    @Test fun `reset returns an add-server flow to an empty form`() = runTest(dispatcher) {
        val vm = viewModel()
        vm.onHostChanged("http://abs.example.com:13378/abs")
        vm.onHeaderAdded()
        vm.onHeaderChanged(vm.uiState.value.headers.single().id, "CF-Access-Client-Id", "abc")
        vm.onUsernameChanged("gianni")
        vm.onPasswordChanged("pw")
        vm.connect()
        advanceUntilIdle()
        assertNotNull(vm.uiState.value.pending)

        vm.reset()

        val state = vm.uiState.value
        assertEquals("", state.hostText)
        assertEquals("", state.portText)
        assertEquals(ServerAddress.Scheme.HTTPS, state.address.scheme)
        assertTrue(state.headers.isEmpty())
        assertEquals("", state.username)
        assertEquals("", state.password)
        assertNull(state.pending)
        assertNull(state.route)
        assertNull(state.error)
        assertFalse(state.isLoading)
    }

    /** …while a re-auth flow re-prefills from the saved row it was opened for. */
    @Test fun `reset re-prefills a re-auth flow from the saved row`() = runTest(dispatcher) {
        val saved = ExternalServerEntity(
            id = 7, name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://abs.example.com:8443/abs",
            username = "gianni", token = "stale", customHeaders = mapOf("X-One" to "1"),
        )
        val vm = viewModel(mode = ConnectionFlowMode.Reauth(saved))
        vm.onHostChanged("elsewhere.example.com")
        vm.onUsernameChanged("someone-else")
        vm.onHeaderRemoved(vm.uiState.value.headers.single().id)

        vm.reset()

        val state = vm.uiState.value
        assertEquals("abs.example.com/abs", state.hostText)
        assertEquals("8443", state.portText)
        assertEquals("gianni", state.username)
        assertEquals(listOf("X-One"), state.headers.map { it.key })
        assertTrue(state.isReauth)
    }

    // MARK: - Cancellation

    @Test fun `cancel stops an in-flight connect and leaves nothing behind`() = runTest(dispatcher) {
        service.probeGate = CompletableDeferred()
        val vm = viewModel()
        val events = eventsOf(vm)
        vm.typeAddress()

        vm.connect()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.isLoading)

        vm.cancel()
        service.probeGate!!.complete(Unit)
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isLoading)
        assertTrue(events.isEmpty())
        assertNull(vm.uiState.value.pending)
    }

    // MARK: - Quick Connect

    @Test fun `quick connect signs in with the approved secret and ends the flow with the server's username`() = runTest(dispatcher) {
        val (vm, events) = jellyfinOnMethodScreen()
        service.quickConnectTransport.approvedAfterPolls = 1

        vm.startAlternativeSignIn()
        runCurrent()
        assertEquals(QuickConnectStatus.AwaitingCode("7H2K9Q"), vm.uiState.value.quickConnectStatus)
        assertEquals(1, service.quickConnectTransport.polls)

        advanceTimeBy(5_001)
        runCurrent()
        advanceUntilIdle()

        assertEquals(listOf("s3cr3t"), service.quickConnectSecrets)
        val signedIn = events.filterIsInstance<ConnectionFlowEvent.SignedIn>().single()
        val stored = repository.allServers.first().single()
        assertEquals(stored.id, signedIn.server.id)
        assertEquals("quick connect never asked for a username; the auth response supplies it", "hana", stored.username)
        assertEquals("qc-tok", stored.token)
        assertEquals("u1", stored.userId)
        assertEquals("http://jf.example.com:8096", stored.url)
        assertNull(vm.uiState.value.quickConnectStatus)
        assertNull(vm.uiState.value.pending)
    }

    @Test fun `quick connect failures map to copy and keep the pending server`() = runTest(dispatcher) {
        val (vm, events) = jellyfinOnMethodScreen()
        service.quickConnectTransport.ticket = null

        vm.startAlternativeSignIn()
        advanceUntilIdle()

        val failed = vm.uiState.value.quickConnectStatus as QuickConnectStatus.Failed
        assertEquals(R.string.media_servers_quick_connect_error_no_code, (failed.message as UiText.StringResource).resId)
        assertNotNull("the user can retry or fall back to the password without re-probing", vm.uiState.value.pending)
        assertTrue(events.filterIsInstance<ConnectionFlowEvent.SignedIn>().isEmpty())

        // OK dismisses the failure, and the flow can start again.
        vm.cancelQuickConnect()
        assertNull(vm.uiState.value.quickConnectStatus)
        service.quickConnectTransport.ticket = JellyfinQuickConnect.Ticket("s3cr3t", "7H2K9Q")
        vm.startAlternativeSignIn()
        runCurrent()
        assertEquals(QuickConnectStatus.AwaitingCode("7H2K9Q"), vm.uiState.value.quickConnectStatus)
    }

    @Test fun `quick connect times out with its own copy`() = runTest(dispatcher) {
        val (vm, _) = jellyfinOnMethodScreen()
        vm.startAlternativeSignIn()
        advanceUntilIdle()
        val failed = vm.uiState.value.quickConnectStatus as QuickConnectStatus.Failed
        assertEquals(R.string.media_servers_quick_connect_error_timeout, (failed.message as UiText.StringResource).resId)
    }

    @Test fun `a failed exchange shows the sign-in error inside the sheet`() = runTest(dispatcher) {
        val (vm, events) = jellyfinOnMethodScreen()
        service.quickConnectTransport.approvedAfterPolls = 0
        service.quickConnectResult = ConnectionError.Unauthorized.toFailure()

        vm.startAlternativeSignIn()
        advanceUntilIdle()

        val failed = vm.uiState.value.quickConnectStatus as QuickConnectStatus.Failed
        assertEquals(CoreR.string.media_servers_error_unauthorized, (failed.message as UiText.StringResource).resId)
        assertTrue(events.filterIsInstance<ConnectionFlowEvent.SignedIn>().isEmpty())
        assertTrue(repository.allServers.first().isEmpty())
    }

    @Test fun `cancelling quick connect while polling stops the poller`() = runTest(dispatcher) {
        val (vm, events) = jellyfinOnMethodScreen()
        vm.startAlternativeSignIn()
        runCurrent()
        val pollsAtCancel = service.quickConnectTransport.polls

        vm.cancelQuickConnect()
        advanceTimeBy(60_000)
        runCurrent()

        assertNull(vm.uiState.value.quickConnectStatus)
        assertEquals("no poll may land after cancel", pollsAtCancel, service.quickConnectTransport.polls)
        assertEquals(1, events.size)
    }

    @Test fun `cancelling during the exchange persists nothing`() = runTest(dispatcher) {
        val (vm, events) = jellyfinOnMethodScreen()
        service.quickConnectTransport.approvedAfterPolls = 0
        service.quickConnectGate = CompletableDeferred()

        vm.startAlternativeSignIn()
        runCurrent()
        assertEquals(QuickConnectStatus.Authenticating, vm.uiState.value.quickConnectStatus)

        vm.cancelQuickConnect()
        service.quickConnectGate!!.complete(Unit)
        advanceUntilIdle()

        assertNull(vm.uiState.value.quickConnectStatus)
        assertTrue(events.filterIsInstance<ConnectionFlowEvent.SignedIn>().isEmpty())
        assertTrue(repository.allServers.first().isEmpty())
    }

    @Test fun `dismissing the flow tears quick connect down too`() = runTest(dispatcher) {
        val (vm, _) = jellyfinOnMethodScreen()
        vm.startAlternativeSignIn()
        runCurrent()
        val pollsAtCancel = service.quickConnectTransport.polls

        vm.cancel()
        advanceTimeBy(60_000)
        runCurrent()

        assertNull(vm.uiState.value.quickConnectStatus)
        assertEquals(pollsAtCancel, service.quickConnectTransport.polls)
    }

    @Test fun `starting quick connect twice does not start a second poller`() = runTest(dispatcher) {
        val (vm, _) = jellyfinOnMethodScreen()
        vm.startAlternativeSignIn()
        vm.startAlternativeSignIn()
        runCurrent()
        assertEquals(1, service.quickConnectTransport.polls)
    }

    // MARK: - Header strikethrough rule

    private fun header(id: Long, key: String, value: String) = HeaderEntry(id = id, key = key, value = value)

    @Test fun `a header row is dropped for an empty key or value`() {
        val dropped = ConnectionFlowViewModel.droppedHeaderIds(listOf(header(1, "", "v"), header(2, "  ", "v"), header(3, "X-A", ""), header(4, "X-B", "1")))
        assertEquals(setOf(1L, 2L, 3L), dropped)
    }

    @Test fun `authorization and illegal names or values are dropped`() {
        val dropped = ConnectionFlowViewModel.droppedHeaderIds(
            listOf(header(1, "authorization", "Bearer x"), header(2, "Имя", "1"), header(3, "X-A", "bad\u0001value"), header(4, "X-Ok", "fine"))
        )
        assertEquals(setOf(1L, 2L, 3L), dropped)
    }

    @Test fun `later duplicates win, earlier ones are struck`() {
        val dropped = ConnectionFlowViewModel.droppedHeaderIds(listOf(header(1, "X-A", "1"), header(2, "X-B", "2"), header(3, " X-A ", "3")))
        assertEquals("the first X-A is shadowed by the trimmed later one", setOf(1L), dropped)
    }

    @Test fun `the rule matches what headersMap sends`() {
        val vm = viewModel()
        vm.onHeaderAdded(); vm.onHeaderAdded(); vm.onHeaderAdded()
        val ids = vm.uiState.value.headers.map { it.id }
        vm.onHeaderChanged(ids[0], "X-A", "old")
        vm.onHeaderChanged(ids[1], "Authorization", "nope")
        vm.onHeaderChanged(ids[2], "X-A", "new")

        assertEquals(setOf(ids[0], ids[1]), vm.uiState.value.droppedHeaderIds)
        assertEquals(mapOf("X-A" to "new"), vm.headersMap())
    }
}
