package com.tortugapower.audiobookplayer.logic.preferences

import com.tortugapower.audiobookplayer.logic.SyncTaskFactory
import com.tortugapower.audiobookplayer.logic.TaskAccessPolicy
import com.tortugapower.audiobookplayer.repository.AccountRepository
import com.tortugapower.audiobookplayer.repository.SyncTaskRepository

/** Changes a synced preference: stored, recorded in [changes] and, for a subscribed account, queued for the server. */
class SyncedPreferenceWriter(
    private val store: PreferencesStore,
    private val syncTaskRepository: SyncTaskRepository,
    private val accountRepository: AccountRepository,
    private val changes: PreferenceChanges = PreferenceChanges(store),
) {
    suspend fun set(key: String, value: String) {
        store.setString(key, value)
        // Recorded for any account: a FREE one's change goes up after an upgrade's pull, unless the server's is newer
        val changedAt = changes.mark(key)
        if (TaskAccessPolicy.canAccessSyncService(accountRepository.getAccount()?.tier)) {
            SyncTaskFactory.createUploadPreferenceTask(syncTaskRepository, key, value, changedAt)
        }
    }
}
