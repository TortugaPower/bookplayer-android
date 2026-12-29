package com.tortugapower.audiobookplayer.viewmodel

import com.tortugapower.audiobookplayer.database.entities.AccountEntity
import com.tortugapower.audiobookplayer.database.entities.AccountTier
import com.tortugapower.audiobookplayer.logic.preferences.PreferencesStore
import com.tortugapower.audiobookplayer.repository.AccountRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** The synced preferences on the test's own thread: DataStore's writes would land after `advanceUntilIdle()`. */
class InMemoryPreferencesStore : PreferencesStore {
    private val state = MutableStateFlow(emptyMap<String, String>())

    override suspend fun getString(key: String): String? = state.value[key]
    override suspend fun setString(key: String, value: String) = state.update { it + (key to value) }
    override suspend fun remove(key: String) = state.update { it - key }
    override suspend fun keysWithPrefix(prefix: String) = state.value.keys.filter { it.startsWith(prefix) }.toSet()
    override suspend fun removeWithPrefix(prefix: String) = state.update { all -> all.filterKeys { !it.startsWith(prefix) } }
    override fun observeString(key: String): Flow<String?> = state.map { it[key] }
    override fun observeAll(): Flow<Map<String, String>> = state
}

object ProAccount : AccountRepository {
    private val account = AccountEntity(id = "u", email = "e", apiToken = "t", tier = AccountTier.PRO)
    override fun getAccountFlow(): Flow<AccountEntity?> = flowOf(account)
    override suspend fun getAccount(): AccountEntity = account
    override suspend fun saveAccount(account: AccountEntity) = Unit
    override suspend fun deleteAccount() = Unit
}
