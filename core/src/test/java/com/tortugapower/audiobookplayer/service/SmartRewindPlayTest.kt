package com.tortugapower.audiobookplayer.service

import android.media.AudioManager
import androidx.media3.common.Player
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Smart rewind goes back before the book plays, by how long ago the book was last played, as on iOS. It went back once it
 * played: its first moment was heard twice, and a stream buffered twice. How far: SmartRewindTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], instrumentedPackages = ["smart.rewind.play"]) // its own PlaybackManager (PlaybackTestApp)
class SmartRewindPlayTest : BookLoadRig() {

    private val hourAgo get() = System.currentTimeMillis() - 3_600_000

    /** The book in the player was heard, and left an hour ago: 30 s back, the most it goes */
    private fun leftAnHourAgo() {
        if (!toldToPlay()) player.togglePlayPause()
        waitUntilHeard()
        player.pause()
        app.idle(300)
        player.currentItem.value!!.lastPlayDate = hourAgo
    }

    /** Where [play] has the book go before it plays */
    private fun movedTo(play: () -> Unit = { player.togglePlayPause() }) = placesDuring {
        play()
        app.waitUntil("it plays") { toldToPlay() }
    }

    @Test fun aPlayGoesBackFirstByHowLongAgoTheBookWasPlayed() {
        start(lastPlayed = null, streamed = listOf("streamed", "slow", "slower", "called")) {
            app.addDownloaded("other", at = 5_000.0, seconds = 40_000)
            app.addDownloaded("new", at = 3_000.0, seconds = 40_000)
            app.addDownloaded("synced", at = 7_000.0, seconds = 40_000)
            for (uuid in listOf("other", "synced", "slow", "slower", "called")) {
                runBlocking { app.database.libraryDao().run { updateItem(getItemById(uuid)!!.copy(lastPlayDate = hourAgo)) } }
            }
        }
        autoplay(false)
        listenTo(playing = false)
        player.seekWholeBook(9_000_000)
        app.idle(300)

        val listener = object : Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) =
                assertFalse("it goes back before it plays", toldToPlay())
        }
        app.service.real.addListener(listener)
        for (play in listOf<() -> Unit>({ player.togglePlayPause() }, { press() })) {
            leftAnHourAgo()
            val left = player.currentWholeBookMs()
            assertEquals(listOf(left - 30_000), movedTo(play))
        }

        // The place the listener picks while it's paused is where it plays from: from then on it counts from the pick
        leftAnHourAgo()
        player.seekWholeBook(12_000_000)
        app.idle(300)
        assertTrue("a place picked", player.currentItem.value!!.lastPlayDate!! > hourAgo + 3_000_000)

        // A book opened goes back by its own date, not by the one before's: this one, and one never played
        for ((uuid, at) in listOf("other" to 4_970_000L, "new" to 3_000_000L)) {
            player.pause()
            app.idle(300)
            assertEquals(uuid, listOf(at), movedTo { app.play(uuid) })
        }
        // One loaded in silence, by a sync or as the app opens, is where it was left until it's played
        player.pause()
        app.idle(300)
        player.syncLastPlayed(app.context, row("synced"))
        app.waitUntil("it's loaded") { app.loaded() == "synced" }
        app.idle(300)
        assertEquals("in silence", 7_000_000L, player.currentWholeBookMs())
        assertEquals("then played", listOf(6_970_000L), movedTo())
        app.service.real.removeListener(listener)

        // Another app had the sound for a while: the player goes on by itself, and goes back then
        waitUntilHeard()
        loseTheSound(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        player.currentItem.value!!.lastPlayDate = hourAgo
        assertEquals("a call", 1, placesDuring { loseTheSound(AudioManager.AUDIOFOCUS_GAIN) }.size)

        // It still has it, and the listener plays: that takes the sound back, and goes back once, as any play
        loseTheSound(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        player.pause()
        app.idle(300)
        player.currentItem.value!!.lastPlayDate = hourAgo
        val left = player.currentWholeBookMs()
        assertEquals("played during a call", listOf(left - 30_000), placesDuring {
            player.togglePlayPause()
            app.waitUntil("it plays") { toldToPlay() }
            app.idle(300)
        })

        // A stream that takes a while to buffer isn't left: it went back again each time it was about to be heard, and
        // buffered again for that, without end
        app.play("streamed")
        app.waitUntil("it plays") { loadedToPlay("streamed") }
        waitUntilHeard()
        fileDelay = 2_500
        leftAnHourAgo()
        assertEquals("on a bad connection", 1, placesDuring {
            player.togglePlayPause()
            app.idle(8_000)
        }.size)

        // A call as a book loads: it went back for the play that waits
        player.pause()
        app.idle(300)
        app.play("called")
        app.waitUntil("it plays") { loadedToPlay("called") }
        loseTheSound(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        app.waitUntil("it's loaded, silent") { app.service.real.playbackState == Player.STATE_READY }
        app.idle(300)
        assertEquals("a call before it's heard", emptyList<Long>(), placesDuring { loseTheSound(AudioManager.AUDIOFOCUS_GAIN) })

        // One that isn't ready yet: paused before it's heard and played again, it doesn't go back once more. And a place
        // picked by then is where it plays from.
        player.pause()
        app.idle(300)
        assertEquals("opened", listOf(670_000L), movedTo { app.play("slow") })
        player.pause()
        app.idle(300)
        assertEquals("paused and played before it's heard", emptyList<Long>(), movedTo())
        player.pause()
        app.idle(300)
        player.syncLastPlayed(app.context, row("slower"))
        app.waitUntil("it's in the player") { app.loaded() == "slower" }
        player.seekWholeBook(500_000)
        app.idle(300)
        assertEquals("a place picked before it's ready", emptyList<Long>(), movedTo())
    }
}
