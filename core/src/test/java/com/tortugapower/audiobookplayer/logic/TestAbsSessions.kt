package com.tortugapower.audiobookplayer.logic

import com.tortugapower.audiobookplayer.network.services.AbsRefresh
import kotlinx.coroutines.runBlocking

/**
 * Installs process sessions for a test: [serverId]'s session at [serverUrl] holds [accessToken], and a refresh answers
 * [answer]. Returns the refresh tokens sent, in order. Uninstall with `AbsSessions.install(null)`.
 */
internal fun installTestSessions(
    serverId: Long,
    serverUrl: String,
    accessToken: String,
    answer: AbsRefresh,
): MutableList<String> {
    val refreshes = mutableListOf<String>()
    val store = object : AbsSessionStore {
        var kept: Map<Long, AbsSession> = emptyMap()
        override suspend fun read(): Map<Long, AbsSession?> = kept
        override suspend fun write(serverId: Long, session: AbsSession?) {
            kept = if (session == null) kept - serverId else kept + (serverId to session)
        }
    }
    val sessions = AbsSessions(store, servers = { null }, refresher = { _, refreshToken, _ ->
        refreshes += refreshToken
        answer
    })
    runBlocking { sessions.signedIn(serverId, serverUrl, "usr_1", accessToken, "refresh-1") }
    AbsSessions.install(sessions)
    return refreshes
}

/** A JWT for the test user that's good for another hour */
internal fun goodJwt(nonce: String) = AbsSessionsTest.jwt("usr_1", System.currentTimeMillis() / 1000 + 3600, nonce)
