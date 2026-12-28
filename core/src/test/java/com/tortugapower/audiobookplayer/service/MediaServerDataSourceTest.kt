package com.tortugapower.audiobookplayer.service

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.logic.AbsTestServer
import com.tortugapower.audiobookplayer.logic.MediaServerSessions
import com.tortugapower.audiobookplayer.logic.PlainCipher
import com.tortugapower.audiobookplayer.logic.jwt
import com.tortugapower.audiobookplayer.network.SessionExpiredException
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.net.ConnectException

/** Pins how a stream outlives its token: headers of the moment on every request it opens, and which failures end it. */
@RunWith(RobolectricTestRunner::class)
class MediaServerDataSourceTest {

    private lateinit var db: AppDatabase
    private lateinit var servers: ExternalServerRepository
    private lateinit var source: MediaServerDataSource
    private val web = MockWebServer()
    private val cloud = MockWebServer()
    private val abs = AbsTestServer(accessToken = jwt("first", expiresInMinutes = 60), refreshToken = "r1")
    private val file = "/api/items/1/file/2"

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AppDatabase::class.java).allowMainThreadQueries().build()
        servers = ExternalServerRepository(db.externalServerDao(), PlainCipher)
        source = MediaServerDataSource(DefaultHttpDataSource.Factory().createDataSource(), MediaServerSessions(servers))
        web.dispatcher = abs
        web.start()
        cloud.start()
        runBlocking {
            servers.saveServer(
                ExternalServerEntity(
                    id = 5, name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = web.url("/").toString(),
                    token = abs.accessToken, refreshToken = "r1", customHeaders = mapOf("CF-Access-Client-Id" to "cf"),
                )
            )
        }
    }

    @After fun tearDown() {
        web.shutdown()
        cloud.shutdown()
        db.close()
    }

    private fun open(url: String, position: Long = 0) {
        source.open(DataSpec.Builder().setUri(Uri.parse(url)).setPosition(position).build())
        source.close()
    }

    private fun age(token: String) = runBlocking { servers.updateServer(5) { it.copy(token = token) } }

    @Test fun `a stream that goes on after its token expired opens with a new one`() {
        abs.answer = { MockResponse().setResponseCode(206).setBody("bytes") }
        open(web.url(file).toString())
        age(jwt("old", expiresInMinutes = -60))

        open(web.url(file).toString(), position = 100)

        val (first, second) = abs.seen(file)
        assertEquals("cf", first.getHeader("CF-Access-Client-Id"))
        assertEquals("Bearer ${abs.accessToken}", second.getHeader("Authorization"))
        assertEquals("bytes=100-", second.getHeader("Range"))
        assertEquals("the new token was there before the request", 2, abs.seen(file).size)
    }

    @Test fun `a refused token is replaced within the same open`() {
        age(jwt("refused", expiresInMinutes = 60))

        open(web.url(file).toString())

        assertEquals(2, abs.seen(file).size)
        assertEquals("Bearer ${abs.accessToken}", abs.seen(file).last().getHeader("Authorization"))
    }

    @Test fun `a session that's over names its server`() {
        age(jwt("old", expiresInMinutes = -60))
        abs.refreshStatus = 401

        val error = assertThrows(SessionExpiredException::class.java) { open(web.url(file).toString()) }

        assertEquals(5L, error.serverId)
    }

    // ABS: this user may not open the item, which says nothing about the sign-in.
    @Test fun `a 403 isn't an expired session`() {
        abs.answer = { MockResponse().setResponseCode(403) }

        val error = assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) { open(web.url(file).toString()) }

        assertEquals(403, error.responseCode)
        assertEquals(1, web.requestCount)
    }

    // One source serves a volume's books in turn, some from the cloud: S3 refuses a second authorization.
    @Test fun `a cloud link opened after a media-server file goes out bare`() {
        cloud.enqueue(MockResponse().setBody("bytes"))
        open(web.url(file).toString())

        open(cloud.url("/book.m4b?X-Amz-Signature=s").toString())

        val request = cloud.takeRequest()
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("CF-Access-Client-Id"))
    }

    // MARK: - StreamRetryPolicy

    private val policy = StreamRetryPolicy()

    private fun retryDelay(error: IOException): Long {
        val load = LoadEventInfo(1, DataSpec(Uri.EMPTY), 0)
        return policy.getRetryDelayMsFor(LoadErrorInfo(load, MediaLoadData(C.DATA_TYPE_MEDIA), error, 1))
    }

    private fun status(code: Int) =
        HttpDataSource.InvalidResponseCodeException(code, null, null, emptyMap(), DataSpec(Uri.EMPTY), ByteArray(0))

    @Test fun `only an answer that won't change is final`() {
        for (error in listOf(SessionExpiredException(5), status(403), status(404))) {
            assertEquals("$error", C.TIME_UNSET, retryDelay(error))
        }
        for (error in listOf(ConnectException(), status(429), status(503), IOException("couldn't renew the session: 502"))) {
            assertEquals("$error", 0L, retryDelay(error))
        }
    }
}
