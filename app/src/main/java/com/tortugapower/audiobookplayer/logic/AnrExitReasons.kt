package com.tortugapower.audiobookplayer.logic

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import io.sentry.Hint
import io.sentry.SentryEvent
import io.sentry.android.core.AnrV2Integration
import io.sentry.util.HintUtils

/**
 * Adds Android's own reason to the ANRs Sentry reports from a past process's exit (`ApplicationExitInfo`).
 *
 * Sentry reads only the exit's thread dump, never its description ("Context.startForegroundService() did not then
 * call Service.startForeground()", "executing service …", "Broadcast of Intent …"). An ANR whose main thread was idle
 * when the dump was taken then says nothing of its cause, and Sentry groups them all as one issue
 * (ANDROID-BOOKPLAYER-33: the main thread in `nativePollOnce` in every event). The description is found by
 * the exit's timestamp, which Sentry's hint carries, and goes on the event as the `anr.reason` tag (a short kind, to
 * filter and count the events by cause) and the full text in the `anr` context.
 *
 * Android writes the cause into the description from Android 13 on ("bg anr: Broadcast of Intent …"). Android 11 and
 * 12 keep it from the app and write only how the process was killed ("bg anr"), so those ANRs are tagged `unknown`.
 */
object AnrExitReasons {

    /** An ANR exit as ActivityManager records it: its time and description */
    data class Exit(val timestamp: Long, val description: String?)

    /** The tag naming the reason's kind */
    const val TAG_REASON = "anr.reason"

    /** The context holding the full description */
    const val CONTEXT_KEY = "anr"

    /** How ActivityManager says it killed the process, before the cause: all of the description on Android 11 and 12 */
    private val WITHOUT_CAUSE = setOf("bg anr", "user request after error")

    /** The description of the ANR exit at [timestamp], if one of [exits] is it */
    fun descriptionAt(exits: List<Exit>, timestamp: Long): String? =
        exits.firstOrNull { it.timestamp == timestamp }?.description

    /**
     * A short name for the kind of ANR [description] reports, from the texts ActivityManager writes (AOSP
     * `TimeoutRecord`): the obligation of a foreground service start, a service callback, a broadcast, input, a
     * content provider, a job, or `other`; `unknown` when it names no cause.
     */
    fun kind(description: String?): String {
        val text = description?.takeUnless { it in WITHOUT_CAUSE } ?: return "unknown"
        return when {
            text.contains("startForegroundService") -> "fgs_start"
            text.contains("executing service") -> "service"
            text.contains("Broadcast of") -> "broadcast"
            text.contains("Input dispatching timed out") -> "input"
            text.contains("ContentProvider") -> "provider"
            text.contains("onStartJob") || text.contains("onStopJob") || text.contains("JobService") -> "job"
            else -> "other"
        }
    }

    /** Tags an ANR [event] Sentry built from a past exit with that exit's reason; any other event goes untouched */
    fun enrich(event: SentryEvent, hint: Hint, exits: () -> List<Exit>): SentryEvent {
        val anr = HintUtils.getSentrySdkHint(hint) as? AnrV2Integration.AnrV2Hint ?: return event
        val timestamp = anr.timestamp() ?: return event
        val description = descriptionAt(exits(), timestamp)
        event.setTag(TAG_REASON, kind(description))
        if (description != null) {
            event.contexts.put(CONTEXT_KEY, mapOf("description" to description))
        }
        return event
    }

    /** The ANR exits ActivityManager still holds for this app (Android 11+: none before, nor Sentry's ANR events) */
    fun recorded(context: Context): List<Exit> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return try {
            context.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(null, 0, 0)
                .orEmpty()
                .filter { it.reason == ApplicationExitInfo.REASON_ANR }
                .map { Exit(it.timestamp, it.description) }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
