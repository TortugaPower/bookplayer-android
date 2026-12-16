package com.tortugapower.audiobookplayer.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tortugapower.audiobookplayer.BookPlayerApplication
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.logic.IntegrationPayloads
import com.tortugapower.audiobookplayer.logic.SavedIntegration
import com.tortugapower.audiobookplayer.network.ExternalServiceFactory
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The saved media servers for the Media Servers list. Adding and re-authenticating servers lives in
 * [ConnectionFlowViewModel] (persistence through `ExternalServerSaver`); this only lists and deletes. It also lists the
 * servers saved to the user's BookPlayer account that aren't connected here ([savedElsewhere]), to sign in to again.
 */
class ExternalServerViewModel(
    private val repository: ExternalServerRepository,
    /** Queues the removal of a deleted connection from the BookPlayer API (IntegrationSync.onServerRemoved) */
    private val onServerRemoved: suspend (ExternalServerEntity) -> Unit = {},
    /** The servers saved to the account (IntegrationSync.savedServers) */
    savedServers: Flow<List<SavedIntegration>> = flowOf(emptyList()),
    /** Reads them: the list was just opened (IntegrationSync.refreshSaved) */
    refreshSaved: suspend () -> Unit = {},
    /** Removes a server saved to the account and not connected here from the account (IntegrationSync.removeSaved) */
    private val onSavedRemoved: suspend (SavedIntegration) -> Unit = {},
    /** Whether connections go to the account (IntegrationSync.syncActive): a removal then reaches every device */
    syncActive: Flow<Boolean> = flowOf(false),
) : ViewModel() {
    val removalReachesAccount: StateFlow<Boolean> = syncActive.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val servers: StateFlow<List<ExternalServerEntity>> = repository.allServers.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    /** The servers saved to the account that aren't connected here: each asks only for its password */
    val savedElsewhere: StateFlow<List<SavedIntegration>> =
        combine(repository.allServers, savedServers) { local, saved -> IntegrationPayloads.notConnectedHere(saved, local) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                refreshSaved()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The list shows what was read before; the next opening tries again
                android.util.Log.w("ExternalServerViewModel", "Couldn't refresh the saved servers: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * The one editable field of a saved connection: its display name. Everything else (address, account,
     * headers) changes only through the connection flow, which re-validates against the server.
     */
    fun renameServer(server: ExternalServerEntity, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed == server.name) return
        viewModelScope.launch { repository.updateServer(server.copy(name = trimmed)) }
    }

    /** A server saved to the account, not connected here, removed from the account: from every device */
    fun removeSaved(entry: SavedIntegration) {
        viewModelScope.launch {
            // Queued even if Media Servers closes meanwhile, as a delete is
            withContext(NonCancellable) {
                try {
                    onSavedRemoved(entry)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("ExternalServerViewModel", "Couldn't queue the saved server's removal: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    fun deleteServer(server: ExternalServerEntity) {
        viewModelScope.launch {
            // The delete and its queued removal finish together even if Media Servers closes meanwhile: a delete
            // without its removal would leave the server on the account, and a catch-up would offer it back
            withContext(NonCancellable) {
                repository.deleteServer(server)
                // After the local delete, which decides whether another connection here still has its hostId. A
                // failure to queue it (a full disk) leaves the API's copy, which the next catch-up doesn't touch:
                // never a crash.
                try {
                    onServerRemoved(server)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("ExternalServerViewModel", "Couldn't queue the server's removal: ${e.javaClass.simpleName}")
                }
            }
            // Best-effort: revoke the deleted server's session so the token isn't left usable.
            server.token?.let { token ->
                ExternalServiceFactory.getService(server.type).revokeToken(server.url, token, server.customHeaders)
            }
        }
    }
}

class ExternalServerViewModelFactory(private val repository: ExternalServerRepository) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(ExternalServerViewModel::class.java)) {
            val integrations = BookPlayerApplication.instance.integrationSync
            @Suppress("UNCHECKED_CAST")
            return ExternalServerViewModel(
                repository,
                onServerRemoved = integrations::onServerRemoved,
                savedServers = integrations.savedServers,
                // Another device may have saved one since the app was opened
                refreshSaved = integrations::refreshSaved,
                onSavedRemoved = integrations::removeSaved,
                syncActive = integrations.syncActive,
            ) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
