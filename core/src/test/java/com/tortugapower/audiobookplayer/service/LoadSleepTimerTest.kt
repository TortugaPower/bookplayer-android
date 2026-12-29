package com.tortugapower.audiobookplayer.service

import com.tortugapower.audiobookplayer.database.entities.ChapterEntity
import com.tortugapower.audiobookplayer.logic.PlaybackSettingsManager
import com.tortugapower.audiobookplayer.logic.SleepTimerManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Auto Sleep Timer setting: the last timer starts again when the user plays, another book included, as on iOS */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], instrumentedPackages = ["book.load.sleeptimer"]) // its own PlaybackManager (PlaybackTestApp)
class LoadSleepTimerTest : BookLoadRig() {

    private fun remember(seconds: Int) {
        SleepTimerManager.stopTimer()
        app.idle(200)
        runBlocking { PlaybackSettingsManager.setLastEnabledSleepTimer(app.context, seconds) }
        app.idle(200)
    }

    /** Another device played it on, or back */
    private fun moveTo(uuid: String, seconds: Double) =
        runBlocking { app.database.libraryDao().run { updateItem(getItemById(uuid)!!.copy(currentTime = seconds)) } }

    private fun assertStarts(what: String, starts: Boolean) {
        app.idle(300)
        if (starts) assertTrue(what, SleepTimerManager.isActive.value) else assertFalse(what, SleepTimerManager.isActive.value)
    }

    @Test fun theLastTimerStartsWithTheUsersPlays() {
        start(lastPlayed = null, streamed = listOf("tapped", "synced", "next", "moved")) {
            app.addDownloaded("ending", at = 1.0, seconds = 4)
            app.addDownloaded("chaptered", at = 35_000.0, seconds = 40_000)
        }
        runBlocking {
            PlaybackSettingsManager.setAutoSleepTimer(app.context, true)
            app.repository.replaceChaptersForBook("chaptered", (0..3).map {
                ChapterEntity(bookUuid = "chaptered", title = "$it", start = it * 10_000.0, duration = 10_000.0, index = it)
            })
            app.repository.replaceChaptersForBook("moved", listOf(
                ChapterEntity(bookUuid = "moved", title = "0", start = 0.0, duration = 990.0, index = 0),
                ChapterEntity(bookUuid = "moved", title = "1", start = 990.0, duration = 10.0, index = 1),
            ))
            listOf("ending", "next", "local", "chaptered").forEachIndexed { i, uuid -> app.database.libraryDao().setOrderRank(uuid = uuid, rank = i) }
        }

        // To the end of the chapter, with no book in the player to take one from yet
        remember(PlaybackSettingsManager.SLEEP_TIMER_END_OF_CHAPTER)
        listenTo(playing = true)
        assertStarts("the first book", true)
        assertTrue(SleepTimerManager.isEndOfChapter.value && player.isPlaying.value)

        // The same book from another place: to the end of the chapter it plays now, not of the one it was in
        app.play("chaptered")
        app.waitUntil("its last chapter plays") { loadedToPlay("chaptered") }
        player.pause()
        app.idle(300)
        remember(PlaybackSettingsManager.SLEEP_TIMER_END_OF_CHAPTER)
        moveTo("chaptered", 1.0)
        app.play("chaptered")
        app.waitUntil("its first one does") { loadedToPlay("chaptered") && player.currentWholeBookMs() < 10_000_000 }
        app.pass(2_500)
        assertTrue("it plays on", toldToPlay() && SleepTimerManager.isEndOfChapter.value)

        // Nor is the timer over before that book is there, however long its server takes
        listenTo(playing = false)
        moveTo("moved", 995.0)
        player.syncLastPlayed(app.context, row("moved"))
        app.waitUntil("its last chapter is loaded") { app.loaded() == "moved" }
        remember(PlaybackSettingsManager.SLEEP_TIMER_END_OF_CHAPTER)
        moveTo("moved", 1.0)
        tapSlow("moved")
        app.pass(2_500)
        letAnswer("moved")
        app.waitUntil("its first one plays") { loadedToPlay("moved") && player.currentWholeBookMs() < 990_000 }
        app.pass(1_500)
        assertTrue("it plays to that one's end", toldToPlay() || player.currentWholeBookMs() >= 990_000)

        remember(1_800)
        tapSlow("tapped")
        assertStarts("another book, at the tap", true)
        app.pass(1_200)
        val left = SleepTimerManager.remainingMillis.value
        assertTrue("$left", left < 1_800_000)
        app.play("tapped")
        answer("tapped")
        assertTrue("a second tap doesn't start it over", SleepTimerManager.remainingMillis.value <= left)

        listenTo(playing = false)
        remember(1_800)
        player.syncLastPlayed(app.context, row("synced"))
        app.waitUntil("another device's book is loaded") { app.loaded() == "synced" }
        assertStarts("nobody played it", false)
        press()
        assertStarts("now somebody did", true)

        // Played by the player alone from here on, so that nothing the user does starts the timer
        listenTo(playing = false)
        hold("next")
        app.play("ending")
        player.pause()
        app.waitUntil("it's loaded, paused") { app.loaded() == "ending" && !toldToPlay() }
        remember(1_800)
        assertStarts("not yet", false)
        playToTheEnd()
        app.waitUntil("the next book follows by itself") { player.currentItem.value?.uuid == "next" }
        answer("next")
        assertTrue(loadedToPlay("next"))
        assertStarts("the user didn't play it", false)
    }
}
