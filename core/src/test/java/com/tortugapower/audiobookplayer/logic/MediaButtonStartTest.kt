package com.tortugapower.audiobookplayer.logic

import android.content.Intent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaButtonStartTest {

    @Test
    fun `below Android 12, a media button start outside the foreground meets the obligation`() {
        assertTrue(MediaButtonStart.mustPromote(sdkInt = 30, action = Intent.ACTION_MEDIA_BUTTON, isForeground = { false }))
        assertTrue(MediaButtonStart.mustPromote(sdkInt = 28, action = Intent.ACTION_MEDIA_BUTTON, isForeground = { false }))
    }

    @Test
    fun `playing in the foreground already, nothing is promoted (or demoted)`() {
        assertFalse(MediaButtonStart.mustPromote(sdkInt = 30, action = Intent.ACTION_MEDIA_BUTTON, isForeground = { true }))
    }

    @Test
    fun `from Android 12 media3 doesn't restart the service through a media button`() {
        assertFalse(MediaButtonStart.mustPromote(sdkInt = 31, action = Intent.ACTION_MEDIA_BUTTON, isForeground = { false }))
        assertFalse(MediaButtonStart.mustPromote(sdkInt = 35, action = Intent.ACTION_MEDIA_BUTTON, isForeground = { false }))
    }

    @Test
    fun `whether the service is foreground is only asked for a media button start below Android 12`() {
        val neverAsked = { throw AssertionError("asked") }
        assertFalse(MediaButtonStart.mustPromote(sdkInt = 35, action = Intent.ACTION_MEDIA_BUTTON, isForeground = neverAsked))
        assertFalse(MediaButtonStart.mustPromote(sdkInt = 30, action = null, isForeground = neverAsked))
    }

    @Test
    fun `other start commands are media3's`() {
        assertFalse(MediaButtonStart.mustPromote(sdkInt = 30, action = null, isForeground = { false }))
        assertFalse(MediaButtonStart.mustPromote(sdkInt = 30, action = "androidx.media3.session.CUSTOM_NOTIFICATION_ACTION", isForeground = { false }))
    }
}
