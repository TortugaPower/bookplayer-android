package com.tortugapower.audiobookplayer.service

import com.tortugapower.audiobookplayer.logic.PlaybackManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A book on a slow server is the current one for seconds before the player has it, which holds the book before.
 * Its position was saved as the new book's, which lost where the user was.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BookLoadPositionTest : BookLoadRig() {

    @Test fun aPositionIsOnlyEverSavedToTheBookThePlayerHolds() {
        listOf("last", "slow", "next", "left", "left-in-car", "unloaded", "broken/file", "after-broken").forEach(::hold)
        refused += "broken"
        start(
            lastPlayed = "last",
            streamed = listOf("last", "slow", "next", "left", "left-in-car", "unloaded", "broken", "after-broken", "no-account"),
        ) { app.addDownloaded("ending", at = 2.0, seconds = 4) }

        // The app opens on a streamed book whose server is slow, and the user taps another meanwhile
        play("local")
        waitUntil("the tapped book plays") { isPlaying("local") }
        answer("last")
        assertEquals("the book restored at launch doesn't replace the tapped one", "local", loaded())
        assertEquals("local", PlaybackManager.currentItem.value?.uuid)

        // Another book on the slow server is tapped, and the one before is skipped forward
        play("slow")
        skipForward()
        val left = PlaybackManager.currentWholeBookMs() / 1000.0
        PlaybackManager.seekTo(0) // "Jump to start" on the player screen, which shows the loading book
        idle(300)
        assertEquals("the loading book keeps its place", 700.0, saved("slow"), 0.0)
        assertNull("and has no position in the player yet", PlaybackManager.loadedPositionSeconds())
        assertTrue("so the player screen keeps showing its saved one", PlaybackManager.isTransitioning.value)
        letAnswer("slow")
        waitUntil("it plays from its place") { isPlaying("slow") }
        idle(300)
        assertTrue("and the one before is saved where it was left, $left: ${saved("local")}", saved("local") >= left)
        PlaybackManager.pause()
        idle(300)
        assertTrue("${saved("slow")}", saved("slow") in 700.0..950.0)

        // The book playing would end while the next one, already tapped, loads: it stops at the tap
        play("ending")
        waitUntil("it plays") { isPlaying("ending") }
        play("next")
        app.pass(2_500) // it had 2 s left
        assertFalse("the one before stopped", app.service.real.playWhenReady)
        assertFalse(runBlocking { app.repository.getItemById("ending")!!.isFinished })
        assertEquals("the tapped book stays the next one", "next", PlaybackManager.currentItem.value?.uuid)
        assertTrue("and still about to play", PlaybackManager.isPlaying.value)
        letAnswer("next")
        waitUntil("and plays") { isPlaying("next") }
        PlaybackManager.pause()

        // A slow book the user leaves for another one. A sync's last played book, silent, doesn't count as leaving it.
        play("left")
        PlaybackManager.syncLastPlayed(app.context, runBlocking { app.repository.getItemById("ending")!! })
        idle(300)
        assertEquals("the sync doesn't replace the tapped book", "left", PlaybackManager.currentItem.value?.uuid)
        play("local")
        waitUntil("the second book plays") { isPlaying("local") }
        answer("left")
        assertEquals("the book left behind doesn't take the player back", "local", loaded())
        assertEquals("local", PlaybackManager.currentItem.value?.uuid)

        // In the car a book is picked by its path. A row can be older than the library: its book is gone since.
        val listenedTo = PlaybackManager.currentWholeBookMs()
        pickInTheCar("gone.wav")
        idle(300)
        assertEquals("the book playing plays on", "local", loaded())
        assertTrue("from where it was", PlaybackManager.currentWholeBookMs() >= listenedTo)

        // A slow book picked there is left for another pick, then a slow one for none (its file is being deleted)
        pickInTheCar("left-in-car.m4b")
        waitUntil("it's the current one") { PlaybackManager.currentItem.value?.uuid == "left-in-car" }
        pickInTheCar("local.wav")
        waitUntil("the second one is") { PlaybackManager.currentItem.value?.uuid == "local" }
        answer("left-in-car")
        assertEquals("the first doesn't take the player back", "local", loaded())
        assertEquals("local", PlaybackManager.currentItem.value?.uuid)
        play("unloaded")
        PlaybackManager.stopAndUnloadCurrentItem(app.context)
        answer("unloaded")
        assertNull("${loaded()}", PlaybackManager.currentItem.value)
        play("local")
        waitUntil("the downloaded book plays") { isPlaying("local") }

        // The book playing fails while the next one, already tapped, loads: the app hears of it right after the tap
        play("broken")
        waitUntil("it's in the player") { loaded() == "broken" }
        letAnswer("broken/file")
        app.passBehindTheApp(500) // on a slow machine it can come later, which is fine too
        play("after-broken")
        waitUntil("it fails") { app.service.real.playerError != null }
        idle(300)
        assertNull("nothing is said about the next one", PlaybackManager.playbackError.value)
        assertTrue("which is still about to play", PlaybackManager.isPlaying.value)
        letAnswer("after-broken")
        waitUntil("and does") { isPlaying("after-broken") }

        // A streamed book is refused without a subscription: the one before stays, as it was
        play("local")
        waitUntil("the downloaded book plays") { isPlaying("local") }
        runBlocking { app.database.accountDao().deleteAccount() }
        play("no-account")
        waitUntil("it says so") { PlaybackManager.playbackError.value != null }
        idle(300)
        assertEquals("local", PlaybackManager.currentItem.value?.uuid)
        assertTrue("the player still plays it, and says so", PlaybackManager.isPlaying.value)
        val before = saved("local")
        skipForward()
        assertEquals("the refused book keeps its place", 700.0, saved("no-account"), 0.0)
        assertTrue("the one playing goes on being saved: $before to ${saved("local")}", saved("local") >= before + 25)
    }

    private fun play(uuid: String) = app.play(uuid)
    private fun pickInTheCar(path: String) = PlaybackManager.playItemByPath(app.context, path, showPlayer = false)
    private fun isPlaying(uuid: String) = app.isPlaying(uuid)
    private fun loaded() = app.loaded()
    private fun saved(uuid: String) = app.saved(uuid)
    private fun idle(ms: Long) = app.idle(ms)
    private fun waitUntil(what: String, condition: () -> Boolean) = app.waitUntil(what, condition)

    /** Skips the book in the player from its notification, and gives its save the time to land */
    private fun skipForward() {
        idle(300)
        PlaybackManager.player!!.run { seekTo(currentPosition + 30_000) }
        idle(1_000)
    }
}
