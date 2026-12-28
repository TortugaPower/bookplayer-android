package com.tortugapower.audiobookplayer.network

import com.tortugapower.audiobookplayer.network.services.AudiobookshelfService
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What a password sign-in keeps from each generation of AudiobookShelf (`POST /login`). */
@RunWith(RobolectricTestRunner::class)
class AudiobookshelfSignInTest {

    private val server = MockWebServer()

    @Before fun setUp() = server.start()

    @After fun tearDown() = server.shutdown()

    private fun signIn(user: String): ConnectionResult = runBlocking {
        server.enqueue(MockResponse().setBody("""{"user":{"id":"u1","username":"gianni"$user},"serverSettings":{"serverName":"Home"}}"""))
        AudiobookshelfService().connect(server.url("/").toString(), "gianni", "pw")
    }

    @Test fun `3-0-0 answers a session only`() {
        val result = signIn(""","accessToken":"a1","refreshToken":"r1"""") as ConnectionResult.Success

        assertEquals("a1" to "r1", result.token to result.refreshToken)
        assertEquals("u1", result.userId)
        // Without it the refresh token comes as a cookie only
        assertEquals("true", server.takeRequest().getHeader("x-return-tokens"))
    }

    // The session goes on when the server moves to 3.0.0, which refuses the legacy token.
    @Test fun `2-26 answers both kinds of token, and the session's is kept`() {
        val result = signIn(""","token":"legacy","accessToken":"a1","refreshToken":"r1"""") as ConnectionResult.Success

        assertEquals("a1" to "r1", result.token to result.refreshToken)
    }

    @Test fun `an older server has the legacy token and no session`() {
        val result = signIn(""","token":"legacy"""") as ConnectionResult.Success

        assertEquals("legacy", result.token)
        assertNull(result.refreshToken)
    }

    @Test fun `an answer with no token is a failure, not a server saved without one`() {
        assertTrue(signIn("") is ConnectionResult.Failure)
    }
}
