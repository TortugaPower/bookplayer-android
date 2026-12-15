package com.tortugapower.audiobookplayer.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tortugapower.audiobookplayer.BookPlayerApplication
import com.tortugapower.audiobookplayer.R
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.logic.ConnectionRouting
import com.tortugapower.audiobookplayer.logic.ExternalServerSaver
import com.tortugapower.audiobookplayer.logic.ExternalServiceUtils
import com.tortugapower.audiobookplayer.logic.JellyfinQuickConnect
import com.tortugapower.audiobookplayer.logic.SavedIntegration
import com.tortugapower.audiobookplayer.logic.ServerAddress
import com.tortugapower.audiobookplayer.network.AlternativeSignIn
import com.tortugapower.audiobookplayer.network.ConnectionError
import com.tortugapower.audiobookplayer.network.ConnectionResult
import com.tortugapower.audiobookplayer.network.ExternalService
import com.tortugapower.audiobookplayer.network.ExternalServiceFactory
import com.tortugapower.audiobookplayer.network.PendingServer
import com.tortugapower.audiobookplayer.network.ProbeResult
import com.tortugapower.audiobookplayer.network.QuickConnectCapable
import com.tortugapower.audiobookplayer.network.SsoCapable
import com.tortugapower.audiobookplayer.network.SsoResult
import com.tortugapower.audiobookplayer.network.WebAuthenticator
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import com.tortugapower.audiobookplayer.ui.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** How the connection flow was opened. Re-auth arrives prefilled from the saved row and replaces it on success. */
sealed class ConnectionFlowMode {
    data object AddServer : ConnectionFlowMode()
    data class Reauth(val server: ExternalServerEntity) : ConnectionFlowMode()

    /**
     * A streamed item's server, saved on the BookPlayer API by another device (IntegrationSync): the form arrives with
     * its address, account and header names, so only the password (and the header values, which the account doesn't
     * keep) is asked for, and the new connection keeps its hostId.
     */
    data class Restore(val saved: SavedIntegration) : ConnectionFlowMode()
}

/** The pushed screens after the address root. */
enum class ConnectionFlowStep(val route: String) {
    METHOD("method"), PASSWORD("password"), HEADERS("headers")
}

/** One-shot signals the sheet acts on: a push, or the end of the flow. */
sealed class ConnectionFlowEvent {
    data class NavigateTo(val step: ConnectionFlowStep) : ConnectionFlowEvent()
    data class SignedIn(val server: ExternalServerEntity) : ConnectionFlowEvent()
}

/** One editable custom-header row. Keyed by [id] so Compose can track rows as they're added and removed. */
data class HeaderEntry(val id: Long, val key: String = "", val value: String = "")

/**
 * Render state of an in-flight Quick Connect flow — what its sheet shows. Null when none is running.
 * Kept apart from [ConnectionFlowUiState.alternativeSignIn]: that is availability, decided once at
 * Connect; this mutates several times per flow.
 */
sealed class QuickConnectStatus {
    /** Initiate is in flight. Briefly visible while the round-trip completes. */
    data object RetrievingCode : QuickConnectStatus()
    /** The server returned a code and we're polling. The user must enter it on the server's web UI. */
    data class AwaitingCode(val code: String) : QuickConnectStatus()
    /** The user approved; the secret is being exchanged for a token. */
    data object Authenticating : QuickConnectStatus()
    /** The flow ended in a failure; [message] is ready for display. */
    data class Failed(val message: UiText) : QuickConnectStatus()
}

