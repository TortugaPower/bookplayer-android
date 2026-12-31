package com.tortugapower.audiobookplayer.service

import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.Tracks
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.tortugapower.audiobookplayer.logic.BoundTimeline
import com.tortugapower.audiobookplayer.logic.ChapterQueueWindow
import com.tortugapower.audiobookplayer.logic.PlayIntent
import com.tortugapower.audiobookplayer.logic.PlayableItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Session-facing wrapper around the real [ExoPlayer][androidx.media3.exoplayer.ExoPlayer] that makes the
 * OS media-notification / lock-screen scrubber match the **in-app player's context** and report the
 * **current chapter title**, even for chapters embedded within a single file (which fire no MediaItem
 * transition).
 *
 * The system scrubber reads the session player's window-relative `getCurrentPosition()`/`getDuration()`,
 * so this wrapper re-presents the wrapped player's real per-file playlist as one of three virtual
 * playlists ([Mode]):
 *  - **WHOLE_BOOK** (BOUND + book context): one whole-book window (duration + position across the whole
 *    book; drags mapped back to `(file, offset)`).
 *  - **CHAPTER** (any book with chapters + chapter context): one window PER CHAPTER, current window =
 *    current chapter, so the scrubber shows the current chapter's elapsed/duration (iOS
 *    `currentTimeInContext` / `durationTimeInContext` parity). Works for single files with embedded
 *    chapters and for BOUND books alike. A long book lists only the chapters around the current one
 *    ([ChapterQueueWindow]), each window tagged with its chapter in its metadata extras.
 *  - **PASSTHROUGH** (single book + book context, or a book with no chapters): keep the real playlist,
 *    only override the current window's title with the current chapter.
 *
 * The underlying ExoPlayer keeps its real playlist (gapless auto-advance). [PlaybackManager] inverts the
 * window coordinates back to whole-book with the SAME per-mode mapping, so the two stay in lockstep.
 * Chapter changes are observed via [chapterIndexFlow] (position-driven) → [invalidateState].
 */
