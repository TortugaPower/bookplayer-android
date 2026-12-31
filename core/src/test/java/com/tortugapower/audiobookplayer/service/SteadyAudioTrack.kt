package com.tortugapower.audiobookplayer.service

import android.media.AudioTrack
import android.os.SystemClock
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAudioTrack

/**
 * Sound that plays at its own speed by the app's clock, which only a test moves. Robolectric's has played whatever it's
 * given at once: a book jumped 131 s ahead between two looks at it, a short one ended, and the player ran dry and waited for
 * good. Every test of this package has it (`robolectric.properties`).
 */
@Implements(AudioTrack::class)
class SteadyAudioTrack : ShadowAudioTrack() {
    @RealObject private lateinit var track: AudioTrack

    private var playedMs = 0L
    private var playingSince: Long? = null

    /** Frames; as much as was written, at most */
    @Implementation
    public override fun getPlaybackHeadPosition(): Int {
        val ms = playedMs + (playingSince?.let { SystemClock.uptimeMillis() - it } ?: 0)
        return minOf(ms * track.sampleRate / 1_000, super.getPlaybackHeadPosition().toLong()).toInt()
    }

    @Implementation
    public override fun play() {
        super.play()
        if (playingSince == null) playingSince = SystemClock.uptimeMillis()
    }

    @Implementation
    fun pause() {
        Shadow.directlyOn(track, AudioTrack::class.java).pause()
        hold()
    }

    @Implementation
    fun stop() {
        Shadow.directlyOn(track, AudioTrack::class.java).stop()
        hold()
    }

    @Implementation
    public override fun flush() {
        super.flush()
        playedMs = 0
        playingSince = playingSince?.let { SystemClock.uptimeMillis() }
    }

    private fun hold() {
        playingSince?.let { playedMs += SystemClock.uptimeMillis() - it }
        playingSince = null
    }
}