data class ConnectionFlowUiState(
    val type: ExternalServiceType,
    val isReauth: Boolean,
    val address: ServerAddress,
    /**
     * The host field's display text. Mirrors [ServerAddress.hostField] only when a decomposition
     * moved something out of the field (a pasted URL, a peeled port); ordinary typing is shown
     * verbatim so a slash or colon under the cursor is never rewritten mid-keystroke.
     */
    val hostText: String,
    /** The port as typed, so an emptied or half-typed field is representable. */
    val portText: String,
    val headers: List<HeaderEntry>,
    val username: String,
    val password: String,
    /** The validated server, held across Connect → sign-in so credentials only ever go where the probe went. */
    val pending: PendingServer? = null,
    val route: ConnectionRouting.Decision.Route? = null,
    val isLoading: Boolean = false,
    val error: UiText? = null,
    val quickConnectStatus: QuickConnectStatus? = null,
    /**
     * A restore ([ConnectionFlowMode.Restore]) connecting to the saved address by itself: the sheet shows that instead
     * of the address form, and lands on the sign-in step. False once that connect has answered; a failure shows the
     * form with its error, to correct the address.
     */
    val isRestoreConnecting: Boolean = false,
    /**
     * The headers a restore arrived without the value of (the account keeps names only), by name. While
     * [isRestoreCredentials], the sheet asks for them along with the password before connecting: the server can't be
     * reached without them (iOS `SavedServerSignInView`).
     */
    val headersToAsk: Set<String> = emptySet(),
    val isRestoreCredentials: Boolean = false,
) {
    val url: String? get() = address.url
    val canConnect: Boolean get() = url != null && !isLoading
    val canSignIn: Boolean get() = pending != null && username.isNotBlank() && password.isNotEmpty() && !isLoading
    /**
     * The restore's credentials screen can go on once every asked header has its value. The password isn't required:
     * without it (or on a server that offers Quick Connect or SSO), connecting lands on the next step instead.
     */
    val canRestoreSignIn: Boolean
        get() = !isLoading && headers.filter { it.key in headersToAsk }.all { it.value.isNotBlank() }
    val serverName: String get() = pending?.serverName.orEmpty()
    /** The probed address without its scheme — the method screen's title. */
    val displayAddress: String get() = pending?.url?.let { ServerAddress.parse(it)?.displayAddress } ?: address.displayAddress
    val alternativeSignIn: AlternativeSignIn? get() = route?.alternativeSignIn
    val supportsPassword: Boolean get() = route?.supportsPassword ?: true
    /** Header rows that won't be sent — the editor strikes their key through as a hint. */
    val droppedHeaderIds: Set<Long> get() = ConnectionFlowViewModel.droppedHeaderIds(headers)
}

/**
 * Drives the add-server / re-auth flow: address → (method) → password or Quick Connect, mirroring
 * iOS's connection view models. Owns the routing decision (what Connect lands on) so it is plain
 * testable logic, and every in-flight network call and poller so leaving the sheet can cancel it — a
 * dismissed sheet must never persist a connection the user gave up on.
 */
