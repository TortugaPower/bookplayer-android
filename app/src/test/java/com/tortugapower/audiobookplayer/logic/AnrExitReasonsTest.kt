package com.tortugapower.audiobookplayer.logic

import io.sentry.Hint
import io.sentry.NoOpLogger
import io.sentry.SentryEvent
import io.sentry.android.core.AnrV2Integration
import io.sentry.util.HintUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** An ANR Sentry reports from a past exit carries Android's reason for it; any other event goes untouched. */
class AnrExitReasonsTest {

    private val fgsDescription =
        "Context.startForegroundService() did not then call Service.startForeground(): ServiceRecord{1 u0 x/.S}"

    private fun anrHint(timestamp: Long): Hint =
        HintUtils.createWithTypeCheckHint(AnrV2Integration.AnrV2Hint(0, NoOpLogger.getInstance(), timestamp, false, true))

    @Test
    fun kindNamesEachReasonActivityManagerWrites() {
        assertEquals("fgs_start", AnrExitReasons.kind(fgsDescription))
        assertEquals("service", AnrExitReasons.kind("executing service com.x/.SyncService"))
        assertEquals("broadcast", AnrExitReasons.kind("Broadcast of Intent { act=android.intent.action.MEDIA_BUTTON }"))
        assertEquals("input", AnrExitReasons.kind("Input dispatching timed out (Waiting to send key event)"))
        assertEquals("provider", AnrExitReasons.kind("ContentProvider not responding"))
        assertEquals("job", AnrExitReasons.kind("No response to onStopJob"))
        assertEquals("other", AnrExitReasons.kind("something new"))
        assertEquals("unknown", AnrExitReasons.kind(null))
    }

    /** As recorded on Android 16 and 17, killed silently ("bg anr") or closed from the dialog ("user request …") */
    @Test
    fun kindReadsTheCauseAfterHowTheProcessWasKilled() {
        val broadcast = "bg anr: Broadcast of Intent { flg=0x10400010 cmp=x/.R (has extras) }"

        assertEquals("broadcast", AnrExitReasons.kind(broadcast))
        assertEquals("broadcast", AnrExitReasons.kind("[BROADCAST OF INTENT ANR] $broadcast"))
        assertEquals("fgs_start", AnrExitReasons.kind("user request after error: $fgsDescription"))
        assertEquals("other", AnrExitReasons.kind("bg anr: something new"))
    }

    @Test
    fun anAnrWhoseCauseAndroid11And12KeepFromTheAppIsUnknown_notAnotherKind() {
        assertEquals("unknown", AnrExitReasons.kind("bg anr"))
        assertEquals("unknown", AnrExitReasons.kind("user request after error"))
    }

    @Test
    fun anAnrEventGetsTheReasonOfTheExitWithItsTimestamp() {
        val exits = listOf(AnrExitReasons.Exit(100, "executing service a"), AnrExitReasons.Exit(200, fgsDescription))
        val event = AnrExitReasons.enrich(SentryEvent(), anrHint(200)) { exits }

        assertEquals("fgs_start", event.getTag(AnrExitReasons.TAG_REASON))
        assertEquals(mapOf("description" to fgsDescription), event.contexts[AnrExitReasons.CONTEXT_KEY])
    }

    @Test
    fun anAnrWhoseExitIsGoneIsTaggedUnknown() {
        val event = AnrExitReasons.enrich(SentryEvent(), anrHint(300)) { emptyList() }

        assertEquals("unknown", event.getTag(AnrExitReasons.TAG_REASON))
        assertNull(event.contexts[AnrExitReasons.CONTEXT_KEY])
    }

    @Test
    fun anyOtherEventIsUntouched_andTheExitsAreNotRead() {
        val event = AnrExitReasons.enrich(SentryEvent(), Hint()) { error("read") }

        assertNull(event.getTag(AnrExitReasons.TAG_REASON))
    }
}
