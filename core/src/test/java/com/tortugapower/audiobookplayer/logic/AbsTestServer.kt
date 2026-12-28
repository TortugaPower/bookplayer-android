package com.tortugapower.audiobookplayer.logic

import com.tortugapower.audiobookplayer.repository.TokenCipher
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import java.util.Base64
import java.util.concurrent.TimeUnit

/** The Keystore isn't available on the JVM */
object PlainCipher : TokenCipher {
    override fun encrypt(plaintext: String) = plaintext
    override fun decrypt(stored: String) = stored
}

/** An AudiobookShelf access token, issued and expiring this long from now. [name] tells tokens apart. */
fun jwt(name: String, expiresInMinutes: Long, issuedMinutesAgo: Long = 0): String {
    val now = System.currentTimeMillis() / 1000
    val payload = """{"userId":"$name","iat":${now - issuedMinutesAgo * 60},"exp":${now + expiresInMinutes * 60}}"""
    val encoder = Base64.getUrlEncoder().withoutPadding()
    return listOf("{}", payload, "signature").joinToString(".") { encoder.encodeToString(it.toByteArray()) }
}

/**
 * An AudiobookShelf 3.0.0: anything but the current access token gets 401, and `/auth/refresh` trades the current
 * refresh token for a new pair, once.
 */
class AbsTestServer(var accessToken: String, var refreshToken: String) : Dispatcher() {
    val requests = mutableListOf<RecordedRequest>()
    val refreshes get() = seen("/auth/refresh")

    /** What a refresh does instead of answering with a new pair */
    var refreshStatus = 200
    var refreshDelayMs = 0L
    var onRefresh: () -> Unit = {}

    /** Tokens the server still takes although they were replaced: an access token is good until it expires */
    val alsoGood = mutableSetOf<String>()
    var answer: (RecordedRequest) -> MockResponse = { MockResponse().setBody("ok") }

    fun seen(path: String) = synchronized(requests) { requests.filter { it.path == path } }

    override fun dispatch(request: RecordedRequest): MockResponse {
        synchronized(requests) { requests += request }
        return when (request.path) {
            "/auth/refresh" -> refresh(request)
            "/logout" -> MockResponse()
            else -> {
                val token = request.getHeader("Authorization")?.removePrefix("Bearer ")
                if (token == accessToken || token in alsoGood) answer(request) else MockResponse().setResponseCode(401)
            }
        }
    }

    private fun refresh(request: RecordedRequest): MockResponse {
        if (refreshStatus != 200) return MockResponse().setResponseCode(refreshStatus)
        val sent = request.getHeader("x-refresh-token")
        synchronized(this) {
            if (sent != refreshToken) return MockResponse().setResponseCode(401)
            accessToken = jwt("renewed-${refreshes.size}", expiresInMinutes = 60)
            refreshToken = "$sent+"
        }
        onRefresh()
        return MockResponse()
            .addHeader("Set-Cookie", "refresh_token=$refreshToken; Path=/; HttpOnly")
            .setBody("""{"user":{"id":"u1","username":"gianni","accessToken":"$accessToken","refreshToken":"$refreshToken"}}""")
            .setHeadersDelay(refreshDelayMs, TimeUnit.MILLISECONDS)
    }
}
