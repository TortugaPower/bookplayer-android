package com.tortugapower.audiobookplayer.logic

import androidx.media3.common.Player

/**
 * The `fgs` breadcrumbs that say why the playback service was out of the foreground when Android refused its
 * promotion (ANDROID-BOOKPLAYER-31): who sent a play or pause, and when media3 let the foreground go. A refusal
 * means a resume no gesture stands behind reached a service no longer in the foreground; the reports so far carry
 * neither the resume's source (no watch command in them, so not only the watch) nor the moment the foreground went
 * (often well inside media3's 10 minutes). Package names only: nothing about the user or the book.
 */
object PlaybackForegroundTrail {

    /** A controller's play or pause ([playPause]: its commands held play/pause), named after its [packageName]; null for anything else */
    fun controllerCommand(packageName: String, playPause: Boolean, playWhenReady: Boolean): String? {
        if (!playPause) return null
        return "${if (playWhenReady) "play" else "pause"} from $packageName"
    }

    /**
     * media3 no longer requiring the foreground ([wasRequired] → ![required]): it demotes the service right after.
     * Null when nothing changed, or when media3 requires the foreground again (the promotion has its own breadcrumb).
     */
    fun foregroundChange(wasRequired: Boolean, required: Boolean, playWhenReady: Boolean, playbackState: Int): String? {
        if (!wasRequired || required) return null
        return "media3 leaves the foreground (playWhenReady=$playWhenReady, state=${stateName(playbackState)})"
    }

    private fun stateName(playbackState: Int): String = when (playbackState) {
        Player.STATE_IDLE -> "idle"
        Player.STATE_BUFFERING -> "buffering"
        Player.STATE_READY -> "ready"
        Player.STATE_ENDED -> "ended"
        else -> playbackState.toString()
    }
}
