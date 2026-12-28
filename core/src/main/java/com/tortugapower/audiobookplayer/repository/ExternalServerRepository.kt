package com.tortugapower.audiobookplayer.repository

import com.tortugapower.audiobookplayer.database.dao.ExternalServerDao
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/**
 * The crypto boundary for external servers: credentials (tokens, custom header values) are
 * Keystore-encrypted before they reach Room and decrypted on the way out, so entities handled
 * above this layer always carry plaintext. Always go through this repository — reading the DAO
 * directly returns ciphertext.
 */
class ExternalServerRepository(
    private val externalServerDao: ExternalServerDao,
    // Same seam as RoomAccountRepository: the real cipher needs a device Keystore, so tests swap it.
    private val cipher: TokenCipher = KeystoreTokenCipher,
    // Where decryption runs; tests inject their scheduler so nothing hops to a real thread pool.
    private val decryptDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val allServers: Flow<List<ExternalServerEntity>> =
        externalServerDao.getAllServers()
            .map { servers -> servers.map { it.decrypted() } }
            // Keep decryption off the collector's (usually Main) thread.
            .flowOn(decryptDispatcher)

    suspend fun getServerById(id: Long): ExternalServerEntity? {
        return externalServerDao.getServerById(id)?.decrypted()
    }

    suspend fun saveServer(server: ExternalServerEntity): Long {
        return externalServerDao.insertServer(server.encrypted())
    }

    /** Replaces the whole row, tokens included: only for a sign-in. Any other edit goes through [updateServer]. */
    suspend fun replaceServer(server: ExternalServerEntity) {
        externalServerDao.updateServer(server.encrypted())
    }

    /**
     * Changes the server as it's saved now, in one transaction: a copy read earlier can hold a token renewed since,
     * and saving it back would lose the new one. Returns the server as saved, or null when it was removed.
     */
    suspend fun updateServer(id: Long, change: (ExternalServerEntity) -> ExternalServerEntity): ExternalServerEntity? =
        externalServerDao.updateServer(id) { change(it.decrypted()).encrypted() }?.decrypted()

    suspend fun deleteServer(server: ExternalServerEntity) {
        // Room deletes by primary key; no credential transform needed.
        externalServerDao.deleteServer(server)
    }

    private fun ExternalServerEntity.encrypted() = copy(
        token = token?.let(cipher::encrypt),
        refreshToken = refreshToken?.let(cipher::encrypt),
        customHeaders = customHeaders?.mapValues { cipher.encrypt(it.value) }
    )

    private fun ExternalServerEntity.decrypted() = copy(
        token = token?.let(cipher::decrypt),
        refreshToken = refreshToken?.let(cipher::decrypt),
        customHeaders = customHeaders?.mapValues { cipher.decrypt(it.value) }
    )
}
