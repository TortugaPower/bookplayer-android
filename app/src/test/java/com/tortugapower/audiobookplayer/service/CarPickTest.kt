package com.tortugapower.audiobookplayer.service

import android.content.Context
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * A row picked in the car. PlaybackManager loads its book (BookLoadPositionTest), and the session must be given nothing to
 * set: it used to be given what it had when the row's book was gone, and the book playing lost its place.
 */
@RunWith(RobolectricTestRunner::class)
class CarPickTest {

    @Test fun `a picked row hands the session no files to set`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Never created: only its callback is used
        val service = Robolectric.buildService(AudioPlayerService::class.java).get()
        val callback = AudioPlayerService::class.java.getDeclaredMethod("createSessionCallback")
            .apply { isAccessible = true }.invoke(service) as MediaLibrarySession.Callback
        val player = ExoPlayer.Builder(context).build()
        val session = MediaLibrarySession.Builder(context, player, callback).build()
        val car = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            "com.google.android.projection.gearhead", 1, 1, 1, 1, /* trusted= */ true, Bundle.EMPTY, true
        )
        val gone = MediaItem.Builder().setMediaId("item:gone.m4b").build()

        val files = callback.onSetMediaItems(session, car, mutableListOf(gone), 0, 0)

        assertThrows(ExecutionException::class.java) { files.get(1, TimeUnit.SECONDS) }
        session.release()
        player.release()
    }
}