class BookTimelinePlayer(
    private val wrapped: Player,
    private val timelineFlow: StateFlow<BoundTimeline?>,
    private val chapterContextFlow: StateFlow<Boolean>,
    private val playableFlow: StateFlow<PlayableItem?>,
    chapterIndexFlow: StateFlow<Int>,
    scope: CoroutineScope,
    /** Whether a play was asked for that the player can't be told yet (PlaybackManager.playIntent) */
    private val playIntentFlow: StateFlow<PlayIntent> = MutableStateFlow(PlayIntent.NONE),
    /** Whether the wrapped player holds a book the user has left for one still loading (PlaybackManager.isLoadingBook) */
    private val isLoadingBook: () -> Boolean = { false },
    /** Asked about every play and pause, whoever sends it: whether the player is to do it (PlaybackManager.onSessionPlayWhenReady) */
    private val onPlayWhenReady: (Boolean) -> Boolean = { true },
) : ForwardingSimpleBasePlayer(wrapped) {

    init {
        // Re-publish whenever the timeline, context toggle, current chapter, or loaded book changes. The
        // wrapped player's own changes (position, play/pause, file transitions) already invalidate via base.
        scope.launch {
            combine(timelineFlow, chapterContextFlow, chapterIndexFlow, playableFlow, playIntentFlow) { _, _, _, _, _ -> Unit }
                .drop(1) // base state is already published at init; only react to subsequent changes
                .collect { invalidateState() }
        }
    }

    /** The per-chapter windows presented now (CHAPTER mode), kept while their book, window and file are */
    private class ChapterWindows(
        val playable: PlayableItem,
        val start: Int,
        val fileItem: MediaItem,
        val windows: List<SimpleBasePlayer.MediaItemData>,
    )

    private var chapterWindows: ChapterWindows? = null

    /** When the window last moved for the presented book (elapsed realtime), null if it hasn't: see ChapterQueueWindow.startForSeek */
    private var windowMovedAtMs: Long? = null

    /** Whole-book ms at the wrapped (real) player's current position — the ground truth for all modes. */
    private fun currentAbsMs(timeline: BoundTimeline): Long =
        if (timeline.isEmpty) wrapped.currentPosition
        else timeline.toAbsoluteMs(wrapped.currentMediaItemIndex, wrapped.currentPosition)

    /** Title of the chapter at the wrapped player's current whole-book position, or null. */
    private fun currentChapterTitle(): String? {
        val playable = playableFlow.value ?: return null
        return playable.chapterAt(currentAbsMs(playable.timeline))?.title
    }

    /**
     * What the session presents. While a play waits (PlaybackManager.playIntent) the player is paused: shown as about to
     * play, so that a headset's play/pause key, the car and the watch pause it (Android's own media controls show a
     * spinner in place of the button, as for any book that buffers).
     */
    override fun getState(): SimpleBasePlayer.State {
        val state = bookState()
        if (!playIntentFlow.value.waits || wrapped.playWhenReady) return state
        return state.buildUpon()
            .setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(if (state.playlist.isEmpty()) Player.STATE_IDLE else Player.STATE_BUFFERING) // an empty one can't buffer
            .setPlayerError(null) // the book before's
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> =
        if (onPlayWhenReady(playWhenReady)) super.handleSetPlayWhenReady(playWhenReady) else Futures.immediateVoidFuture()

    override fun handleStop(): ListenableFuture<*> {
        onPlayWhenReady(false)
        wrapped.pause() // a stop leaves it told to play, and the next play would start before anybody asks where from
        return super.handleStop()
    }

    private fun bookState(): SimpleBasePlayer.State {
        val base = super.getState()
        val playable = playableFlow.value
        return when {
            // No chapters, or single book in book context: keep the real playlist, only retitle the window.
            playable == null || playable.chapters.isEmpty() -> passthroughState(base)
            chapterContextFlow.value -> chapterState(base, playable)          // per-chapter playlist
            playable.isBoundBook -> wholeBookState(base, playable.timeline)   // one whole-book window
            else -> passthroughState(base)                                    // single book, book context
        }
    }

    private fun passthroughState(base: SimpleBasePlayer.State): SimpleBasePlayer.State =
        currentChapterTitle()?.let { withCurrentWindowTitle(base, it) } ?: base

    /** BOUND + book context: collapse the per-file playlist into one whole-book window. */
    private fun wholeBookState(base: SimpleBasePlayer.State, timeline: BoundTimeline): SimpleBasePlayer.State {
        val totalMs = timeline.totalDurationMs
        val absMs = currentAbsMs(timeline).coerceIn(0L, totalMs)
        val bufferedAbsMs = timeline
            .toAbsoluteMs(wrapped.currentMediaItemIndex, wrapped.bufferedPosition)
            .coerceIn(absMs, totalMs)
        val speed = playbackSpeed(base)

        val baseMeta = wrapped.currentMediaItem?.mediaMetadata
        val displayTitle = currentChapterTitle() ?: baseMeta?.albumTitle ?: baseMeta?.title
        val metadata = (baseMeta ?: MediaMetadata.EMPTY).buildUpon().setTitle(displayTitle).build()
        val windowItem = (wrapped.currentMediaItem ?: MediaItem.EMPTY).buildUpon().setMediaMetadata(metadata).build()

        val window = SimpleBasePlayer.MediaItemData.Builder(BOOK_WINDOW_UID)
            .setMediaItem(windowItem)
            .setMediaMetadata(metadata)
            .setDurationUs(totalMs * 1000)
            .setIsSeekable(true)
            .setTracks(currentTracks())
            .build()

        return base.buildUpon()
            .setAvailableCommands(withoutItemNav(base))
            .setPlaylist(listOf(window))
            .setCurrentMediaItemIndex(0)
            .setContentPositionMs(SimpleBasePlayer.PositionSupplier.getExtrapolating(absMs, speed))
            .setContentBufferedPositionMs(SimpleBasePlayer.PositionSupplier.getConstant(bufferedAbsMs))
            .setTotalBufferedDurationMs(
                SimpleBasePlayer.PositionSupplier.getConstant((bufferedAbsMs - absMs).coerceAtLeast(0L))
            )
            .build()
    }

    /** Chapter context: one window per listed chapter, the current one current (per-chapter scrubber). */
    private fun chapterState(base: SimpleBasePlayer.State, playable: PlayableItem): SimpleBasePlayer.State {
        val timeline = playable.timeline
        val absMs = currentAbsMs(timeline).coerceIn(0L, timeline.totalDurationMs)
        val here = timeline.chapterLocalOf(absMs)
        val chapterStartMs = absMs - here.positionMs
        val chapterDurMs = timeline.chapterDurationMs(here.chapterIndex)
        val bufferedAbsMs = timeline
            .toAbsoluteMs(wrapped.currentMediaItemIndex, wrapped.bufferedPosition)
            .coerceIn(absMs, timeline.totalDurationMs)
        // maxOf guards coerceIn against an empty range (min > max) for a degenerate 0-duration chapter.
        val bufferedChapterPos =
            (bufferedAbsMs - chapterStartMs).coerceIn(here.positionMs, maxOf(here.positionMs, chapterDurMs))
        val speed = playbackSpeed(base)

        val presented = chapterWindowsFor(playable, here.chapterIndex)
        val currentIndex = here.chapterIndex - presented.start
        // Only the playing window carries tracks, like the real timeline (a Player reports tracks for the
        // current item alone). Added per state: the cached windows outlive a track change.
        val windows = ArrayList(presented.windows).apply {
            this[currentIndex] = this[currentIndex].buildUpon().setTracks(currentTracks()).build()
        }

        return base.buildUpon()
            .setAvailableCommands(withoutItemNav(base))
            .setPlaylist(windows)
            .setCurrentMediaItemIndex(currentIndex)
            .setContentPositionMs(SimpleBasePlayer.PositionSupplier.getExtrapolating(here.positionMs, speed))
            .setContentBufferedPositionMs(SimpleBasePlayer.PositionSupplier.getConstant(bufferedChapterPos))
            .setTotalBufferedDurationMs(
                SimpleBasePlayer.PositionSupplier.getConstant((bufferedChapterPos - here.positionMs).coerceAtLeast(0L))
            )
            .build()
    }

    /**
     * The real player's current tracks, for the virtual window that is playing. The forwarding base
     * attaches these to the passthrough playlist itself, but the whole-book and chapter windows are
     * built from scratch here — without them the controller (and so the in-app player screen, which
     * decides "this is a video" from the controller's tracks) sees an audio-only item and never
     * shows the video surface or the fullscreen control.
     */
    private fun currentTracks(): Tracks =
        if (wrapped.isCommandAvailable(Player.COMMAND_GET_TRACKS)) wrapped.currentTracks else Tracks.EMPTY

    /**
     * The windows of the chapters [ChapterQueueWindow] lists around [chapterIndex]: the current file's
     * artwork/artist, each chapter's title. Built once per book, window and file, not on every state: the
     * session asks for the state on every player event.
     */
    private fun chapterWindowsFor(playable: PlayableItem, chapterIndex: Int): ChapterWindows {
        val fileItem = wrapped.currentMediaItem ?: MediaItem.EMPTY
        val previous = chapterWindows?.takeIf { it.playable === playable }
        val start = ChapterQueueWindow.startFor(playable.chapters.size, chapterIndex, previous?.start)
        if (previous != null && previous.start == start && previous.fileItem == fileItem) return previous

        val timeline = playable.timeline
        val baseMeta = fileItem.mediaMetadata
        val windows = (start until start + ChapterQueueWindow.sizeFor(playable.chapters.size)).map { i ->
            val extras = Bundle(baseMeta.extras ?: Bundle.EMPTY).apply {
                putInt(ChapterQueueWindow.EXTRA_CHAPTER_INDEX, i)
            }
            val meta = baseMeta.buildUpon().setTitle(playable.chapters[i].title).setExtras(extras).build()
            SimpleBasePlayer.MediaItemData.Builder("$CHAPTER_WINDOW_UID_PREFIX$i")
                .setMediaItem(fileItem.buildUpon().setMediaMetadata(meta).build())
                .setMediaMetadata(meta)
                .setDurationUs(timeline.chapterDurationMs(i) * 1000)
                .setIsSeekable(true)
                .build()
        }
        if (previous == null) {
            windowMovedAtMs = null
        } else if (previous.start != start) {
            windowMovedAtMs = SystemClock.elapsedRealtime()
        }
        return ChapterWindows(playable, start, fileItem, windows).also { chapterWindows = it }
    }

    /**
     * Seek the wrapped player to a whole-book position, whatever windows the session presents. The app's own
     * controller seeks this way in chapter context (MediaPlaybackService's SEEK_WHOLE_BOOK), so its seeks never
     * depend on which window it last received, and before the book is open, when it can't seek itself.
     */
    fun seekWholeBook(wholeBookMs: Long) {
        val timeline = playableFlow.value?.timeline
        if (timeline == null || timeline.isEmpty) {
            wrapped.seekTo(wholeBookMs.coerceAtLeast(0L))
            return
        }
        val local = timeline.toLocal(wholeBookMs.coerceIn(0L, timeline.totalDurationMs))
        wrapped.seekTo(local.mediaItemIndex, local.positionMs)
    }

    private fun playbackSpeed(base: SimpleBasePlayer.State): Float {
        val playing = base.playWhenReady &&
            base.playbackState == Player.STATE_READY &&
            base.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
        return if (playing) base.playbackParameters.speed else 0f
    }

    /** Virtual playlists are navigated by seeking, not track-skip; drop inter-item nav commands. */
    private fun withoutItemNav(base: SimpleBasePlayer.State): Player.Commands =
        Player.Commands.Builder()
            .addAll(base.availableCommands)
            .remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .remove(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .build()

    /** Return [base] with the currently-playing window's metadata title replaced by [title]. */
    private fun withCurrentWindowTitle(base: SimpleBasePlayer.State, title: String): SimpleBasePlayer.State {
        val playlist = base.playlist
        val index = base.currentMediaItemIndex
        val current = playlist.getOrNull(index) ?: return base
        val meta = current.mediaMetadata ?: MediaMetadata.EMPTY
        if (meta.title?.toString() == title) return base
        val newItem = current.buildUpon()
            .setMediaMetadata(meta.buildUpon().setTitle(title).build())
            .build()
        val newPlaylist = ArrayList(playlist).apply { this[index] = newItem }
        return base.buildUpon().setPlaylist(newPlaylist).build()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (isLoadingBook()) return Futures.immediateVoidFuture() // the book before's, silent: nobody would hear its place move
        // Media3's own, as an ended book is asked to play: to the start of its last chapter, which would count as this
        // device's newest play. Where it goes is for PlaybackManager to say.
        if (seekCommand == Player.COMMAND_SEEK_TO_DEFAULT_POSITION && wrapped.playbackState == Player.STATE_ENDED) {
            return Futures.immediateVoidFuture()
        }
        val playable = playableFlow.value
        val timeline = playable?.timeline
        return when {
            playable == null || playable.chapters.isEmpty() || timeline == null ->
                super.handleSeek(mediaItemIndex, positionMs, seekCommand) // passthrough
            chapterContextFlow.value -> {
                // mediaItemIndex = the target chapter's window, positionMs = offset within it; map to
                // whole-book -> file. The windows start at the first chapter they list. A pick from another
                // controller just after the window moved can't be told apart from one in the previous window:
                // ignored, rather than land on a chapter nobody picked.
                val presented = chapterWindows?.takeIf { it.playable === playable }
                val movedAt = windowMovedAtMs.takeIf { presented != null }
                val start = ChapterQueueWindow.startForSeek(
                    currentStart = presented?.start ?: 0,
                    msSinceMove = movedAt?.let { SystemClock.elapsedRealtime() - it } ?: 0L,
                    moved = movedAt != null,
                    withinCurrentEntry = seekCommand in CURRENT_ENTRY_SEEKS,
                ) ?: return Futures.immediateVoidFuture()
                val whole = timeline.wholeBookOfChapter(start + mediaItemIndex, positionMs)
                    .coerceIn(0L, timeline.totalDurationMs)
                val local = timeline.toLocal(whole)
                super.handleSeek(local.mediaItemIndex, local.positionMs, Player.COMMAND_SEEK_TO_MEDIA_ITEM)
            }
            playable.isBoundBook -> {
                // positionMs is in the virtual whole-book window; map to (file, per-file offset).
                val local = timeline.toLocal(positionMs.coerceAtLeast(0L))
                super.handleSeek(local.mediaItemIndex, local.positionMs, Player.COMMAND_SEEK_TO_MEDIA_ITEM)
            }
            else -> super.handleSeek(mediaItemIndex, positionMs, seekCommand) // single book, book context
        }
    }

    companion object {
        private const val BOOK_WINDOW_UID = "bookplayer.whole-book-window"
        private const val CHAPTER_WINDOW_UID_PREFIX = "bookplayer.chapter-window."

        /** Seeks whose index is the session's own current entry, not a controller's pick from its playlist */
        private val CURRENT_ENTRY_SEEKS = setOf(
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD,
        )
    }
}
