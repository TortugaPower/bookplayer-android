package com.tortugapower.audiobookplayer.service

import android.content.Context
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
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
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration

/** A real ExoPlayer reading a real stream through [MediaServerDataSource] and [StreamRetryPolicy]: what the two rely on it for. */
@RunWith(RobolectricTestRunner::class)
class MediaServerStreamTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var servers: ExternalServerRepository
    private lateinit var player: ExoPlayer
    private val policy = StreamRetryPolicy()
    private val web = MockWebServer()
    private val abs = AbsTestServer(accessToken = jwt("first", expiresInMinutes = 60), refreshToken = "r1")
    private val file = "/api/items/1/file/2"

    /** 20 s of silence, 16 kB a second: under what the player loads ahead */
    private val wav = ByteBuffer.allocate(44 + 320_000).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(36 + 320_000).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
        .put("data".toByteArray()).putInt(320_000).array()

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        servers = ExternalServerRepository(db.externalServerDao(), PlainCipher)
        web.dispatcher = abs
        web.start()
        runBlocking {
            servers.saveServer(
                ExternalServerEntity(
                    id = 5, name = "Home", type = ExternalServiceType.AUDIOBOOKSHELF, url = web.url("/").toString(),
                    token = abs.accessToken, refreshToken = "r1",
                )
            )
        }
        val sessions = MediaServerSessions(servers)
        val source = DataSource.Factory { MediaServerDataSource(DefaultHttpDataSource.Factory().createDataSource(), sessions) }
        player = ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(source).setLoadErrorHandlingPolicy(policy))
            .build()
        player.setMediaItem(MediaItem.fromUri(web.url(file).toString()))
    }

    @After fun tearDown() {
        player.release()
        web.shutdown()
        db.close()
    }

    /** Robolectric's clock only moves when told to, and the player waits between its retries by it */
    private fun waitFor(what: String, condition: () -> Boolean) {
        repeat(1_000) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("Never happened: $what (state ${player.playbackState}, error ${player.playerError}, asked ${abs.seen(file).map { it.getHeader("Range") }})")
    }

    private fun ageToken() = runBlocking { servers.updateServer(5) { it.copy(token = jwt("old", expiresInMinutes = -60)) } }

    private fun bytes(request: RecordedRequest): MockResponse {
        val from = request.getHeader("Range")?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
        return MockResponse().setResponseCode(if (from == 0) 200 else 206)
            .setHeader("Content-Range", "bytes $from-${wav.size - 1}/${wav.size}")
            // In chunks: the JVM's client, unlike Android's, takes a cut body of a fixed length for the whole file
            .setChunkedBody(Buffer().write(wav, from, wav.size - from), 8_192)
    }

    @Test fun `a connection that drops after the token expired goes on from there with a new one`() {
        abs.answer = { request ->
            if (abs.seen(file).size == 1) {
                ageToken()
                bytes(request).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            } else {
                bytes(request)
            }
        }

        player.prepare()

        waitFor("the whole file loaded") { player.bufferedPosition >= player.duration && player.duration > 0 }
        val (_, second) = abs.seen(file)
        assertTrue(second.getHeader("Range")!!, second.getHeader("Range")!!.removePrefix("bytes=").substringBefore('-').toInt() > 0)
        assertEquals("Bearer ${abs.accessToken}", second.getHeader("Authorization"))
        assertEquals(1, abs.refreshes.size)
        assertEquals(null, player.playerError)
    }

    @Test fun `a session that's over fails the load at once, and the error names the server`() {
        ageToken()
        abs.refreshStatus = 401

        player.prepare()

        waitFor("the player failed") { player.playerError != null }
        assertEquals(Player.STATE_IDLE, player.playbackState)
        val expired = generateSequence<Throwable>(player.playerError) { it.cause }.firstNotNullOf { it as? SessionExpiredException }
        assertEquals(5L, expired.serverId)
        assertTrue(abs.seen(file).isEmpty())
        assertEquals(1, abs.refreshes.size)
    }
}
