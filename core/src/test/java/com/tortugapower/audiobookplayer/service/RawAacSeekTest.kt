package com.tortugapower.audiobookplayer.service

import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * A raw .aac has no index, and the player took any seek in one to its start: opened, it lost its saved place, and a skip
 * sent it back to 0:00, which was saved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], instrumentedPackages = ["raw.aac.seek"]) // its own PlaybackManager (PlaybackTestApp)
class RawAacSeekTest : BookLoadRig() {

    @Test fun aRawAacCanBeSoughtIn() {
        start(lastPlayed = null, streamed = emptyList()) { addRawAac("raw", at = 600.0, seconds = 3_600) }
        autoplay(false)

        // Robolectric has no decoder for it, so it isn't heard here: only how the player opens it counts
        app.play("raw")
        app.waitUntil("the player can seek in it") { app.loaded() == "raw" && app.service.real.isCurrentMediaItemSeekable }
        val length = app.service.real.duration / 1_000
        assertTrue("it knows its length: $length", length in 3_590..3_610)
    }

    /** Frames of 1,024 samples at 16 kHz, 24 bytes each: a header that says so, and silence */
    private fun addRawAac(uuid: String, at: Double, seconds: Int) {
        val size = 24
        val frame = ByteArray(size).also {
            it[0] = 0xFF.toByte()
            it[1] = 0xF1.toByte() // MPEG-4, no checksum
            it[2] = 0x60 // AAC-LC, 16 kHz
            it[3] = 0x40 // one channel
            it[4] = (size shr 3).toByte()
            it[5] = ((size and 7 shl 5) or 0x1F).toByte()
            it[6] = 0xFC.toByte()
        }
        File(app.context.filesDir, "Processed/$uuid.aac").outputStream().buffered().use { file ->
            repeat(seconds * 16_000 / 1_024) { file.write(frame) }
        }
        runBlocking {
            app.database.libraryDao().insertItem(
                LibraryItemEntity(uuid = uuid, title = uuid, duration = seconds.toDouble(), currentTime = at, relativePath = "$uuid.aac", type = ItemType.BOOK)
            )
        }
    }
}
