package com.tortugapower.audiobookplayer.service

import android.media.AudioManager
import android.view.KeyEvent
import androidx.media3.common.Player
import com.tortugapower.audiobookplayer.database.entities.ChapterEntity
import com.tortugapower.audiobookplayer.logic.PlaybackManager
import com.tortugapower.audiobookplayer.logic.SleepTimerManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Play on a book that's already in the player, after another device played it: it goes on where that one stopped. It
 * played this device's older place, and sent it as the newest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], instrumentedPackages = ["play.time.check"]) // its own PlaybackManager (PlaybackTestApp)
class PlayTimeCheckTest : BookLoadRig() {

    private val now get() = System.currentTimeMillis()
    private fun pause() { PlaybackManager.pause(); app.idle(300) }

    /** Plays the book in the player with [play], and says where it was moved to before it did */
    private fun movedTo(play: () -> Unit = { player.togglePlayPause() }) = placesDuring {
        play()
        app.waitUntil("it plays") { toldToPlay() }
        pause()
    }

    @Test fun aPlayGoesOnFromTheNewestPlayOfAnyDevice() {
        start(lastPlayed = null, streamed = emptyList()) {
            runBlocking {
                app.repository.replaceChaptersForBook("local", (0..3).map {
                    ChapterEntity(bookUuid = "local", title = "$it", start = it * 10_000.0, duration = 10_000.0, index = it)
                })
            }
            addVolume("volume", files = 3, seconds = 1_000)
        }
        autoplay(false) // a book that ends stays
        smartRewind(false)
        listenTo(playing = false)

        // Without sync there's nobody to ask
        cloud["local"] = CloudPlay(at = 9_000.0, playedAt = now + 60_000)
        assertEquals(emptyList<Long>(), movedTo())
        assertEquals(0, timesAsked("cloud:local"))
        app.syncs = true

        // Another device played it since, further or not, in the same chapter or not
        for ((at, play) in listOf<Pair<Double, () -> Unit>>(25_000.0 to { player.togglePlayPause() }, 50.0 to { press() })) {
            cloud["local"] = CloudPlay(at, playedAt = now + 60_000)
            assertEquals(listOf((at * 1000).toLong()), movedTo(play))
            assertTrue("saved as played here now: ${row("local").currentTime}", row("local").run { currentTime >= at && currentTime < at + 5_000 })
        }
        assertEquals("each play asked once", 2, timesAsked("cloud:local"))

        // It didn't: what the server has is this device's own last play, cut to the second, or older
        cloud["local"] = CloudPlay(at = 9_000.0, playedAt = row("local").lastPlayDate!!)
        assertEquals(emptyList<Long>(), movedTo())
        cloud["local"] = CloudPlay(at = 9_000.0, playedAt = now - 3_600_000)
        assertEquals(emptyList<Long>(), movedTo())

        // While the server is asked the book is about to play, and a pause takes that back
        cloud["local"] = CloudPlay(at = 9_000.0, playedAt = now + 60_000)
        hold("cloud:local")
        val afterPause = placesDuring {
            player.togglePlayPause()
            app.idle(200)
            assertTrue(player.isPlaying.value && !toldToPlay())
            press()
            answer("cloud:local")
        }
        assertFalse(player.isPlaying.value || toldToPlay())
        assertEquals("it isn't moved either", emptyList<Long>(), afterPause)

        // After a stop, a car's or a headset's, it isn't heard before the server has answered either
        listenTo(playing = true)
        press(KeyEvent.KEYCODE_MEDIA_STOP)
        assertFalse(toldToPlay())
        cloud["local"] = CloudPlay(at = 9_000.0, playedAt = now + 60_000)
        hold("cloud:local")
        assertEquals("after a stop", listOf(9_000_000L), placesDuring {
            player.togglePlayPause()
            app.idle(300)
            assertFalse("it's still asking", toldToPlay())
            answer("cloud:local")
        })
        pause()

        // A seek in that time is the listener's, and newer than any play the server has
        Thread.sleep(1_100)
        cloud["local"] = CloudPlay(at = 9_000.0, playedAt = now)
        Thread.sleep(1_100)
        hold("cloud:local")
        assertEquals(listOf(2_000_000L), placesDuring {
            player.togglePlayPause()
            app.idle(200)
            player.seekWholeBook(2_000_000)
            app.idle(200)
            answer("cloud:local")
            pause()
        })

        // The server says nothing for 2 seconds: it plays from here, and a late answer moves nothing
        cloud["local"] = CloudPlay(at = 9_000.0, playedAt = now + 60_000)
        hold("cloud:local")
        assertEquals(emptyList<Long>(), placesDuring {
            player.togglePlayPause()
            app.pass(1_500)
            assertFalse("still asking", toldToPlay())
            app.pass(700)
            app.idle(200)
            assertTrue("it plays", toldToPlay())
            answer("cloud:local")
            pause()
        })

        // Smart rewind counts from when that device stopped, just now or an hour ago, not from this one's older play
        smartRewind(true)
        for ((playedAt, back) in listOf(60_000 to 0L, -3_600_000 to 30_000L)) {
            player.currentItem.value!!.lastPlayDate = now - 7_200_000
            cloud["local"] = CloudPlay(at = 9_000.0, playedAt = now + playedAt)
            assertEquals("in one move", listOf(9_000_000 - back), movedTo())
        }
        smartRewind(false)

        // Played to its end here, and by nobody since: it starts again, from its first chapter. By somebody: there.
        for ((playedAt, at) in listOf(-3_600_000 to 0.0, 60_000 to 25_000.0)) {
            for (play in listOf<() -> Unit>({ player.togglePlayPause() }, { press(KeyEvent.KEYCODE_MEDIA_PLAY) })) {
                playToTheEnd()
                app.waitUntil("it ends") { app.service.real.playbackState == Player.STATE_ENDED && row("local").isFinished }
                app.idle(300)
                cloud["local"] = CloudPlay(at = 25_000.0, playedAt = now + playedAt)
                assertEquals(listOf((at * 1000).toLong()), placesDuring {
                    play()
                    app.waitUntil("it leaves its end") { app.service.real.playbackState != Player.STATE_ENDED }
                    waitUntilHeard()
                    pause()
                }.distinct())
                app.waitUntil("and isn't finished any more") { !row("local").isFinished }
            }
        }

        // Moved back by the listener while the server is asked, it doesn't start over
        playToTheEnd()
        app.waitUntil("it ends") { app.service.real.playbackState == Player.STATE_ENDED }
        app.idle(300)
        cloud["local"] = CloudPlay(at = 25_000.0, playedAt = now - 3_600_000)
        hold("cloud:local")
        assertEquals(listOf(35_000_000L), placesDuring {
            player.togglePlayPause()
            app.idle(200)
            player.seekWholeBook(35_000_000)
            app.idle(200)
            answer("cloud:local")
            pause()
        })

        // A sleep timer to the end of the chapter goes on to the end of the one it plays there
        cloud["local"] = CloudPlay(at = 5_000.0, playedAt = now + 60_000)
        SleepTimerManager.startTimerUntilEndOfChapter()
        player.togglePlayPause()
        app.waitUntil("it plays") { toldToPlay() }
        app.pass(1_500)
        assertTrue("it plays on", toldToPlay() && SleepTimerManager.isEndOfChapter.value)
        SleepTimerManager.stopTimer()

        // Another app has the sound for a moment: a play takes it back
        loseTheSound(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS, app.service.real.playbackSuppressionReason)
        app.service.session.player.play()
        app.idle(300)
        assertEquals(Player.PLAYBACK_SUPPRESSION_REASON_NONE, app.service.real.playbackSuppressionReason)
        pause()

        // Finished there: it starts over, as on iOS. Finished here, and played again there: it isn't finished any more.
        cloud["local"] = CloudPlay(at = 40_000.0, playedAt = now + 60_000, finished = true)
        assertEquals(listOf(0L), movedTo())
        runBlocking { app.database.libraryDao().setFinished("local", true, 39_999.5, 1.0) }
        player.currentItem.value!!.isFinished = true
        cloud["local"] = CloudPlay(at = 500.0, playedAt = now + 60_000)
        assertEquals(listOf(500_000L), movedTo())
        player.togglePlayPause()
        app.waitUntil("it plays") { toldToPlay() }
        waitUntilHeard()
        app.waitUntil("its row says so") { !row("local").isFinished }
        pause()

        // A volume goes on in another of its files
        cloud["volume"] = CloudPlay(at = 100.0, playedAt = now + 60_000)
        app.play("volume")
        app.waitUntil("the volume plays") { player.currentPlayable.value?.uuid == "volume" && toldToPlay() }
        pause()
        cloud["volume"] = CloudPlay(at = 2_500.0, playedAt = now + 120_000)
        assertEquals(listOf(2 * FILE + 500_000), movedTo())
    }
}
