package com.tortugapower.audiobookplayer.logic

import android.content.Intent

/**
 * Whether the playback service must call startForeground itself for a start command (Background ANR, Sentry
 * ANDROID-BOOKPLAYER-35 / -W, Android 11 only).
 *
 * Below Android 12, media3 registers the playback service as the session's media button receiver through
 * `PendingIntent.getForegroundService` (MediaSessionLegacyStub). When Android kills the process in the background
 * (low-memory devices do, often), the system keeps that PendingIntent as the last media button receiver, and the
 * next media button (a headset or car; a pause on disconnect, often) starts the service with
 * startForegroundService. media3 only calls startForeground once playback starts, so a key that doesn't start it
 * (a pause) left the obligation unmet: Android declared an ANR 10 s later ("Context.startForegroundService() did
 * not then call Service.startForeground()") and killed the process. From Android 12 media3 registers no such
 * PendingIntent.
 *
 * So below Android 12 a media button start command meets the obligation at once, unless the service is in the
 * foreground already (playing): a demotion there would stop playback's foreground. [isForeground] is a binder call,
 * asked only for such a start.
 */
object MediaButtonStart {
    /** The first API level whose media3 session doesn't restart the service through a foreground PendingIntent */
    const val FIRST_SDK_WITHOUT_RESTART = 31

    fun mustPromote(sdkInt: Int, action: String?, isForeground: () -> Boolean): Boolean =
        sdkInt < FIRST_SDK_WITHOUT_RESTART && action == Intent.ACTION_MEDIA_BUTTON && !isForeground()
}
