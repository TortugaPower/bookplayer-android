package com.tortugapower.audiobookplayer.service

import android.app.Application
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.database.sqlite.SQLiteFullException
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSessionService
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.core.CoreContext
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.AccountEntity
import com.tortugapower.audiobookplayer.database.entities.AccountTier
import com.tortugapower.audiobookplayer.database.entities.ChapterEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.logic.ExternalServiceUtils
import com.tortugapower.audiobookplayer.logic.MediaServerSessions
import com.tortugapower.audiobookplayer.logic.MediaServerStreams
import com.tortugapower.audiobookplayer.logic.PlaybackManager
import com.tortugapower.audiobookplayer.logic.PlaybackSettingsManager
import com.tortugapower.audiobookplayer.logic.StorageMonitor
import com.tortugapower.audiobookplayer.network.NetworkConstants
import com.tortugapower.audiobookplayer.repository.LibraryRepository
import com.tortugapower.audiobookplayer.repository.RoomLibraryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration

/**
 * The app's own [PlaybackManager], session service and ExoPlayer, for a test to use as the user does.
 *
 * [PlaybackManager] is one object for the process, and restores the last book once. So a test class that starts it has
 * one test, and its own copy of the app's classes: a `@Config` whose `sdk` or `instrumentedPackages` (a made-up name) no
 * other such class has.
 */
class PlaybackTestApp {

    class Service : MediaPlaybackService() {
        override fun createSessionActivity(): PendingIntent? = null
        override fun createSessionCallback(): BaseLibrarySessionCallback = object : BaseLibrarySessionCallback() {}

        val session get() = mediaSession!!

        /** The real player, behind what the session presents */
        val real get() = player!!

        override fun buildMediaButtonPreferences(): List<CommandButton> = emptyList()
    }

    lateinit var service: Service
        private set

    val context: Application = ApplicationProvider.getApplicationContext()
    val database by lazy { AppDatabase.getDatabase(context) }
    val repository: LibraryRepository by lazy {
        val room = RoomLibraryRepository(context, database.libraryDao())
        object : LibraryRepository by room {
            override suspend fun isCloudSyncActive() = syncs

            // The app gives a media server 5 real seconds. A test that holds its answer back can take longer on a slow machine.
            override suspend fun externalStreamUrlsFor(
                items: List<LibraryItemEntity>, onLookup: ((MediaServerStreams.Lookup) -> Unit)?,
            ) = withContext(Dispatchers.IO) {
                MediaServerStreams.lookUp(items, database.libraryDao(), MediaServerSessions.shared(context), timeoutMs = 120_000)
                    .also { onLookup?.invoke(it) }.urls
            }
            override suspend fun externalStreamUrlFor(item: LibraryItemEntity) = externalStreamUrlsFor(listOf(item), null)[item.uuid]

            override suspend fun replaceChaptersForBook(bookUuid: String, chapters: List<ChapterEntity>) {
                if (diskIsFull) throw SQLiteFullException()
                room.replaceChaptersForBook(bookUuid, chapters)
            }
        }
    }

    /** Whether the account syncs with the cloud. Off, as signed out, unless a test turns it on. */
    @Volatile var syncs = false

    /** A book played for the first time can't store its chapters then */
    @Volatile var diskIsFull = false

    /** Before the books are added. [cloudUrl]: what answers as BookPlayer's API, for a PRO account. */
    fun setUp(cloudUrl: String) = runBlocking {
        StorageMonitor.availableBytesProvider = { Long.MAX_VALUE } // Robolectric's disk is full, and nothing plays then
        CoreContext.init(context)
        NetworkConstants.configure(cloudUrl, "key")
        File(context.filesDir, "Processed").mkdirs()
        database.accountDao().saveAccount(AccountEntity(id = "1", email = "a@example.com", apiToken = "token", tier = AccountTier.PRO))
    }

