package com.tortugapower.audiobookplayer.service

import com.tortugapower.audiobookplayer.logic.PlaybackManager
import com.tortugapower.audiobookplayer.logic.PlaybackSettingsManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A book opened on this device after another one played it: it starts where that one stopped ([PlayTimeCheckTest]) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], instrumentedPackages = ["play.time.check.load"]) // its own PlaybackManager (PlaybackTestApp)
class PlayTimeCheckLoadTest : BookLoadRig() {

    private val now get() = System.currentTimeMillis()

    /** Where [uuid] starts when it's opened with [open] */
    private fun startOf(uuid: String, open: () -> Unit = { app.play(uuid) }): List<Long> = placesDuring {
        open()
        // By the book, not by the player's item: a volume's is one of its files
        app.waitUntil("$uuid plays") { player.currentPlayable.value?.uuid == uuid && toldToPlay() }
        waitUntilHeard()
        PlaybackManager.pause()
        app.idle(300)
    }.distinct()

    @Test fun aBookOpenedStartsAtTheNewestPlayOfAnyDevice() {
        app.syncs = true
        start(lastPlayed = null, streamed = listOf("streamed", "in-the-cloud", "silent", "late", "loaded-in-silence")) {
            app.addDownloaded("downloaded", at = 100.0, seconds = 40_000)
            app.addDownloaded("rewound", at = 100.0, seconds = 40_000)
            app.addDownloaded("ending", at = 1.0, seconds = 4)
            app.addDownloaded("next", at = 100.0, seconds = 40_000)
            app.addDownloaded("finished", at = 39_000.0, seconds = 40_000)
            addVolume("volume", files = 3, seconds = 1_000)
            runBlocking {
                app.database.libraryDao().run {
                    updateItem(getItemById("finished")!!.copy(isFinished = true, lastPlayDate = now - 7_200_000))
                    for (uuid in listOf("late", "loaded-in-silence")) updateItem(getItemById(uuid)!!.copy(lastPlayDate = now - 7_200_000))
                    deleteExternalResource("in-the-cloud", "audiobookshelf") // only BookPlayer's cloud has it
                    listOf("ending", "next", "local").forEachIndexed { i, uuid -> setOrderRank(uuid = uuid, rank = 100 + i) }
                }
            }
        }
        listOf("downloaded" to 20_000.0, "rewound" to 30_000.0, "streamed" to 300.0, "in-the-cloud" to 200.0, "silent" to 300.0, "late" to 300.0, "loaded-in-silence" to 300.0, "volume" to 2_500.0, "next" to 7_000.0)
            .forEach { (uuid, at) -> cloud[uuid] = CloudPlay(at, playedAt = now - 3_600_000) }

        smartRewind(false)
        autoplay(false)
        listenTo(playing = false)

        assertEquals("downloaded", listOf(20_000_000L), startOf("downloaded"))
        smartRewind(true) // from when that device stopped, long ago
        assertEquals("rewound", listOf(29_970_000L), startOf("rewound"))
        smartRewind(false)
        assertEquals("from its media server", listOf(300_000L), startOf("streamed"))
        assertEquals("in another of its files", listOf(2 * FILE + 500_000), startOf("volume"))
        assertEquals("from the cloud", listOf(200_000L), startOf("in-the-cloud"))
        for (uuid in listOf("downloaded", "streamed", "volume", "in-the-cloud")) {
            assertEquals("$uuid: one request", 1, timesAsked("cloud:$uuid"))
        }
        assertTrue("the place is this device's now", row("downloaded").run { currentTime >= 20_000 && lastPlayDate!! > now - 600_000 })

        // This one played it last: a listing older than that play may have written its row since, but not the player's copy
        val left = row("in-the-cloud").currentTime
        cloud["in-the-cloud"] = CloudPlay(at = left, playedAt = row("in-the-cloud").lastPlayDate!!)
        runBlocking { app.database.libraryDao().run { updateItem(getItemById("in-the-cloud")!!.copy(currentTime = 1.0, lastPlayDate = now - 7_200_000)) } }
        startOf("downloaded")
        assertEquals("the server still has it", listOf((left * 1000).toLong()), startOf("in-the-cloud"))

        // Finished here, played again there: it goes on there. Finished there too: it starts over.
        cloud["finished"] = CloudPlay(at = 600.0, playedAt = now - 3_600_000)
        assertEquals(listOf(600_000L), startOf("finished"))
        app.waitUntil("not finished any more") { !row("finished").isFinished }
        startOf("downloaded")
        cloud["finished"] = CloudPlay(at = 40_000.0, playedAt = now + 60_000, finished = true)
        assertEquals(listOf(0L), startOf("finished"))

        // A load nobody waits for asks nothing. Played while it loads, it does.
        startOf("downloaded")
        player.syncLastPlayed(app.context, row("next"))
        app.waitUntil("it's loaded") { app.loaded() == "next" }
        app.idle(300)
        assertEquals(0, timesAsked("cloud:next"))
        startOf("downloaded")
        assertEquals(listOf(300_000L), startOf("silent") {
            hold("silent")
            player.syncLastPlayed(app.context, row("silent"))
            app.waitUntil("its server is asked") { timesAsked("silent") > 0 }
            player.togglePlayPause()
            answer("silent")
        })

        // Played while the server is silent, and paused before it's heard: this device hasn't played it, though it went back
        // for that, so the next play still goes on from the other one's
        smartRewind(true)
        fileDelay = 3_000
        for ((uuid, play) in listOf<Pair<String, () -> Unit>>(
            "late" to { app.play("late") },
            "loaded-in-silence" to {
                player.syncLastPlayed(app.context, row("loaded-in-silence"))
                app.waitUntil("it's in the player") { app.loaded() == "loaded-in-silence" }
                player.togglePlayPause()
            },
        )) {
            hold("cloud:$uuid")
            play()
            app.pass(2_300)
            app.waitUntil("it's told to play, from here") { app.loaded() == uuid && toldToPlay() }
            PlaybackManager.pause()
            app.idle(300)
            letAnswer("cloud:$uuid")
            assertEquals(uuid, listOf(270_000L), placesDuring {
                player.togglePlayPause()
                app.waitUntil("it plays") { toldToPlay() }
            })
            PlaybackManager.pause()
            app.idle(300)
        }
        fileDelay = 0
        smartRewind(false)

        // Autoplay going on to the next book asks too
        autoplay(true)
        app.play("ending")
        app.waitUntil("the first plays") { loadedToPlay("ending") }
        assertEquals("next", 7_000_000L, startOf("next") { playToTheEnd() }.last())
        assertFalse(player.isPlaying.value)

        // The next one was listened to its end there: with finished books not restarted, the one after it plays
        runBlocking { PlaybackSettingsManager.setAutoplayRestartFinished(app.context, false) }
        cloud["next"] = CloudPlay(at = 40_000.0, playedAt = now + 60_000, finished = true)
        app.play("ending")
        app.waitUntil("the first plays") { loadedToPlay("ending") }
        playToTheEnd()
        app.waitUntil("the third plays") { loadedToPlay("local") }
    }
}
