package com.tortugapower.audiobookplayer.service

import com.tortugapower.audiobookplayer.database.entities.AccountEntity
import com.tortugapower.audiobookplayer.database.entities.AccountTier
import com.tortugapower.audiobookplayer.logic.PlaybackSettingsManager
import com.tortugapower.audiobookplayer.logic.StorageMonitor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A book that can't play: what's said, to whom, and what the next play does */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], instrumentedPackages = ["book.load.failure"]) // its own PlaybackManager (PlaybackTestApp)
class LoadFailureTest : BookLoadRig() {

    private fun waitUntilSaid() = app.waitUntil("it's said") { player.playbackError.value != null }
    private fun signOut() = runBlocking { app.database.accountDao().deleteAccount() }
    private fun signIn() = runBlocking {
        app.database.accountDao().saveAccount(AccountEntity(id = "1", email = "a@example.com", apiToken = "token", tier = AccountTier.PRO))
    }

    @Test fun aBookThatCannotPlaySaysSoOnlyToWhoWaitsForIt() {
        refused += "refused"
        signedOut += "signed-out"
        start(lastPlayed = null, streamed = listOf("not-streamed", "refused", "signed-out", "dropped")) {
            app.addDownloaded("ending", at = 1.0, seconds = 4)
            app.addDownloaded("first-time", at = 100.0, seconds = 40_000)
            addEmptyVolume("empty")
            app.addStreamed("elsewhere", at = 700.0, serverUrl = "https://elsewhere.example.com")
        }
        runBlocking { listOf("ending", "empty", "not-streamed", "local", "elsewhere", "first-time").forEachIndexed { i, uuid -> app.database.libraryDao().setOrderRank(uuid = uuid, rank = i) } }

        // Refused with nothing in the player: a play says so again. It played the next book in the list.
        signOut()
        app.play("not-streamed")
        waitUntilSaid()
        for (play in listOf<() -> Unit>({ player.togglePlayPause() }, { press() })) {
            player.clearPlaybackError()
            play()
            waitUntilSaid()
            app.idle(500)
            assertEquals("not-streamed", player.currentItem.value?.uuid)
            assertNull("nothing plays instead", app.loaded())
        }
        // Over one that plays, it's refused before that one is silenced: it plays on where it is, and doesn't go back
        listenTo(playing = true)
        player.clearPlaybackError()
        runBlocking { app.database.libraryDao().run { updateItem(getItemById("local")!!.copy(lastPlayDate = 0)) } }
        assertEquals(emptyList<Long>(), placesDuring {
            app.play("not-streamed")
            waitUntilSaid()
            app.idle(300)
        })
        assertTrue("and plays on", loadedToPlay("local"))
        assertFalse("nor counts as a book listened to", runBlocking { PlaybackSettingsManager.getAskReview(app.context).first() })
        signIn()
        player.clearPlaybackError()

        // Paused before its server answers, a book that then can't play fails quietly
        listenTo(playing = true)
        tapSlow("refused")
        player.togglePlayPause()
        answer("refused")
        app.waitUntil("it fails") { app.service.real.playerError != null }
        app.idle(300)
        assertNull("nothing is said", player.playbackError.value)
        // Played now, from a headset too, it's asked for again rather than tried on its dead link, and says so
        val times = timesAsked("refused")
        press()
        waitUntilSaid()
        assertTrue("its server is asked again", timesAsked("refused") > times)
        player.clearPlaybackError()

        // Nothing to play in it: the book before is back, and plays on if it was playing
        for (playing in listOf(true, false)) {
            listenTo(playing)
            app.play("empty")
            waitUntilSaid()
            app.idle(500)
            assertEquals("local", player.currentItem.value?.uuid)
            assertEquals("the book before, playing: $playing", playing, loadedToPlay("local") && player.isPlaying.value)
            assertFalse("its place is the player's again", player.isTransitioning.value)
            player.clearPlaybackError()
        }

        // Another one was tapped first, and left for it: what the book before did is from before both
        listenTo(playing = false)
        tapSlow("refused")
        app.play("empty")
        waitUntilSaid()
        app.idle(500)
        player.clearPlaybackError()
        assertLoadedPaused("two books that come to nothing, over a paused one", "local")
        letAnswer("refused")

        // The book before fails while the other one is looked for, which then comes to nothing: it says so once it's back,
        // and played again it's asked for again
        app.play("dropped")
        app.waitUntil("it plays") { loadedToPlay("dropped") }
        refused += "dropped"
        fileDelay = 1_500
        app.service.real.run { stop(); prepare() } // its stream breaks off
        hold("empty")
        app.play("empty")
        app.waitUntil("its stream fails") { app.service.real.playerError != null }
        app.idle(300)
        assertNull("not while another one is looked for", player.playbackError.value)
        fileDelay = 0
        letAnswer("empty")
        waitUntilSaid()
        app.idle(500)
        assertEquals("dropped", player.currentItem.value?.uuid)
        assertFalse(player.isPlaying.value || toldToPlay())
        refused -= "dropped"
        player.clearPlaybackError()
        val asked = timesAsked("dropped")
        player.togglePlayPause()
        app.waitUntil("it plays") { loadedToPlay("dropped") }
        assertEquals("its server is asked again", asked + 1, timesAsked("dropped"))

        // Another device's last book, which this phone can't play: nobody asked for it here
        listenTo(playing = false)
        hold("empty")
        player.syncLastPlayed(app.context, row("empty"))
        app.waitUntil("it's shown") { player.currentItem.value?.uuid == "empty" }
        answer("empty")
        app.waitUntil("and given up") { player.currentItem.value?.uuid == "local" }
        assertLoadedPaused("a book that can't play, from a sync", "local")

        // One from a media server this phone isn't connected to says which, however the book got here
        runBlocking { player.syncLastPlayed(app.context, app.database.libraryDao().getItemById("elsewhere")!!) }
        app.waitUntil("it's in the player, silent") { app.loaded() == "elsewhere" }
        app.idle(500)
        assertNull(player.missingExternalServer.value)
        player.togglePlayPause()
        app.waitUntil("it asks to connect the server") { player.missingExternalServer.value != null }
        assertNull("and says nothing else", player.playbackError.value)
        player.clearMissingExternalServer()

        // Two taps leave one load, which knows its server's session is over
        listenTo(playing = true)
        tapSlow("signed-out")
        app.play("signed-out")
        answer("signed-out")
        app.waitUntil("it asks to sign in") { player.expiredStream.value != null }
        assertNull(player.playbackError.value)
        player.clearExpiredStream()

        // The phone's storage fills up during a load. With room again, the book loads on the next play.
        listenTo(playing = false)
        app.diskIsFull = true
        app.play("first-time")
        app.waitUntil("it can't be loaded") { StorageMonitor.isCritical }
        app.idle(300)
        assertFalse("nor is it about to play", player.isPlaying.value)
        app.diskIsFull = false
        StorageMonitor.refresh(app.context)
        app.idle(300)
        player.togglePlayPause()
        app.waitUntil("it plays") { loadedToPlay("first-time") }

        // The next book can't play, after one that ended: said once, not each time the alert is closed
        app.play("ending")
        app.waitUntil("it plays") { loadedToPlay("ending") }
        playToTheEnd()
        waitUntilSaid()
        var said = 0
        app.idle(2_000) { if (player.playbackError.value != null) { said++; player.clearPlaybackError() }; false }
        assertEquals(1, said)
        assertFalse(player.isPlaying.value)
        assertNotNull(player.currentItem.value)
    }
}
