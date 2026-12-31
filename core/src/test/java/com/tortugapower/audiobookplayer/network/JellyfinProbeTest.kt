package com.tortugapower.audiobookplayer.network

import com.tortugapower.audiobookplayer.core.R
import com.tortugapower.audiobookplayer.network.services.JellyfinService
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The Connect-time probe for Jellyfin: public server identity plus the Quick Connect capability, and
 * the typed errors password sign-in now reports — driven against a MockWebServer standing in for the
 * server, so every server configuration the routing matrix cares about is exercised for real.
 */
class JellyfinProbeTest {

    private val server = MockWebServer()
    private val service = JellyfinService()

    private var publicInfo: MockResponse = MockResponse().setBody("""{"ServerName":"Home","Id":"guid-1","Version":"10.10.0"}""")
    private var quickConnectEnabled: MockResponse = MockResponse().setBody("true")
    private var authenticate: MockResponse = MockResponse().setBody("""{"AccessToken":"tok","User":{"Id":"user-9","Name":"hana"}}""")
    private var systemInfo: MockResponse = MockResponse().setBody("""{"ServerName":"Home","Id":"guid-1"}""")
    private var currentUser: MockResponse = MockResponse().setBody("""{"Id":"user-9","Name":"hana"}""")

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/System/Info/Public" -> publicInfo
                "/QuickConnect/Enabled" -> quickConnectEnabled
                "/Users/AuthenticateByName" -> authenticate
                "/System/Info" -> systemInfo
                "/Users/Me" -> currentUser
                "/UserViews" -> MockResponse().setBody("""{"Items":[{"Id":"lib-1","Name":"Audiobooks","ServerId":"guid-1"}],"TotalRecordCount":1}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
    }

    @After fun tearDown() = server.shutdown()

    private fun url() = server.url("/").toString().trimEnd('/')

    private fun found() = (runBlocking { service.probe(url()) } as ProbeResult.Found).server
    private fun failed() = (runBlocking { service.probe(url()) } as ProbeResult.Failure).error

    @Test fun `probe reads the public identity and quick connect availability`() {
        val pending = found()
        assertEquals("Home", pending.serverName)
        assertEquals("guid-1", pending.stableId)
        assertTrue(pending.capabilities.quickConnectEnabled)
        assertTrue(pending.capabilities.supportsPassword)
        assertFalse(pending.capabilities.supportsOidc)
        assertEquals(url(), pending.url)
    }

    /** Jellyfin requires its MediaBrowser identity header even on pre-auth calls; the probe must send it without a token. */
    @Test fun `quick connect probe carries the client identity header without a token`() {
        found()
        val requests = generateSequence { server.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS) }.toList()
        val qc = requests.first { it.path == "/QuickConnect/Enabled" }
        val header = qc.getHeader("Authorization")
        assertNotNull(header)
        assertTrue(header!!.startsWith("MediaBrowser Client=\""))
        assertTrue(header.contains("DeviceId=\""))
        assertTrue(header.contains("Version=\""))
        assertFalse(header.contains("Token="))
    }

    @Test fun `quick connect disabled or unavailable is simply not offered`() {
        quickConnectEnabled = MockResponse().setBody("false")
        assertFalse(found().capabilities.quickConnectEnabled)

        quickConnectEnabled = MockResponse().setResponseCode(404)
        assertFalse(found().capabilities.quickConnectEnabled)

        quickConnectEnabled = MockResponse().setBody("not a boolean")
        assertFalse(found().capabilities.quickConnectEnabled)
    }

    @Test fun `a server without a name still probes`() {
        publicInfo = MockResponse().setBody("""{"Id":"guid-1"}""")
        assertEquals("", found().serverName)
    }

    @Test fun `a failed public info call fails the probe with the status`() {
        publicInfo = MockResponse().setResponseCode(404)
        assertEquals(ConnectionError.UnexpectedResponse(404), failed())
    }

    @Test fun `a short plain-text body is surfaced as the server's message`() {
        publicInfo = MockResponse().setResponseCode(503).setBody("Service Unavailable")
        assertEquals(ConnectionError.ServerMessage(503, "Service Unavailable"), failed())
    }

    @Test fun `an unreachable server is a network failure`() {
        val dead = url()
        server.shutdown()
        val error = (runBlocking { service.probe(dead) } as ProbeResult.Failure).error
        assertTrue(error is ConnectionError.Network)
        assertEquals(R.string.media_servers_error_connection_failed, error.messageResId)
    }

    @Test fun `an unparseable address is a network failure, not a crash`() {
        val error = (runBlocking { service.probe("not a url") } as ProbeResult.Failure).error
        assertTrue(error is ConnectionError.Network)
    }

    // MARK: - A sign-in from another of the server's addresses

    @Test fun `an address says whose a token is`() {
        assertEquals("user-9", runBlocking { service.userIdFor(url(), "tok", mapOf("X-Proxy-Key" to "k3y")) })
        val request = server.takeRequest()
        assertEquals("/Users/Me", request.path)
        assertTrue(request.getHeader("Authorization")!!.let { it.startsWith("MediaBrowser Client=\"") && it.contains("Token=\"tok\"") })
        assertEquals("k3y", request.getHeader("X-Proxy-Key"))
    }

    @Test fun `a token that's refused, or gets no answer, is nobody's`() {
        currentUser = MockResponse().setResponseCode(401)
        assertNull(runBlocking { service.userIdFor(url(), "tok", null) })
        val dead = url()
        server.shutdown()
        assertNull(runBlocking { service.userIdFor(dead, "tok", null) })
    }

    /** It can be anybody's address: only the headers saved for it go there */
    @Test fun `an address says which server it is without a token`() {
        assertEquals("guid-1", runBlocking { service.serverIdAt(url(), mapOf("X-Proxy-Key" to "k3y")) })
        val request = server.takeRequest()
        assertEquals("/System/Info/Public", request.path)
        assertNull(request.getHeader("Authorization"))
        assertEquals("k3y", request.getHeader("X-Proxy-Key"))
        assertEquals(1, server.requestCount)
    }

    @Test fun `an address where no Jellyfin answers has no id`() {
        for (answer in listOf(MockResponse().setResponseCode(502), MockResponse().setBody("<html>router</html>"), MockResponse().setBody("[]"), MockResponse().setBody("{}"))) {
            publicInfo = answer
            assertNull(runBlocking { service.serverIdAt(url(), null) })
        }
        val dead = url()
        server.shutdown()
        assertNull(runBlocking { service.serverIdAt(dead, null) })
    }

    @Test fun `the libraries tell the server's id`() {
        assertEquals(listOf("guid-1"), runBlocking { service.getLibraries(url(), "tok") }.map { it.serverStableId })
    }

    // MARK: - Password sign-in errors

    @Test fun `sign-in returns the account id`() {
        val result = runBlocking { service.connect(url(), "hana", "pw") } as ConnectionResult.Success
        assertEquals("tok", result.token)
        assertEquals("user-9", result.userId)
        assertEquals("guid-1", result.stableId)
        assertEquals("Home", result.name)
    }

    /**
     * Jellyfin 12 ignores the legacy `X-Emby-Authorization` header by default, so a sign-in that sent only
     * that one reached the server with no client/device info and failed with 400 (#119).
     */
    @Test fun `sign-in sends the client identity in the standard Authorization header`() {
        runBlocking { service.connect(url(), "hana", "pw") }
        val requests = generateSequence { server.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS) }.toList()
        val signIn = requests.first { it.path == "/Users/AuthenticateByName" }
        assertTrue(signIn.getHeader("Authorization")!!.startsWith("MediaBrowser Client=\""))
        assertNull(signIn.getHeader("X-Emby-Authorization"))
        val info = requests.first { it.path == "/System/Info" }
        assertTrue(info.getHeader("Authorization")!!.contains("Token=\"tok\""))
    }

    @Test fun `wrong credentials map to the unauthorized copy`() {
        authenticate = MockResponse().setResponseCode(401)
        val failure = runBlocking { service.connect(url(), "hana", "wrong") } as ConnectionResult.Failure
        assertEquals(R.string.media_servers_error_unauthorized, failure.messageResId)
    }

    @Test fun `other sign-in failures carry the status code`() {
        authenticate = MockResponse().setResponseCode(500)
        val failure = runBlocking { service.connect(url(), "hana", "pw") } as ConnectionResult.Failure
        assertEquals(R.string.media_servers_error_unexpected_response_with_code, failure.messageResId)
        assertEquals(listOf<Any>(500), failure.args)
    }
}
