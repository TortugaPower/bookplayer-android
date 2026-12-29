package com.tortugapower.audiobookplayer.service

import com.tortugapower.audiobookplayer.logic.SleepTimerManager
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A pause while a tapped book loads, from anywhere: the book is loaded and stays paused. The player holds the book before
 * then, already silent, so a pause changes nothing in it that would tell the app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], instrumentedPackages = ["book.load.pause"]) // its own PlaybackManager (PlaybackTestApp)
class LoadPauseTest : BookLoadRig() {

    @Test fun aPauseWhileABookLoadsKeepsItPaused() {
        val pauses = listOf<Pair<String, () -> Unit>>(
            "the app's button" to { player.togglePlayPause() },
            "a headset key" to { press() },
            "the notification or the car" to { app.service.session.player.pause() },
            "headphones unplugged" to { unplugHeadphones() },
            "the sound lost to another app" to { loseTheSound() },
            "a sleep timer" to { SleepTimerManager.startTimerMillis(1_000); app.pass(1_200) },
        )
        start(lastPlayed = null, streamed = pauses.indices.map { "book$it" } + "after-a-pause" + "unplugged-again" + "after-the-sound")

        pauses.forEachIndexed { i, (what, pause) ->
            listenTo(playing = true)
            tapSlow("book$i")
            pause()
            answer("book$i")
            assertLoadedPaused(what, "book$i")
        }

        // The book before can be paused already: then nothing changes in the player at all
        listenTo(playing = false)
        tapSlow("after-a-pause")
        player.togglePlayPause()
        answer("after-a-pause")
        assertLoadedPaused("the app's button, over a paused book", "after-a-pause")

        listenTo(playing = true)
        unplugHeadphones()
        tapSlow("unplugged-again")
        unplugHeadphones()
        answer("unplugged-again")
        assertLoadedPaused("headphones unplugged twice", "unplugged-again")

        player.togglePlayPause()
        app.waitUntil("and it plays when asked to") { loadedToPlay("unplugged-again") }

        // The sound lost earlier doesn't stop the next book tapped: that one takes it back
        loseTheSound()
        tapSlow("after-the-sound")
        answer("after-the-sound")
        assertTrue("it plays", loadedToPlay("after-the-sound"))
    }
}