class ConnectionFlowViewModel(
    val type: ExternalServiceType,
    private val mode: ConnectionFlowMode,
    private val repository: ExternalServerRepository,
    private val service: ExternalService = ExternalServiceFactory.getService(type),
    /**
     * Whether this device has a browser that supports Auth Tab (Chrome 137+), the SSO browser leg. A hard
     * requirement: when false, SSO is not offered and an SSO-only server fails Connect with the reason.
     */
    private val ssoAvailableOnDevice: () -> Boolean = { false },
    private val revokeStaleToken: suspend (ExternalServerEntity) -> Unit = { stale ->
        stale.token?.let { ExternalServiceFactory.getService(stale.type).revokeToken(stale.url, it, stale.customHeaders) }
    },
    /** Queues the save of a connection made or signed into again on the BookPlayer API (IntegrationSync.onServerSaved) */
    private val onServerSaved: suspend (ExternalServerEntity) -> Unit = {},
    /** Queues the removal of a connection's old host from the BookPlayer API (IntegrationSync.onServerRemoved) */
    private val onServerRemoved: suspend (ExternalServerEntity) -> Unit = {},
) : ViewModel() {

    private val _uiState = MutableStateFlow(initialState(type, mode))
    val uiState: StateFlow<ConnectionFlowUiState> = _uiState.asStateFlow()

    private val _events = Channel<ConnectionFlowEvent>(Channel.BUFFERED)
    val events: Flow<ConnectionFlowEvent> = _events.receiveAsFlow()

    private var actionJob: Job? = null
    private var nextHeaderId = (_uiState.value.headers.maxOfOrNull { it.id } ?: 0L) + 1

    /** Drives the SSO browser leg. Attached by the sheet that owns the activity-result launcher; null until then. */
    private var webAuthenticator: WebAuthenticator? = null

    fun attachWebAuthenticator(authenticator: WebAuthenticator?) {
        webAuthenticator = authenticator
    }

    /** The active Quick Connect poller, its state subscription, and the final token exchange — all torn down together. */
    private var quickConnect: JellyfinQuickConnect? = null
    private var quickConnectStateJob: Job? = null
    private var quickConnectSignInJob: Job? = null

    // MARK: - Address

    fun onSchemeChanged(scheme: ServerAddress.Scheme) {
        _uiState.update { it.copy(address = it.address.withScheme(scheme)) }
    }

    fun onHostChanged(text: String) {
        _uiState.update { state ->
            val next = state.address.withHostField(text)
            // Echo the model back into the field only when a decomposition moved something OUT of it:
            // a pasted full URL (scheme + port redistribute), or a `host:port` whose port was peeled off.
            // Anything else (a trailing slash, a bare colon, brackets) stays exactly as typed.
            val decomposed = text.contains("://") && next.url != null
            val portPeeled = !text.contains("://") && next.port != state.address.port
            val hostText = if (decomposed || portPeeled) next.hostField else text
            state.copy(
                address = next,
                hostText = hostText,
                portText = if (decomposed || portPeeled) next.port?.toString().orEmpty() else state.portText,
            )
        }
    }

    fun onPortChanged(text: String) {
        val digits = text.filter { it.isDigit() }
        _uiState.update { it.copy(portText = digits, address = it.address.withPort(digits.toIntOrNull())) }
    }

    // MARK: - Headers

    fun onHeaderAdded() {
        val entry = HeaderEntry(id = nextHeaderId++)
        _uiState.update { it.copy(headers = it.headers + entry) }
    }

    fun onHeaderChanged(id: Long, key: String, value: String) {
        _uiState.update { state ->
            state.copy(headers = state.headers.map { if (it.id == id) it.copy(key = key, value = value) else it })
        }
    }

    fun onHeaderRemoved(id: Long) {
        _uiState.update { state -> state.copy(headers = state.headers.filterNot { it.id == id }) }
    }

    /** The headers as they'll be sent: trimmed, blanks dropped, later duplicates win, `Authorization` and illegal names/values dropped. */
    fun headersMap(): Map<String, String>? {
        val trimmed = _uiState.value.headers
            .map { it.key.trim() to it.value.trim() }
            .filter { (k, v) -> k.isNotEmpty() && v.isNotEmpty() }
            .toMap()
        return ExternalServiceUtils.sanitizeCustomHeaders(trimmed)?.takeIf { it.isNotEmpty() }
    }

    // MARK: - Credentials

    fun onUsernameChanged(text: String) = _uiState.update { it.copy(username = text) }
    fun onPasswordChanged(text: String) = _uiState.update { it.copy(password = text) }

    // MARK: - Actions

    /** A restore's own Connect, to the saved address: run once, when the sheet opens. */
    fun startRestore() {
        val state = _uiState.value
        if (!state.isRestoreConnecting || state.isLoading) return
        if (state.address.url == null) {
            _uiState.update { it.copy(isRestoreConnecting = false) }
            return
        }
        connect()
    }

    /** Validates the address and asks the server which sign-in methods it offers, then routes. */
    fun connect() {
        val url = _uiState.value.address.url ?: return
        runAction {
            probeAndRoute(url)
            _uiState.update { it.copy(isRestoreConnecting = false) }
        }
    }

    /**
     * The restore's credentials screen: connects with the header values just typed, then signs in with the password
     * when the server takes one and it was given. Otherwise the flow goes on from the step the server routes to (the
     * password, or its choice of Quick Connect / SSO); an unreachable server shows the address form with the error. A
     * wrong password stays on this screen, to try again.
     */
    fun restoreSignIn() {
        val state = _uiState.value
        if (!state.isRestoreCredentials || !state.canRestoreSignIn) return
        val url = state.address.url ?: run {
            _uiState.update { it.copy(isRestoreCredentials = false) }
            return
        }
        runAction {
            val route = probeAndRoute(url, navigate = false)
            if (route == null) {
                _uiState.update { it.copy(isRestoreCredentials = false) }
                return@runAction
            }
            val current = _uiState.value
            val pending = current.pending
            // Not canSignIn: this action is the one loading
            if (route.step == ConnectionRouting.Step.PASSWORD && pending != null &&
                current.username.isNotBlank() && current.password.isNotEmpty()
            ) {
                passwordSignIn(pending, current)
            } else {
                _uiState.update { it.copy(isRestoreCredentials = false) }
                _events.send(ConnectionFlowEvent.NavigateTo(stepFor(route)))
            }
        }
    }

    private fun stepFor(route: ConnectionRouting.Decision.Route): ConnectionFlowStep =
        if (route.step == ConnectionRouting.Step.METHOD) ConnectionFlowStep.METHOD else ConnectionFlowStep.PASSWORD

    /** Probes [url] and routes: the decision, or null when it failed (the error is set). [navigate]: push its step. */
    private suspend fun probeAndRoute(url: String, navigate: Boolean = true): ConnectionRouting.Decision.Route? {
        when (val result = service.probe(url, headersMap())) {
            is ProbeResult.Failure -> {
                _uiState.update { it.copy(pending = null, route = null, error = result.error.toUiText()) }
                return null
            }
            is ProbeResult.Found -> {
                val isSecure = _uiState.value.address.scheme == ServerAddress.Scheme.HTTPS
                return when (val decision = ConnectionRouting.decide(type, result.server.capabilities, isSecure, ssoAvailableOnDevice())) {
                    is ConnectionRouting.Decision.Blocked -> {
                        _uiState.update { it.copy(pending = null, route = null, error = decision.error.toUiText()) }
                        null
                    }
                    is ConnectionRouting.Decision.Route -> {
                        _uiState.update { it.copy(pending = result.server, route = decision) }
                        if (navigate) _events.send(ConnectionFlowEvent.NavigateTo(stepFor(decision)))
                        decision
                    }
                }
            }
        }
    }

    /** Password sign-in against the probed server; persists and ends the flow on success. */
    fun signIn() {
        val state = _uiState.value
        val pending = state.pending ?: return
        if (!state.canSignIn) return
        runAction { passwordSignIn(pending, state) }
    }

    private suspend fun passwordSignIn(pending: PendingServer, state: ConnectionFlowUiState) {
        when (val result = service.connect(pending.url, state.username, state.password, headersMap())) {
            is ConnectionResult.Failure ->
                // Keep `pending`: the validated server is still good for another attempt.
                _uiState.update { it.copy(error = failureToUiText(result)) }
            is ConnectionResult.Success -> persistAndFinish(
                result = result,
                fallbackName = pending.serverName.ifBlank { state.address.host },
                username = state.username,
                url = pending.url,
                stableId = result.stableId ?: pending.stableId,
            )
        }
    }

    /** From the method screen: the password path is a push, not a modal. */
    fun goToPassword() {
        viewModelScope.launch { _events.send(ConnectionFlowEvent.NavigateTo(ConnectionFlowStep.PASSWORD)) }
    }

    fun goToHeaders() {
        viewModelScope.launch { _events.send(ConnectionFlowEvent.NavigateTo(ConnectionFlowStep.HEADERS)) }
    }

    /** Begins whichever alternative the method screen offers. Quick Connect and SSO present modally — they hand off to an external authority and come back. */
    fun startAlternativeSignIn() {
        when (_uiState.value.alternativeSignIn) {
            AlternativeSignIn.QuickConnect -> startQuickConnect()
            is AlternativeSignIn.Oidc -> startSso()
            null -> Unit
        }
    }

    /** Stops any in-flight connect, sign-in or Quick Connect. Called when the sheet is dismissed so nothing persists afterwards. */
    fun cancel() {
        actionJob?.cancel()
        actionJob = null
        cancelQuickConnect()
        _uiState.update { it.copy(isLoading = false) }
    }

    fun clearError() = _uiState.update { it.copy(error = null) }

    /**
     * Returns the flow to its starting point for the next presentation: Add Server empty, re-auth
     * re-prefilled from the saved row. The view model is keyed to the enclosing nav entry and outlives a
     * single opening of the sheet, so without this a reopened Add Server showed the last typed address
     * and headers. Called when the flow is left (dismissed, or finished) rather than when it is shown, so
     * a configuration change mid-typing keeps the user's input. Also tears down any Quick Connect in flight.
     */
    fun reset() {
        cancel()
        _uiState.value = initialState(type, mode)
    }

    // MARK: - SSO (OpenID Connect)

    /**
     * Runs the SSO handshake against the probed server. The browser leg is a separate activity, so the
     * loading overlay covers the token exchange after the user comes back (iOS shows one for the same
     * reason). Cancelling in the browser is silent; a failure keeps the probed server so the user can
     * retry or fall back to the password.
     */
    private fun startSso() {
        val pending = _uiState.value.pending ?: return
        val capable = service as? SsoCapable ?: return
        val webAuth = webAuthenticator ?: return
        runAction {
            // A fresh browser session when this server already has a connection: otherwise the provider's
            // live SSO cookie signs the *existing* user straight back in, making a second account impossible.
            val urlKey = ExternalServiceUtils.canonicalServerKey(pending.url)
            val ephemeral = repository.allServers.first().any {
                it.type == type && ExternalServiceUtils.canonicalServerKey(it.url) == urlKey
            }
            when (val result = capable.signInWithSso(pending.url, headersMap(), webAuth, ephemeral)) {
                SsoResult.Cancelled -> Unit
                is SsoResult.Failure -> _uiState.update { it.copy(error = failureToUiText(result.failure)) }
                is SsoResult.Success -> persistAndFinish(
                    result = result.result,
                    fallbackName = pending.serverName.ifBlank { _uiState.value.address.host },
                    username = result.result.userName ?: _uiState.value.username,
                    url = pending.url,
                    stableId = result.result.stableId ?: pending.stableId,
                )
            }
        }
    }

    // MARK: - Quick Connect

    /**
     * Starts the Quick Connect flow against the probed server. Idempotent while one is running; the
     * poller runs against the pending server's address, so no credentials exist yet.
     */
    private fun startQuickConnect() {
        if (quickConnect != null) return
        val pending = _uiState.value.pending ?: return
        val capable = service as? QuickConnectCapable ?: return
        val controller = capable.quickConnect(pending.url, headersMap())
        quickConnect = controller
        _uiState.update { it.copy(quickConnectStatus = QuickConnectStatus.RetrievingCode, error = null) }
        quickConnectStateJob = viewModelScope.launch {
            controller.state.collect { handleQuickConnectState(it, pending, capable) }
        }
        controller.start(viewModelScope)
    }

    /**
     * Cancels an in-flight Quick Connect and dismisses any failure status. Safe to call when none is
     * running. Cancels the token exchange too: without that there is a full network round-trip (the
     * `Authenticating` phase, during which the sheet still shows Cancel) that nothing could stop, and
     * it used to persist a connection the user had explicitly backed out of.
     */
    fun cancelQuickConnect() {
        quickConnectSignInJob?.cancel()
        quickConnectSignInJob = null
        teardownQuickConnect()
        _uiState.update { it.copy(quickConnectStatus = null) }
    }

    private fun handleQuickConnectState(state: JellyfinQuickConnect.State, pending: PendingServer, capable: QuickConnectCapable) {
        when (state) {
            // The StateFlow replays its initial Idle to every new subscriber (and stop() publishes one).
            // Mapping it to "no status" would tear the sheet down a hop after presenting it.
            JellyfinQuickConnect.State.Idle -> Unit
            JellyfinQuickConnect.State.RetrievingCode ->
                _uiState.update { it.copy(quickConnectStatus = QuickConnectStatus.RetrievingCode) }
            is JellyfinQuickConnect.State.AwaitingCode ->
                _uiState.update { it.copy(quickConnectStatus = QuickConnectStatus.AwaitingCode(state.code)) }
            is JellyfinQuickConnect.State.Authenticated -> {
                _uiState.update { it.copy(quickConnectStatus = QuickConnectStatus.Authenticating) }
                quickConnectSignInJob = viewModelScope.launch { completeQuickConnect(state.secret, pending, capable) }
            }
            is JellyfinQuickConnect.State.Failed -> {
                _uiState.update { it.copy(quickConnectStatus = QuickConnectStatus.Failed(quickConnectMessage(state.reason))) }
                teardownQuickConnect()
            }
        }
    }

    /** Exchanges the approved secret for a token, then ends the flow exactly like a password sign-in. */
    private suspend fun completeQuickConnect(secret: String, pending: PendingServer, capable: QuickConnectCapable) {
        when (val result = capable.signInWithQuickConnect(pending.url, secret, headersMap())) {
            is ConnectionResult.Failure -> {
                // Keep `pending` so the user can retry or fall back to the password without re-probing.
                _uiState.update { it.copy(quickConnectStatus = QuickConnectStatus.Failed(failureToUiText(result))) }
                teardownQuickConnect()
            }
            is ConnectionResult.Success -> {
                // Drop the sheet before the flow ends, so it never lingers over the hide animation.
                _uiState.update { it.copy(quickConnectStatus = null) }
                teardownQuickConnect()
                persistAndFinish(
                    result = result,
                    fallbackName = pending.serverName.ifBlank { _uiState.value.address.host },
                    // Quick Connect doesn't ask for a username up front; the auth response carries it.
                    username = result.userName ?: _uiState.value.username,
                    url = pending.url,
                    stableId = result.stableId ?: pending.stableId,
                )
            }
        }
    }

    /** Drops the poller and its subscription. Leaves the status alone so callers decide between dismissing and showing a failure. */
    private fun teardownQuickConnect() {
        // stop() unconditionally: releasing the reference is not enough to end a poll, and an
        // unstopped poller keeps hitting the server for its full ~16-minute budget with nobody listening.
        quickConnect?.stop()
        quickConnect = null
        quickConnectStateJob?.cancel()
        quickConnectStateJob = null
    }

    /** User-presentable copy per failure reason. Never the raw payload — the poller keeps that for logs. */
    private fun quickConnectMessage(reason: JellyfinQuickConnect.Failure): UiText = UiText.StringResource(
        when (reason) {
            JellyfinQuickConnect.Failure.TIMEOUT -> R.string.media_servers_quick_connect_error_timeout
            JellyfinQuickConnect.Failure.NO_CODE -> R.string.media_servers_quick_connect_error_no_code
            JellyfinQuickConnect.Failure.OTHER -> R.string.media_servers_quick_connect_error_generic
        }
    )

    // MARK: - Internals

    private fun runAction(block: suspend () -> Unit) {
        actionJob?.cancel()
        _uiState.update { it.copy(isLoading = true, error = null) }
        actionJob = viewModelScope.launch {
            try {
                block()
            } finally {
                _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    private suspend fun persistAndFinish(
        result: ConnectionResult.Success,
        fallbackName: String,
        username: String?,
        url: String,
        stableId: String?,
    ) {
        val saved = ExternalServerSaver.save(
            repository,
            ExternalServerSaver.SignIn(
                type = type,
                name = result.name ?: fallbackName,
                url = url,
                username = username,
                token = result.token,
                headers = headersMap(),
                stableId = stableId,
                userId = result.userId,
                replacingId = (mode as? ConnectionFlowMode.Reauth)?.server?.id,
                restoredHostId = (mode as? ConnectionFlowMode.Restore)?.saved?.hostId,
            )
        )
        // Through the sync queue, so it reaches the API once online; the password never goes with it. The connection
        // is made whatever happens to that.
        try {
            onServerSaved(saved.server)
            // Signed into again at a new address that is the server's identity (ABS, a Jellyfin without an id): the
            // old host leaves the account, on every device, as on iOS; the new one is the saved connection now
            val replaced = (mode as? ConnectionFlowMode.Reauth)?.server
            if (replaced != null &&
                !ExternalServiceUtils.stableHostId(replaced).equals(ExternalServiceUtils.stableHostId(saved.server), ignoreCase = true)
            ) {
                onServerRemoved(replaced)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("ConnectionFlow", "Couldn't queue the connection's save: ${e.javaClass.simpleName}")
        }
        saved.staleTokenToRevoke?.let { stale ->
            // Best-effort and detached from the flow: the sheet is about to close.
            viewModelScope.launch { runCatching { revokeStaleToken(stale) } }
        }
        _uiState.update { it.copy(pending = null, route = null, password = "") }
        _events.send(ConnectionFlowEvent.SignedIn(saved.server))
    }

    private fun ConnectionError.toUiText(): UiText = UiText.StringResource(messageResId, *args.toTypedArray())

    companion object {
        /**
         * The rows [headersMap] drops: an empty key or value, an illegal name/value or `Authorization`
         * (what `sanitizeCustomHeaders` refuses), and any row shadowed by a later duplicate of its key
         * (later duplicates win). Same rule iOS's `CustomHeaderEntry.normalized` drives its strikethrough with.
         */
        fun droppedHeaderIds(headers: List<HeaderEntry>): Set<Long> {
            val dropped = mutableSetOf<Long>()
            val lastWinner = mutableMapOf<String, Long>()
            for (entry in headers) {
                val key = entry.key.trim()
                val value = entry.value.trim()
                if (key.isEmpty() || value.isEmpty() || ExternalServiceUtils.sanitizeCustomHeaders(mapOf(key to value)).isNullOrEmpty()) {
                    dropped += entry.id
                    continue
                }
                lastWinner[key]?.let { dropped += it }
                lastWinner[key] = entry.id
            }
            return dropped
        }

        private fun initialState(type: ExternalServiceType, mode: ConnectionFlowMode): ConnectionFlowUiState {
            val server = (mode as? ConnectionFlowMode.Reauth)?.server
            val saved = (mode as? ConnectionFlowMode.Restore)?.saved
            val prefillUrl = server?.url ?: saved?.url
            val address = prefillUrl?.let { ServerAddress.parse(it) } ?: ServerAddress(ServerAddress.Scheme.HTTPS, "")
            // Prefilled headers sort case-insensitively by key, as the iOS form does.
            val headers = (server?.customHeaders ?: saved?.headers).orEmpty().entries
                .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.key })
                .mapIndexed { index, (key, value) -> HeaderEntry(id = index + 1L, key = key, value = value) }
            // The account keeps header names only (an iOS one may keep a value the user chose to sync)
            val headersToAsk = saved?.headers.orEmpty().filterValues { it.isBlank() }.keys
            return ConnectionFlowUiState(
                type = type,
                isReauth = server != null,
                address = address,
                hostText = address.hostField,
                portText = address.port?.toString().orEmpty(),
                headers = headers,
                username = (server?.username ?: saved?.username).orEmpty(),
                password = "",
                // With headers to ask for, the credentials screen comes first; else it connects by itself
                isRestoreConnecting = saved != null && headersToAsk.isEmpty(),
                headersToAsk = headersToAsk,
                isRestoreCredentials = headersToAsk.isNotEmpty(),
            )
        }
    }
}

private fun failureToUiText(failure: ConnectionResult.Failure): UiText =
    failure.messageResId?.let { UiText.StringResource(it, *(failure.args ?: emptyList()).toTypedArray()) }
        ?: UiText.DynamicString(failure.message)

class ConnectionFlowViewModelFactory(
    private val type: ExternalServiceType,
    private val mode: ConnectionFlowMode,
    private val repository: ExternalServerRepository,
    private val ssoAvailableOnDevice: () -> Boolean = { false },
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(ConnectionFlowViewModel::class.java)) {
            val integrations = BookPlayerApplication.instance.integrationSync
            @Suppress("UNCHECKED_CAST")
            return ConnectionFlowViewModel(
                type, mode, repository,
                ssoAvailableOnDevice = ssoAvailableOnDevice,
                onServerSaved = integrations::onServerSaved,
                onServerRemoved = integrations::onServerRemoved,
            ) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
