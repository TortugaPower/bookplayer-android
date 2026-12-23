package com.tortugapower.audiobookplayer.logic

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.ImageResult
import coil.size.Size
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

/** Covers built with an earlier token get the session's current one; anything else goes through untouched */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MediaServerImageInterceptorTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private class Store(var kept: Map<Long, AbsSession>) : AbsSessionStore {
        override suspend fun read(): Map<Long, AbsSession?> = kept
        override suspend fun write(serverId: Long, session: AbsSession?) {
            kept = if (session == null) kept - serverId else kept + (serverId to session)
        }
    }

    /** What the next interceptor (Coil's fetch) was handed */
    private class Chain(override val request: ImageRequest) : Interceptor.Chain {
        var proceeded: ImageRequest? = null
        override val size: Size = Size.ORIGINAL
        override fun withSize(size: Size) = this
        override fun withRequest(request: ImageRequest) = Chain(request)
        override suspend fun proceed(request: ImageRequest): ImageResult {
            proceeded = request
            return ErrorResult(null, request, IllegalStateException("not fetched in a test"))
        }
    }

    private val current = jwt("usr_1", "current")
    private val earlier = jwt("usr_1", "earlier")

    @Before fun setUp() {
        val session = AbsSession(SERVER, "usr_1", current, "refresh-1")
        AbsSessions.install(AbsSessions(Store(mapOf(7L to session)), servers = { null }, refresher = { _, _, _ -> error("no refresh here") }))
    }

    @After fun tearDown() = AbsSessions.install(null)

    private fun request(url: String, auth: String?) = ImageRequest.Builder(context).data(url).apply {
        auth?.let { setHeader("Authorization", it) }
        setHeader("CF-Access-Client-Id", "cf")
    }.build()

    private fun intercept(request: ImageRequest) = Chain(request).also { runBlocking { MediaServerImageInterceptor().intercept(it) } }.proceeded!!

    @Test fun `a cover with an earlier token gets the current one and keeps its other headers`() {
        val sent = intercept(request("${SERVER}api/items/li_1/cover", "Bearer $earlier"))

        assertEquals("Bearer $current", sent.headers["Authorization"])
        assertEquals("cf", sent.headers["CF-Access-Client-Id"])
    }

    @Test fun `a cover without a token, another server's or a current one goes through as is`() {
        val unsigned = request("${SERVER}api/items/li_1/cover", null)
        assertSame(unsigned, intercept(unsigned))
        assertNull(intercept(unsigned).headers["Authorization"])

        val elsewhere = request("https://other.example.com/api/items/li_1/cover", "Bearer $earlier")
        assertSame(elsewhere, intercept(elsewhere))

        val fresh = request("${SERVER}api/items/li_1/cover", "Bearer $current")
        assertSame(fresh, intercept(fresh))
    }

    private companion object {
        const val SERVER = "https://abs.example.com/"

        fun b64(json: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())

        /** An ABS access token good for another hour (the signature isn't checked) */
        fun jwt(userId: String, nonce: String) =
            "${b64("""{"alg":"HS256"}""")}.${b64("""{"userId":"$userId","exp":${System.currentTimeMillis() / 1000 + 3600},"n":"$nonce"}""")}.sig"
    }
}
