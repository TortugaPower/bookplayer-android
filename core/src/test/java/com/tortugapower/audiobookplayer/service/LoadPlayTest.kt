package com.tortugapower.audiobookplayer.service

import android.view.KeyEvent
import androidx.media3.common.Player
import com.tortugapower.audiobookplayer.logic.PlaybackManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A play while a book loads is for that book, whoever asks: the one before, still in the player, used to start instead,
 * under the new one's title.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], instrumentedPackages = ["book.load.play"]) // its own PlaybackManager (PlaybackTestApp)
class LoadPlayTest : BookLoadRig() {

    @Test fun aPlayWhileABookLoadsIsForThatBook() {
        start(lastPlayed = null, streamed = listOf("tapped-twice", "paused-and-played", "synced", "synced-headset", "synced-tapped", "skipped", "finished")) {
            runBlocking { app.database.libraryDao().run { updateItem(getItemById("finished")!!.copy(currentTime = 990.0, isFinished = true)) } }
        }

        // Nothing seems to happen, so it's tapped again: on its row, then in the search
        listenTo(playing = false)
        tapSlow("tapped-twice")
        PlaybackManager.play()
        app.play("tapped-twice")
        app.idle(300)
        assertFalse("the book before doesn't start", toldToPlay())
        answer("tapped-twice")
        assertTrue("it plays", loadedToPlay("tapped-twice"))
        assertEquals("its server was asked once", 1, timesAsked("tapped-twice"))
        assertTrue("and the player opened", player.showPlayerScreen.value)
        player.setShowPlayer(false)

        // A headset's key pauses what's about to play, and the next press plays it
        listenTo(playing = true)
        tapSlow("paused-and-played")
        press()
        assertFalse("paused", player.isPlaying.value)
        press()
        assertTrue("about to play again", player.isPlaying.value)
        assertFalse("not the book before", toldToPlay())
        answer("paused-and-played")
        assertTrue(loadedToPlay("paused-and-played"))
        assertEquals(1, timesAsked("paused-and-played"))
        player.setShowPlayer(false)

        // Another device's last book is loading, silently, when the listener presses play, or taps it in the search
        for ((uuid, play) in listOf<Pair<String, () -> Unit>>(
            "synced" to { player.togglePlayPause() }, "synced-headset" to { press() }, "synced-tapped" to { app.play("synced-tapped") },
        )) {
            listenTo(playing = false)
            val before = row("local")
            hold(uuid)
            player.syncLastPlayed(app.context, row(uuid))
            app.waitUntil("it's shown") { player.currentItem.value?.uuid == uuid }
            assertFalse("without playing", player.isPlaying.value)
            play()
            answer(uuid)
            assertTrue("$uuid plays", loadedToPlay(uuid))
            assertEquals("the player screen opens only for a tap: $uuid", uuid == "synced-tapped", player.showPlayerScreen.value)
            assertEquals("the book before is as it was", before, row("local"))
        }

        // Nobody hears the book before: a skip doesn't move it. A bookmark made in the car is still its own.
        listenTo(playing = true)
        tapSlow("skipped")
        val silentAt = app.service.real.currentPosition
        for (awaited in listOf(true, false)) {
            if (!awaited) player.togglePlayPause()
            press(KeyEvent.KEYCODE_MEDIA_NEXT)
            app.service.session.player.seekTo(5_000)
            app.idle(300)
            assertEquals("while the next is to play: $awaited", silentAt, app.service.real.currentPosition)
        }
        player.togglePlayPause()
        runBlocking { player.createBookmarkAtCurrentPosition(app.context) }
        assertEquals(1, runBlocking { app.database.libraryDao().getBookmarksForBook("local").first() }.size)
        // It pauses for the time the next book needs: that one doesn't rewind for it (smart rewind, from 2 s on)
        val places = mutableListOf<Long>()
        app.service.real.addListener(object : Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                places += newPosition.positionMs
            }
        })
        Thread.sleep(2_500)
        answer("skipped")
        assertTrue(loadedToPlay("skipped"))
        assertEquals("only to its place", setOf(700_000L), places.toSet())

        // A finished book starts over, once it plays: paused before, it's still finished
        listenTo(playing = false)
        tapSlow("finished")
        assertEquals("shown at its start", 0L, player.positionMs.value)
        player.togglePlayPause()
        answer("finished")
        assertTrue("still finished", row("finished").run { isFinished && currentTime == 990.0 })
        player.togglePlayPause()
        app.waitUntil("it starts over") { row("finished").run { !isFinished && currentTime < 900 } }

        // With no book at all a play is for nothing: not for the one a sync brings later, silently
        player.stopAndUnloadCurrentItem(app.context)
        press()
        assertFalse(player.isPlaying.value || toldToPlay())
        player.syncLastPlayed(app.context, row("local"))
        app.waitUntil("it's loaded") { app.loaded() == "local" }
        app.idle(300)
        assertLoadedPaused("another device's book", "local")
    }
}
