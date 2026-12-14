package com.tortugapower.audiobookplayer.logic

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackForegroundTrailTest {

    @Test fun `a play names the controller that sent it`() {
        assertEquals(
            "play from com.samsung.android.watch",
            PlaybackForegroundTrail.controllerCommand("com.samsung.android.watch", playPause = true, playWhenReady = true)
        )
    }

    @Test fun `a pause too`() {
        assertEquals(
            "pause from com.android.systemui",
            PlaybackForegroundTrail.controllerCommand("com.android.systemui", playPause = true, playWhenReady = false)
        )
    }

    @Test fun `other commands leave no breadcrumb`() {
        assertNull(PlaybackForegroundTrail.controllerCommand("com.example", playPause = false, playWhenReady = true))
    }

    @Test fun `media3 letting the foreground go says in which state`() {
        assertEquals(
            "media3 leaves the foreground (playWhenReady=true, state=idle)",
            PlaybackForegroundTrail.foregroundChange(wasRequired = true, required = false, playWhenReady = true, playbackState = Player.STATE_IDLE)
        )
    }

    @Test fun `no change, or a promotion, leaves no breadcrumb`() {
        assertNull(PlaybackForegroundTrail.foregroundChange(wasRequired = true, required = true, playWhenReady = true, playbackState = Player.STATE_READY))
        assertNull(PlaybackForegroundTrail.foregroundChange(wasRequired = false, required = false, playWhenReady = false, playbackState = Player.STATE_READY))
        assertNull(PlaybackForegroundTrail.foregroundChange(wasRequired = false, required = true, playWhenReady = true, playbackState = Player.STATE_READY))
    }
}
