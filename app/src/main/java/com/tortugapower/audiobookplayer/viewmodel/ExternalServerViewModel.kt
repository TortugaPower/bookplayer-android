package com.tortugapower.audiobookplayer.viewmodel

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tortugapower.audiobookplayer.BookPlayerApplication
import com.tortugapower.audiobookplayer.R
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.logic.ExternalServiceUtils
import com.tortugapower.audiobookplayer.logic.preferences.SyncedMediaServers
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The media servers for the Media Servers list: the ones signed in to here, and the account's others. Adding and
 * re-authenticating servers lives in [ConnectionFlowViewModel] (persistence through `ExternalServerSaver`); this only
 * lists, renames and removes.
 */
class ExternalServerViewModel(
    private val repository: ExternalServerRepository,
    private val syncedServers: SyncedMediaServers,
) : ViewModel() {
    val servers: StateFlow<List<ExternalServerEntity>> = repository.allServers.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    /** The account's servers this device isn't signed in to: another one was, and only the password is missing */
    val offered: StateFlow<List<ExternalServerEntity>> =
        syncedServers.offered.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** A server's address, when it takes that to tell it from another one on the list */
    val addressOf: StateFlow<(ExternalServerEntity) -> String?> =
        syncedServers.addressOf.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000)) { null }

    private val everywhere: StateFlow<(ExternalServerEntity) -> Boolean> =
        syncedServers.removesEverywhere.stateIn(viewModelScope, SharingStarted.Eagerly) { false }

    /**
     * What removing [server] does, for the question before it: whether it goes from the account's other devices too, and
     * whether its books stop playing, which they don't from another of its addresses. Null when neither is so.
     */
    @StringRes
    fun removalMessage(server: ExternalServerEntity): Int? {
        val staysAtAnotherAddress = ExternalServiceUtils.otherAddresses(servers.value, server).isNotEmpty()
        return if (everywhere.value(server)) {
            if (staysAtAnotherAddress) R.string.media_servers_remove_message_other_address else R.string.media_servers_remove_message_everywhere
        } else {
            R.string.media_servers_remove_message.takeUnless { staysAtAnotherAddress }
        }
    }

    /**
     * The one editable field of a saved connection: its display name. Everything else (address, account,
     * headers) changes only through the connection flow, which re-validates against the server.
     */
    fun renameServer(server: ExternalServerEntity, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed == server.name) return
        viewModelScope.launch {
            repository.updateServer(server.id) { it.copy(name = trimmed) }?.let { syncedServers.rename(it) }
        }
    }

    fun removeServer(server: ExternalServerEntity) {
        viewModelScope.launch { syncedServers.remove(server) }
    }
}

class ExternalServerViewModelFactory(private val repository: ExternalServerRepository) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(ExternalServerViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return ExternalServerViewModel(repository, BookPlayerApplication.instance.syncedMediaServers) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
