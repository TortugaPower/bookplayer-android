package com.tortugapower.audiobookplayer.service

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import com.tortugapower.audiobookplayer.network.SessionRefreshFailedException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The player's HTTP source against a fake media server: its headers, and one more try after a 401 */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class AuthorizedHttpDataSourceTest {

    private val server = MockWebServer()
    private val asked = mutableListOf<Map<String, String>>()

    @Before fun setUp() = server.start()

    @After fun tearDown() = server.shutdown()

    private fun source(
        headers: Map<String, String>? = mapOf("Authorization" to "Bearer old"),
        afterRejection: (Map<String, String>) -> Map<String, String>? = { mapOf("Authorization" to "Bearer fresh") },
    ) = AuthorizedHttpDataSource(
        DefaultHttpDataSource.Factory().createDataSource(),
        headersFor = { headers },
        headersAfterRejection = { _, sent -> asked += sent; afterRejection(sent) },
    )

    private fun spec() = DataSpec(Uri.parse(server.url("/api/items/abs-1/file/470").toString()))

    @Test fun `a stream answered 401 is opened once more with the refreshed token`() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody("audio"))
        val source = source()

        assertEquals(5L, source.open(spec()))
        source.close()

        assertEquals("Bearer old", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer fresh", server.takeRequest().getHeader("Authorization"))
        assertEquals(listOf(mapOf("Authorization" to "Bearer old")), asked)
    }

    @Test fun `a session the server ended leaves the 401 for the sign-in alert`() {
        server.enqueue(MockResponse().setResponseCode(401))
        val source = source(afterRejection = { null })

        try {
            source.open(spec())
            fail("expected the 401")
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            assertEquals(401, e.responseCode)
        }
        assertEquals(1, server.requestCount)
    }

    @Test fun `a refresh that failed is a network error, not a signed-out one`() {
        server.enqueue(MockResponse().setResponseCode(401))
        val source = source(afterRejection = { throw SessionRefreshFailedException() })

        try {
            source.open(spec())
            fail("expected the open to fail")
        } catch (e: HttpDataSource.HttpDataSourceException) {
            assertTrue("not the 401 the alert reads", e !is HttpDataSource.InvalidResponseCodeException)
            assertTrue(e.cause is SessionRefreshFailedException)
        }
        assertEquals(1, server.requestCount)
    }

    @Test fun `other failures and hosts without headers aren't retried`() {
        server.enqueue(MockResponse().setResponseCode(403))
        try {
            source().open(spec())
            fail("expected the 403")
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            assertEquals(403, e.responseCode)
        }

        server.enqueue(MockResponse().setResponseCode(401))
        try {
            source(headers = null).open(spec())
            fail("expected the 401")
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            assertEquals(401, e.responseCode)
        }
        server.takeRequest()
        assertNull("no headers for a host that isn't a media server", server.takeRequest().getHeader("Authorization"))
        assertTrue(asked.isEmpty())
    }
}
