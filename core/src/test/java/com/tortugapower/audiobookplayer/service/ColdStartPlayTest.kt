package com.tortugapower.audiobookplayer.service

import com.tortugapower.audiobookplayer.logic.PlaybackManager
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A widget or a link opens the app on a book, which can be ready before the player is. The real one ([PlaybackTestApp]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class ColdStartPlayTest {
    private val app = PlaybackTestApp()

    @Test fun aBookOpenedBeforeThePlayerIsThereWaitsForIt() {
        app.setUp(cloudUrl = "http://localhost/")
        app.addDownloaded("local", at = 100.0, seconds = 40_000)
        app.play("local")
        app.idle(1_000)
        assertNull(PlaybackManager.player)

        app.start(lastPlayed = null)

        app.waitUntil("it plays") { app.isPlaying("local") && PlaybackManager.player!!.playWhenReady }
    }
}
