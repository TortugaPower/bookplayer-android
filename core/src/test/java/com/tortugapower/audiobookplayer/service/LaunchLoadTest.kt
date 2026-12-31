package com.tortugapower.audiobookplayer.service

import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The app starts, and its last book's server is slow: a press meanwhile, on the headset or the widget, is for that book */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], instrumentedPackages = ["book.load.launch"]) // its own PlaybackManager (PlaybackTestApp)
class LaunchLoadTest : BookLoadRig() {

    @Test fun aPressAsTheAppStartsIsForTheLastBook() {
        hold("last")
        // Another device has played it since
        app.syncs = true
        cloud["last"] = CloudPlay(at = 800.0, playedAt = System.currentTimeMillis())
        // The press can be what starts the app, before it's connected to its own player
        start(lastPlayed = "last", streamed = listOf("last"), atOnce = {
            assertNull(player.player)
            app.service.session.player.play()
        })
        app.waitUntil("its server is asked") { timesAsked("last") > 0 }
        assertTrue("about to play", player.isPlaying.value)
        press()
        assertFalse("a second press takes it back", player.isPlaying.value)

        var skipped = false
        player.scope.launch {
            // The widget's play, then its skip, which needs the book in the player
            if (player.awaitPlayer() != null) player.togglePlayPause()
            player.awaitLoad()
            player.seekForward()
            skipped = true
        }
        app.idle(500)
        assertTrue("the widget's play waits for it", player.isPlaying.value)
        assertFalse("and so does its skip", skipped)
        assertNull(app.loaded())

        answer("last")
        assertTrue("it plays", loadedToPlay("last"))
        assertEquals("from the newest play of any device: the server was asked", 1, timesAsked("cloud:last"))
        assertEquals("last", player.currentItem.value?.uuid)
        assertFalse("without opening the player", player.showPlayerScreen.value)
        assertTrue("from that device's place: ${player.currentWholeBookMs()}", player.currentWholeBookMs() >= 790_000)
        // Where it lands isn't checked: the player isn't open to a seek yet, and the skip is lost
        assertTrue("the skip came once it was loaded", skipped)
    }
}
