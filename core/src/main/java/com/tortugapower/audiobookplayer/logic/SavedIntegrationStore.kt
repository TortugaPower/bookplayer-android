package com.tortugapower.audiobookplayer.logic

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.tortugapower.audiobookplayer.repository.KeystoreTokenCipher
import com.tortugapower.audiobookplayer.repository.TokenCipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * What media-server sync (IntegrationSync) keeps across launches: whose it is, the hosts the account was seen to list,
 * and the account the one-time send of this device's servers ran for.
 */
interface SavedIntegrationStore {
    /** Gson leaves a field null when a kept copy lacks it */
    data class Stored(
        val accountId: String?,
        val confirmed: List<String>? = emptyList(),
        val initialSentFor: String? = null,
    )

    suspend fun read(): Stored?

    /** Keeps [stored], or forgets what was kept when null */
    suspend fun write(stored: Stored?)

    /** Keeps nothing: tests and any target without the feature */
    object None : SavedIntegrationStore {
        override suspend fun read(): Stored? = null
        override suspend fun write(stored: Stored?) = Unit
    }
}

private val Context.savedIntegrationsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "saved_integrations",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Its own file, out of backups. The whole value is encrypted with the Keystore key the media-server credentials use,
 * since it names the user's servers. Unreadable (a restore elsewhere, where the key isn't), it reads as nothing kept:
 * no host confirmed, and the one-time send runs again.
 */
class DataStoreSavedIntegrationStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val cipher: TokenCipher,
) : SavedIntegrationStore {
    constructor(context: Context) : this(context.applicationContext.savedIntegrationsDataStore, KeystoreTokenCipher)

    private val gson = Gson()

    // The Keystore and the parse stay off the caller's thread, which can be the main one (a screen collecting the list)
    override suspend fun read(): SavedIntegrationStore.Stored? = withContext(Dispatchers.IO) { readSealed() }

    private suspend fun readSealed(): SavedIntegrationStore.Stored? {
        val sealed = dataStore.data
            .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
            .first()[KEY] ?: return null
        val json = cipher.decrypt(sealed).takeIf { it.isNotEmpty() } ?: return null
        return try {
            gson.fromJson(json, SavedIntegrationStore.Stored::class.java)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't read the kept media servers: ${e.javaClass.simpleName}")
            null
        }
    }

    override suspend fun write(stored: SavedIntegrationStore.Stored?): Unit = withContext(Dispatchers.IO) {
        try {
            dataStore.edit { prefs ->
                if (stored == null) prefs.remove(KEY) else prefs[KEY] = cipher.encrypt(gson.toJson(stored))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // A full disk or a Keystore failure: what's in memory holds for this run
            Log.w(TAG, "Couldn't keep the media servers: ${e.javaClass.simpleName}")
        }
        Unit
    }

    private companion object {
        const val TAG = "SavedIntegrationStore"
        val KEY = stringPreferencesKey("saved")
    }
}