    fun start(lastPlayed: String?) {
        runBlocking { PlaybackSettingsManager.setLastItemUuid(context, lastPlayed) }
        val component = ComponentName(context, Service::class.java)
        shadowOf(context.packageManager).run {
            addServiceIfNotPresent(component)
            listOf(MediaLibraryService.SERVICE_INTERFACE, MediaSessionService.SERVICE_INTERFACE)
                .forEach { addIntentFilterForService(component, IntentFilter(it)) }
        }
        service = Robolectric.buildService(Service::class.java).create().get()
        shadowOf(context).setComponentNameAndServiceForBindService(
            component, service.onBind(Intent(MediaLibraryService.SERVICE_INTERFACE).setComponent(component))
        )
        PlaybackManager.initialize(context, repository, component)
    }

    fun addDownloaded(uuid: String, at: Double, seconds: Int) = runBlocking {
        // Its zeros take no space on the disk
        RandomAccessFile(File(context.filesDir, "Processed/$uuid.wav"), "rw").use {
            it.write(wavHeader(seconds))
            it.setLength(44 + seconds * 8_000L)
        }
        database.libraryDao().insertItem(book(uuid, at, seconds))
    }

    /** A book of 1,000 seconds, on the AudiobookShelf at [serverUrl] under the same id. [played]: with the URL a play stores. */
    fun addStreamed(uuid: String, at: Double, serverUrl: String, played: Boolean = false) = runBlocking {
        val url = "${serverUrl}api/items/$uuid/file/1".takeIf { played }
        // Named as a kind of file that can hold chapters: they're read from the server the first time it's played
        database.libraryDao().insertItem(book(uuid, at, STREAMED_SECONDS).copy(relativePath = "$uuid.m4b", remoteURL = url))
        database.libraryDao().insertExternalResource(
            ExternalResourceEntity(
                providerName = "audiobookshelf", providerId = uuid, syncStatus = "stream", libraryItemUuid = uuid,
                hostId = ExternalServiceUtils.canonicalServerKey(serverUrl)
            )
        )
    }

    private fun book(uuid: String, at: Double, seconds: Int) = LibraryItemEntity(
        uuid = uuid, title = uuid, duration = seconds.toDouble(), currentTime = at, relativePath = "$uuid.wav", type = ItemType.BOOK
    )

    fun play(uuid: String) = PlaybackManager.playItem(context, runBlocking { repository.getItemById(uuid)!! })
    fun saved(uuid: String) = runBlocking { repository.getItemById(uuid)!!.currentTime }
    fun loaded() = PlaybackManager.player?.currentMediaItem?.mediaId
    fun isPlaying(uuid: String) = loaded() == uuid && PlaybackManager.player?.playbackState == Player.STATE_READY

    /** The app's main thread and its clock, which the sound plays by ([SteadyAudioTrack]), with the time its other threads need */
    fun idle(ms: Long, until: () -> Boolean = { false }): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (until()) return true
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(10)
        }
        return until()
    }

    /** [ms] on the app's clock, which [idle] can fall short of on a busy machine: for what waits by it (a timer, a double press) */
    fun pass(ms: Long) = repeat((ms / 10).toInt()) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
        Thread.sleep(5)
    }

    /** [ms] for the player and the other threads alone: what they tell the app waits until its main thread goes on */
    fun passBehindTheApp(ms: Long) = repeat((ms / 10).toInt()) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(10))
        Thread.sleep(10)
    }

    fun waitUntil(what: String, condition: () -> Boolean) =
        assertTrue("$what (now ${loaded()}, ${PlaybackManager.playbackError.value})", idle(20_000, condition))

    companion object {
        const val STREAMED_SECONDS = 1_000

        /** The file of a book added with [addStreamed] */
        val streamedSound by lazy { wavHeader(STREAMED_SECONDS) + ByteArray(STREAMED_SECONDS * 8_000) }

        /** What AudiobookShelf answers about one */
        fun expandedItem(uuid: String) =
            """{"id":"$uuid","media":{"tracks":[{"index":1,"ino":"1","contentUrl":"/api/items/$uuid/file/1",
            "metadata":{"filename":"$uuid.wav"}}]}}"""

        /** 8,000 one-byte samples a second */
        private fun wavHeader(seconds: Int): ByteArray {
            val size = seconds * 8_000
            return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(1).putInt(8_000).putInt(8_000).putShort(1).putShort(8)
                .put("data".toByteArray()).putInt(size).array()
        }
    }
}
