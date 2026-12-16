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
 * The media-server connections last read from the account's `/v1/user/integrations`, kept on the device so they stay
 * offered after a sign-out, as the library does: they're replaced only when another account signs in.
 */
interface SavedIntegrationStore {
    /**
     * The account they were read for and the connections, or null when none were kept. [confirmed]: the hostIds the
     * account is known to hold, with when that was learned (IntegrationSync removes only those when it lacks them).
     */
    data class Stored(
        val accountId: String,
        val servers: List<SavedIntegration>,
        val confirmed: Map<String, Long>? = emptyMap(),
        /** Saves the account refused, by hostId (Gson leaves it null in a copy kept before it existed) */
        val rejected: Map<String, String>? = emptyMap(),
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
 * since custom header values can be secrets. Unreadable (a restore elsewhere, where the key isn't), it reads as nothing
 * kept, and the next read from the API fills it again.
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
                // Gson skips Kotlin's null checks: a value missing a field is read as nothing kept
                ?.takeIf { stored -> stored.accountId != null && stored.servers != null }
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
            // A full disk or a Keystore failure: the list stays in memory for this run and is read from the API next time
            Log.w(TAG, "Couldn't keep the media servers: ${e.javaClass.simpleName}")
        }
        Unit
    }

    private companion object {
        const val TAG = "SavedIntegrationStore"
        val KEY = stringPreferencesKey("saved")
    }
}
