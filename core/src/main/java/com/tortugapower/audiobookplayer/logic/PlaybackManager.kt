package com.tortugapower.audiobookplayer.logic


import android.content.ComponentName
import kotlinx.coroutines.flow.combine
import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import com.tortugapower.audiobookplayer.logic.VideoTracks.hasPlayableVideo
import com.tortugapower.audiobookplayer.model.ContentsResponse
import com.tortugapower.audiobookplayer.model.SyncableItem
import com.tortugapower.audiobookplayer.core.R
import android.os.Bundle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.tortugapower.audiobookplayer.service.MediaPlaybackService
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.tortugapower.audiobookplayer.database.AppDatabase
import com.tortugapower.audiobookplayer.database.entities.BookmarkEntity
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.network.NetworkClient
import com.tortugapower.audiobookplayer.repository.LibraryRepository
import com.tortugapower.audiobookplayer.repository.RoomLibraryRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import java.io.File

object PlaybackManager {
    // Speed steps the Android Auto speed button cycles through (a picker isn't possible in the car).
    // Chosen to line up with Media3's built-in ICON_PLAYBACK_SPEED_* glyphs so the button shows the speed.
    private val SPEED_PRESETS = listOf(0.8f, 1.0f, 1.2f, 1.5f, 1.8f, 2.0f)

    // Upper bound on the on-play cloud fetch (an offloaded bound book's contents, a single book's signed URL),
    // so a slow server can't hang playback (fail-soft: fall through to whatever else plays it).
    private const val CONTENTS_FETCH_TIMEOUT_MS = 15_000L

    /** How long a play waits for the server to say where the book goes on from ([newerPlay]), as on iOS */
    private const val PLAY_TIME_CHECK_MS = 2_000L

    /** How long a whole-book seek the session hasn't reported back stands in for the position (see pendingWholeBookSeek) */
    private const val PENDING_WHOLE_BOOK_SEEK_MS = 2_000L

    // Cap the per-process "already attempted remote chapter fetch" dedup set (cleared on overflow).
    private const val REMOTE_ATTEMPT_CAP = 1000

    // Full-disk failures from progress/settings writes are recorded (storage state) instead of
    // killing the process; every other exception still reaches the default handler.
    val scope = CoroutineScope(Dispatchers.Main + SupervisorJob() + StorageMonitor.exceptionHandler { appContext })
    private var controllerFuture: ListenableFuture<MediaController>? = null
    var player: Player? = null
        private set

    /** A book whose media server wants the user to sign in again: the alert's Sign In, which then plays it. */
    data class ExpiredStream(val serverId: Long, val bookUuid: String)

    private val _expiredStream = MutableStateFlow<ExpiredStream?>(null)
    val expiredStream: StateFlow<ExpiredStream?> = _expiredStream.asStateFlow()

    fun clearExpiredStream() {
        _expiredStream.value = null
    }

    private val _playbackError = MutableStateFlow<String?>(null)
    val playbackError: StateFlow<String?> = _playbackError.asStateFlow()

    fun clearPlaybackError() {
        _playbackError.value = null
    }

    // Set when a book the user asked to play fails because its media server isn't configured on this
    // device — the cross-device case: the book synced down, the server config didn't (configs are
    // per-device). Never from launch restore or speculative URL refreshes. The UI opens the sign-in,
    // at the server's address when the book carries it, and then plays the book.
    private val _missingExternalServer = MutableStateFlow<ExternalServiceUtils.MissingServer?>(null)
    val missingExternalServer: StateFlow<ExternalServiceUtils.MissingServer?> = _missingExternalServer.asStateFlow()

    fun clearMissingExternalServer() {
        _missingExternalServer.value = null
    }

    /**
     * How far a book is on its way to being heard, as iOS's `ItemLoad`. A new fact about that goes in here, never into a flag
     * beside it: with the stage it's about, it's gone too.
     */
    private sealed interface Stage {
        /** Nothing in the player */
        data object Empty : Stage

        /**
         * Its server is asked and its model is built. The player still holds the book [before], and its events are that
         * one's. Left for another book, or come to nothing, it leaves the player to that one.
         */
        class Finding(
            val before: Load,
            var beforeIs: Before,
            /** Whether the player screen opens once it plays */
            var showPlayer: Boolean,
        ) : Stage {
            var job: Job? = null
        }

        /** In the player, and not heard since it was put there or last asked to play */
        data class Unheard(
            /** Whether the player has opened it: until then its position isn't the book's */
            val isReady: Boolean,
            /** Whether smart rewind took it back for a play: paused and played again before it's heard, it doesn't go back once more */
            val wentBack: Boolean,
            /**
             * Whether the book isn't finished once it's heard: it starts over, or another device's newer play of it isn't.
             * One that can't play, or is paused first, stays finished.
             */
            val unfinishes: Boolean,
        ) : Stage

        data object Heard : Stage

        /** The player failed on it: the next play loads it again. The player itself forgets, once a headset has it prepare. */
        data object Failed : Stage
    }

    /** What the book in the player was doing as another one was asked for ([Stage.Finding]): if that one comes to nothing, it goes on */
    private enum class Before { PAUSED, PLAYING, SILENCED }

    /** One load of a book, with everything known about it: the next one replaces it whole, so nothing is left to clear. */
    private class Load(stage: Stage) {
        var stage: Stage = stage
            set(value) {
                field = value
                showWhetherItOpens()
            }

        val unheard: Stage.Unheard? get() = stage as? Stage.Unheard

        /** What the cloud answered when it was asked for the book's link: its place and play date come with it ([newerPlay]) */
        @Volatile
        var cloudAnswer: CloudAnswer? = null

        /**
         * The saved server whose session was over when it was asked what to play. Said only if the book then fails: a
         * cloud copy may play it, and the cloud signs a URL for a streamed book whose file it never got, so only
         * playing it tells.
         */
        @Volatile
        var expiredServerId: Long? = null

        /** Whether its server isn't on this phone ([MediaServerStreams.Lookup.serverMissing]). Said as the one above is. */
        @Volatile
        var serverMissing = false

        fun note(lookup: MediaServerStreams.Lookup) {
            lookup.expiredServerId?.let { expiredServerId = it }
            if (lookup.serverMissing.isNotEmpty()) serverMissing = true
        }
    }

    /** The load of the book the app shows */
    @Volatile
    private var load = Load(Stage.Empty)
        set(value) {
            field = value
            showWhetherItOpens()
        }

    private val finding: Stage.Finding? get() = load.stage as? Stage.Finding

    /** The load the player's files are from ([currentPlayable]): the one before, while the book shown is looked for */
    private val held: Load get() = finding?.before ?: load

    /** Whether the player holds a book the user has left, silent: a seek or a skip isn't for that one */
    internal val isLoadingBook: Boolean get() = finding != null

    /** The cloud's listing of one book, null when it couldn't be asked or didn't answer in time */
    private class CloudAnswer(val listing: ContentsResponse?)

    /** The held book's play, while the server is asked where it goes on from ([playHeldBook]) */
    private var check: Job? = null

    /** A new load, which ends the one before: the user left it for this book, and its answer reaches nobody. */
    private fun startLoad(intent: PlayIntent, showPlayer: Boolean = false, find: suspend (Load) -> Unit) {
        val left = finding
        val stage = Stage.Finding(
            before = held,
            beforeIs = left?.beforeIs
                ?: if (isPlaying.value && _currentPlayable.value != null) Before.PLAYING else Before.PAUSED,
            showPlayer = showPlayer,
        )
        left?.job?.cancel()
        check?.cancel()
        val next = Load(stage)
        load = next
        setPlayIntent(intent)
        stage.job = scope.launch(Dispatchers.Main) {
            try {
                find(next)
            } finally {
                // It threw (a full disk, which the app survives): over all the same, and the next play loads the book again
                if (finding === stage) {
                    load = stage.before
                    setPlayIntent(PlayIntent.NONE)
                }
            }
        }
    }

    /** The player's last failure, as [noteStreamFailure] was told of it */
    private class StreamFailure(
        /** The saved server to sign in to again; null when that wouldn't help */
        val expiredServerId: Long?,
        val connectionLost: Boolean,
        val serverMissing: Boolean,
    )

    @Volatile
    private var lastFailure = StreamFailure(expiredServerId = null, connectionLost = false, serverMissing = false)

    /**
     * From the session service, whose player has the error's causes, before the controller's onPlayerError here.
     * [expiredServerId]: the server that refused the stream. When its session was already over at the lookup, the cloud
     * copy is what failed, and signing in helps unless that was the connection ([connectionLost]).
     */
    internal fun noteStreamFailure(expiredServerId: Long?, connectionLost: Boolean) {
        remoteChapterAttempts.clear() // the server that didn't play a book didn't give its chapters either
        lastFailure =
            StreamFailure(expiredServerId ?: held.expiredServerId.takeUnless { connectionLost }, connectionLost, held.serverMissing)
    }

    private var repository: LibraryRepository? = null
    private var appContext: Context? = null

    // Per-target values injected at [initialize] so this can move to :core without referencing :app's
    // service/widget/R. Defaults keep headless/test contexts working.
    private var unknownAuthorLabel: String = "Unknown author"

    // --- Observable playback state, the app-scoped source of truth. Collect from Compose via
    // collectAsStateWithLifecycle; read `.value` from non-Compose code. Only PlaybackManager writes it. ---

    private val _currentItem = MutableStateFlow<LibraryItemEntity?>(null)
    val currentItem: StateFlow<LibraryItemEntity?> = _currentItem.asStateFlow()

    private val _hasNextItem = MutableStateFlow(false)
    val hasNextItem: StateFlow<Boolean> = _hasNextItem.asStateFlow()
    private val _hasPreviousItem = MutableStateFlow(false)
    val hasPreviousItem: StateFlow<Boolean> = _hasPreviousItem.asStateFlow()

    // ACTUAL playback (Media3 onIsPlayingChanged = READY + playWhenReady + not suppressed). Drives the
    // internal side-effects (progress tracker, saves, statistics) — deliberately NOT the
    // public button state, which must reflect intent (below), not whether audio is literally advancing.
    private val _isPlaying = MutableStateFlow(false)

    private val _playbackState = MutableStateFlow(Player.STATE_IDLE)
    val playbackState: StateFlow<Int> = _playbackState.asStateFlow()

    /**
     * Who asked to play while the player isn't told yet: the book is still looked for ([Stage.Finding]), or the server is
     * asked where it goes on from ([playHeldBook]). Once it's told, Media3's own playWhenReady is the truth. A pause from
     * anywhere forgets it.
     * [com.tortugapower.audiobookplayer.service.BookTimelinePlayer] shows it to the session's controllers.
     */
    private val _playIntent = MutableStateFlow(PlayIntent.NONE)
    val playIntent: StateFlow<PlayIntent> = _playIntent.asStateFlow()

    private fun setPlayIntent(intent: PlayIntent) {
        _playIntent.value = intent
        recomputeIsPlaying()
    }

    // The user's INTENT to play (mirrors iOS PlayerManager.isPlaying), so the play/pause button shows
    // "playing" from the moment play is tapped, through the load ([playIntent]) and through buffering, and only
    // reads "paused" when truly paused/idle/ended. Media3's raw isPlaying is false during buffering, which wrongly
    // flipped the button back to "play" mid-stream. [isPlayingIntent] is the pure rule; [recomputeIsPlaying]
    // re-applies it when an input changes. A MutableStateFlow (not combine+stateIn) so the object stays free of an
    // eager Dispatchers.Main coroutine at init — keeping PlaybackManager usable from JVM unit tests.
    private val _isPlayingIntent = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlayingIntent.asStateFlow()

    private fun recomputeIsPlaying() {
        _isPlayingIntent.value = isPlayingIntent(_playIntent.value.waits, player?.playWhenReady == true, _playbackState.value)
    }

    private val _showPlayerScreen = MutableStateFlow(false)
    val showPlayerScreen: StateFlow<Boolean> = _showPlayerScreen.asStateFlow()

    fun setShowPlayer(value: Boolean) { _showPlayerScreen.value = value }

    private val _playbackSpeed = MutableStateFlow(1.0f)
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()
    private val _rewindInterval = MutableStateFlow(30)
    val rewindInterval: StateFlow<Int> = _rewindInterval.asStateFlow()
    private val _forwardInterval = MutableStateFlow(30)
    val forwardInterval: StateFlow<Int> = _forwardInterval.asStateFlow()
    private val _volumeBoost = MutableStateFlow(false)
    val volumeBoost: StateFlow<Boolean> = _volumeBoost.asStateFlow()
    private val _playbackVolume = MutableStateFlow(1.0f)
    val playbackVolume: StateFlow<Float> = _playbackVolume.asStateFlow()
    // System media-stream (device) volume as a 0..1 fraction, for the watch's crown volume indicator. Only
    // meaningful when device-volume control is enabled (the watch); stays 0 on the phone.
    private val _deviceVolume = MutableStateFlow(0f)
    /** Media-stream volume as a 0..1 fraction for the watch's crown indicator; see [DeviceVolume]. */
    val deviceVolume: StateFlow<Float> = _deviceVolume.asStateFlow()
    private var deviceVolumeControl: DeviceVolume? = null

    private val _playbackBlockedByStorage = MutableStateFlow(false)
    /**
     * True after a play attempt was refused, or running playback stopped, because storage is full and
     * progress could not be saved — the UI explains why. Cleared by [dismissStorageBlock] and when
     * storage recovers (playback is not resumed automatically).
     */
    val playbackBlockedByStorage: StateFlow<Boolean> = _playbackBlockedByStorage.asStateFlow()

    fun dismissStorageBlock() {
        _playbackBlockedByStorage.value = false
    }

    /**
     * Listening progress cannot be saved while the disk is full, so playback is refused rather than
     * silently losing the user's place. Re-measures first, so a disk the user just freed isn't blocked
     * by a stale reading.
     */
    private fun blockedByStorage(): Boolean {
        val critical = appContext?.let { StorageMonitor.refresh(it).isCritical } ?: StorageMonitor.isCritical
        if (critical) _playbackBlockedByStorage.value = true
        return critical
    }

    /**
     * Current playback position in WHOLE-BOOK ms — already inverted from the (possibly virtualized)
     * session window via [controllerToWholeBookMs], so consumers (PlayerScreen) use it directly with no
     * further mapping. Emitted while playing and re-seeded on seek/load; ticks fast only while a
     * collector is active (see [startProgressTracker]). 0 before anything plays.
     */
    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    // The whole-book timeline for the current BOUND book (null for a single BOOK). Built once when a
    // BOUND book is loaded (playItem / restore) so progress persistence and any per-item<->whole-book
    // conversion read from one cached source instead of re-reading sub-books from the DB each tick.
    // Exposed as a flow so the session-side BookTimelinePlayer can virtualize a whole-book timeline.
    private val _currentTimeline = MutableStateFlow<BoundTimeline?>(null)
    val currentTimeline: StateFlow<BoundTimeline?> = _currentTimeline.asStateFlow()

    // The in-memory playback model for the current book (chapters, whole-book times, metadata), built
    // once per load by PlayableItemBuilder. The single source for the chapter list and whole-book
    // position; null only before anything is loaded. (For a single BOOK, _currentTimeline stays null so
    // the session passes through, but _currentPlayable still carries the chapters for the UI.)
    // It's the book the player holds, set together with its files: _currentItem is already the next book
    // while that one loads. The player's position belongs to this one.
    private val _currentPlayable = MutableStateFlow<PlayableItem?>(null)
    val currentPlayable: StateFlow<PlayableItem?> = _currentPlayable.asStateFlow()

    // The current chapter index (whole-book), advancing even across embedded chapters WITHIN one file
    // (which fire no MediaItem transition). Drives the per-chapter Now Playing title. -1 when nothing
    // is loaded. PUSHED by refreshCurrentChapterIndex() from the progress tracker, seeks, and file
    // transitions — deliberately NOT a hot combine(_positionMs, …): an Eagerly/global-scope flow would
    // keep a permanent _positionMs collector, pinning subscriptionCount > 0 forever and defeating the
    // tick-rate battery optimization (see startProgressTracker). Updates therefore follow the tracker
    // cadence (fast foreground, slow when backgrounded) — the same ≤10s title lag we already accept.
    private val _currentChapterIndex = MutableStateFlow(-1)
    val currentChapterIndex: StateFlow<Int> = _currentChapterIndex.asStateFlow()

    private fun refreshCurrentChapterIndex() {
        val next = _currentPlayable.value?.chapterIndexAt(currentWholeBookMs()) ?: -1
        if (_currentChapterIndex.value != next) _currentChapterIndex.value = next
    }

    /**
     * Whole-book progress (0..1) from the live position + the current playable's duration; 0 when nothing
     * is loaded or the duration is unknown. Single source of truth for the glanceable Wear surfaces (tile /
     * complication) and the phone's watch publisher, so the formula can't drift between the two modules.
     * The arithmetic lives in the pure [wholeBookProgressFor] (unit-tested; the object needs Android).
     */
    fun wholeBookProgress(): Float =
        wholeBookProgressFor(_positionMs.value, _currentPlayable.value?.duration)

    // Mirror of the user's chapter-vs-book context preference. The session-side player virtualizes a
    // whole-book window only when book context is active (false); chapter context passes the per-file
    // playlist through (the notification then shows the current chapter, which is already correct).
    private val _useChapterContext = MutableStateFlow(false)
    val useChapterContext: StateFlow<Boolean> = _useChapterContext.asStateFlow()

    /** Whether the loaded item carries a motion-video track (see [VideoTracks]). Drives the phone's
     *  Picture-in-Picture eligibility and the "continue video audio in background" rule. */
    private val _hasVideo = MutableStateFlow(false)
    val hasVideo: StateFlow<Boolean> = _hasVideo.asStateFlow()

    /** The loaded video's size, [VideoSize.UNKNOWN] until its first frame is decoded (the PiP window's shape). */
    private val _videoSize = MutableStateFlow(VideoSize.UNKNOWN)
    val videoSize: StateFlow<VideoSize> = _videoSize.asStateFlow()

    private var smartRewindEnabled = true
    private var smartRewindLimit = 30
    // Both default TRUE, matching iOS (autoplayEnabled / autoplayRestartEnabled in
    // DataInitializerCoordinator) and pre-existing Android behavior (unconditional auto-advance) —
    // the field initializers must agree with the DataStore defaults so a cold-start STATE_ENDED
    // before the first flow emission doesn't briefly disable autoplay.
    private var autoplayLibrary = true
    private var autoplayRestartFinished = true
    // Auto Sleep Timer (iOS `autoTimerEnabled`): re-arm the last-set sleep timer on user-initiated
    // plays. Default OFF like the DataStore default.
    private var autoSleepTimerEnabled = false
    // Global Speed Control (iOS `globalSpeedEnabled`, default OFF = each book keeps its own speed) is
    // read straight from DataStore by each load path (speedFor / resolveSpeed).
    private var speedPersistJob: Job? = null
    private const val SPEED_PERSIST_DEBOUNCE_MS = 300L
    private val _isTransitioning = MutableStateFlow(false)
    val isTransitioning: StateFlow<Boolean> = _isTransitioning.asStateFlow()

    /** The book shown isn't open in the player: its position is where it starts, and the player's isn't the book's */
    private fun showWhetherItOpens() {
        _isTransitioning.value = isLoadingBook || load.unheard?.isReady == false
    }
    private var progressTrackerJob: kotlinx.coroutines.Job? = null
    // Wall-clock timestamp of the last DB progress persist. A field (not a per-loop accumulator) so the
    // ~10s persist cadence survives tracker restarts (the subscriptionCount observer restarts the loop).
    private var lastProgressPersistMs = 0L

    /**
     * @param sessionService the target's media session service (phone: `AudioPlayerService`; watch: its own)
     *   — the [MediaController] connects to it. Injected so this file carries no `:app` service reference.
     * @param unknownAuthorLabel localized "unknown author" fallback (phone reads it from its `R.string`).
     * @param onPlaybackStateChanged called on each item/play-state change with whether the item changed —
     *   the phone uses it to update its home-screen widget; no-op on targets without one.
     */
    fun initialize(
        context: Context,
        libraryRepository: LibraryRepository,
        sessionService: ComponentName,
        unknownAuthorLabel: String = "Unknown author",
        onPlaybackStateChanged: (itemChanged: Boolean, isPlaying: Boolean) -> Unit = { _, _ -> },
    ) {
        if (player != null) return
        repository = libraryRepository
        val appContext = context.applicationContext
        this.appContext = appContext
        this.unknownAuthorLabel = unknownAuthorLabel

        // Device (media-stream) volume for the watch crown. The platform volume broadcast is only
        // observed while something collects [deviceVolume] — the phone never does.
        val volumeControl = DeviceVolume(appContext) { _deviceVolume.value = it }
        deviceVolumeControl = volumeControl
        scope.launch {
            _deviceVolume.subscriptionCount
                .map { it > 0 }
                .distinctUntilChanged()
                .collect { observed -> if (observed) volumeControl.startObserving() else volumeControl.stopObserving() }
        }

        // Storage full mid-playback (a progress write just failed): stop, and say why. Recovery clears
        // the explanation but leaves the player paused — the user decides when to resume.
        scope.launch {
            StorageMonitor.state
                .map { it.isCritical }
                .distinctUntilChanged()
                .collect { critical ->
                    if (critical) {
                        if (player?.isPlaying == true || _isPlaying.value) {
                            pause()
                            _playbackBlockedByStorage.value = true
                        }
                    } else {
                        _playbackBlockedByStorage.value = false
                    }
                }
        }

        scope.launch {
            // Notify the target of item/play-state changes (the phone patches its home-screen widget;
            // watch/tests no-op). `itemChanged` distinguishes a book change (rare, full rebuild) from a
            // play/pause flip (cheap in-place patch).
            var lastItemUuid: String? = null
            var seenFirstEmission = false
            combine(_currentItem, isPlaying) { item, playing -> Pair(item, playing) }
                .collect { (item, playing) ->
                    val itemChanged = !seenFirstEmission || item?.uuid != lastItemUuid
                    seenFirstEmission = true
                    lastItemUuid = item?.uuid
                    onPlaybackStateChanged(itemChanged, playing)
                }
        }

        // Restart the position tracker whenever a UI collector (re)appears while playing, so it
        // re-enters the fast tick rate immediately instead of waiting out a slow background delay.
        scope.launch {
            _positionMs.subscriptionCount
                .map { it > 0 }
                .distinctUntilChanged()
                .collect { hasCollectors ->
                    if (hasCollectors && _isPlaying.value) {
                        this@PlaybackManager.appContext?.let { startProgressTracker(it) }
                    }
                }
        }

        val sessionToken = SessionToken(appContext, sessionService)
        controllerFuture = MediaController.Builder(appContext, sessionToken).buildAsync()
        controllerFuture?.addListener({
            try {
                val mediaController = controllerFuture?.get() ?: return@addListener
                player = mediaController
                _hasVideo.value = mediaController.currentTracks.hasPlayableVideo()
                _videoSize.value = mediaController.videoSize

                // Add listener once
                mediaController.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(playing: Boolean) {
                        // Play from a surface that bypasses PlaybackManager (notification, Auto, Wear,
                        // Bluetooth): same rule — no playback while progress can't be saved.
                        if (playing && StorageMonitor.isCritical) {
                            pause()
                            _playbackBlockedByStorage.value = true
                            return
                        }
                        if (_isPlaying.value == playing) return
                        _isPlaying.value = playing
                        if (!playing) {
                            updateProgress(appContext, paused = true)
                        } else {
                            val unfinishes = held.unheard?.unfinishes == true
                            held.stage = Stage.Heard
                            // Persist once on the genuine play-start transition so lastPlayDate/recents
                            // reflect the book immediately (not up to ~10s later). Done HERE, not in
                            // startProgressTracker — that also restarts when a UI collector reappears
                            // (subscriptionCount observer), and we must not reset the ~10s persist clock or
                            // write to the DB on every PlayerScreen resume.
                            lastProgressPersistMs = System.currentTimeMillis()
                            updateProgress(appContext, unfinishes = unfinishes)
                            startProgressTracker(appContext)
                        }
                        StatisticsManager.setPlaybackState(appContext, _currentItem.value, playing)
                    }

                    override fun onPlaybackSuppressionReasonChanged(reason: Int) {
                        // Another app gives the sound back, and the player goes on by itself: the one play that isn't asked
                        // for here, where the others go back before they start. A play that takes the sound back is told here too,
                        // and went back already.
                        if (reason == Player.PLAYBACK_SUPPRESSION_REASON_NONE && mediaController.playWhenReady &&
                            held.unheard?.wentBack != true
                        ) goBack()
                    }

                    // Who asked is recorded where they ask (askedToPlay, pause): a pause of a paused player isn't told here
                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = recomputeIsPlaying()

                    override fun onPositionDiscontinuity(
                        oldPosition: Player.PositionInfo,
                        newPosition: Player.PositionInfo,
                        reason: Int
                    ) {
                        if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                            // A whole-book seek the session made has come back; once the last one has, the
                            // controller shows it
                            pendingWholeBookSeek.back()
                            _positionMs.value = currentWholeBookMs()
                            refreshCurrentChapterIndex()
                            // On a failed book too: the next play loads it again, from its saved place
                            updateProgress(appContext, sought = true)
                        }
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        // A BOUND book's sub-book (chapter) boundary. Fire the end-of-chapter sleep timer
                        // exactly here (not the ≤1s poll) on natural advance or a manual skip; ignore the
                        // initial playlist load / repeat.
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                            reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                        ) {
                            SleepTimerManager.onChapterBoundaryReached()
                        }
                        // A file boundary can also be a chapter boundary (classic one-file-per-chapter
                        // BOUND); refresh so the Now Playing title updates immediately, not next tick.
                        refreshCurrentChapterIndex()
                    }

                    override fun onTracksChanged(tracks: Tracks) {
                        _hasVideo.value = tracks.hasPlayableVideo()
                    }

                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        _videoSize.value = videoSize
                    }

                    override fun onPlaybackStateChanged(state: Int) {
                        _playbackState.value = state
                        recomputeIsPlaying()
                        // An end shown again after a wait that hid it, or an empty player's, isn't a book's: nobody was playing
                        if (state == Player.STATE_ENDED && player?.playWhenReady == true && _currentPlayable.value != null) {
                            updateProgress(appContext, forceFinished = true)
                            StatisticsManager.setPlaybackState(appContext, _currentItem.value, false)
                            // A book listened to the end is the review-worthy moment (iOS parity:
                            // PlayerManager arms "ask_review" when the playhead reaches the duration).
                            // Manual "mark as finished" deliberately does NOT arm this. Consumed by the
                            // phone app's ReviewPromptManager; Play decides if/when the dialog shows.
                            scope.launch { PlaybackSettingsManager.setAskReview(appContext, true) }
                            if (SleepTimerManager.isEndOfChapter.value) {
                                // End-of-chapter armed on the last chapter: stop here, don't roll into
                                // the next book (iOS's .bookEnd + autoplay=false safeguard).
                                SleepTimerManager.onBookEnded()
                            } else if (autoplayLibrary && !isLoadingBook) { // else the user already picked the next
                                // Auto-play next item. When restart-finished is OFF, skip finished
                                // siblings (iOS parity: PlaybackService's isUnfinished makes autoplay
                                // land on the next UNFINISHED book) — a finished neighbor would resume
                                // at its end and instantly cascade another STATE_ENDED.
                                scope.launch {
                                    val current = _currentItem.value ?: return@launch
                                    // The shared repository, not a bare inline one: adjacency must
                                    // resolve through the instance carrying the effective-sort hook,
                                    // or auto-advance walks rank order while the list shows the rule.
                                    val libraryRepo = getRepository(appContext)
                                    var nextItem = libraryRepo.getAdjacentItem(current.uuid, next = true)
                                    if (!autoplayRestartFinished) {
                                        while (nextItem != null && nextItem.isFinished) {
                                            nextItem = libraryRepo.getAdjacentItem(nextItem.uuid, next = true)
                                        }
                                    }
                                    if (nextItem != null) {
                                        playItem(appContext, nextItem, isAutoplayTransition = true)
                                    }
                                }
                            }
                        } else if (state == Player.STATE_READY) {
                            held.unheard?.let { held.stage = it.copy(isReady = true) }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        held.stage = Stage.Failed
                        // The book before, while the current one loads: that one says so itself if it fails too
                        if (isLoadingBook) return
                        // Whether playback was asked for, from any surface (the app, the notification, the
                        // lock screen, a headset, Auto, Wear). Read before the pause below.
                        val playRequested = player?.playWhenReady == true
                        // Back to paused, as iOS drops a failed item: Media3 keeps playWhenReady through an
                        // error, so the next load of this player, even a silent one, would start playing.
                        pause()
                        val failure = lastFailure
                        // A load nobody is waiting for (the launch restore, a sync's, one paused since) fails
                        // silently: an alert with no user action reads as a random error. A play
                        // asked for afterwards retries it, and that one alerts.
                        if (!playRequested) return
                        val book = _currentItem.value ?: return
                        scope.launch { sayItCannotPlay(appContext, book, failure.expiredServerId, failure.serverMissing, failure.connectionLost) }
                    }
                })

                // Restore last played item after controller is ready, unless a book is already being opened
                if (!isLoadingBook) startLoad(_playIntent.value) { restoreLastPlayedItem(appContext, it) }

                // Apply current speed and volume when player is ready
                mediaController.setPlaybackSpeed(_playbackSpeed.value)
                applyVolume(_volumeBoost.value, _playbackVolume.value)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, MoreExecutors.directExecutor())

        // Consolidate settings observation on background thread
        scope.launch(Dispatchers.IO) {
            launch {
                // The stored speed is the GLOBAL speed (saved only while Global Speed Control is on). It
                // only drives the player before a book is loaded; every load resolves the book's speed
                // itself (resolveSpeed) and setPlaybackSpeed applies user changes directly, so the pref
                // never fights a per-book speed nor races the launch restore.
                PlaybackSettingsManager.getSpeed(appContext).collectLatest { speed ->
                    if (_currentItem.value == null) _playbackSpeed.value = speed
                }
            }
            launch {
                PlaybackSettingsManager.getAutoSleepTimer(appContext).collectLatest { autoSleepTimerEnabled = it }
            }
            launch {
                PlaybackSettingsManager.getRewindInterval(appContext).collectLatest { _rewindInterval.value = it }
            }
            launch {
                PlaybackSettingsManager.getForwardInterval(appContext).collectLatest { _forwardInterval.value = it }
            }
            launch {
                PlaybackSettingsManager.getUseChapterContext(appContext).collectLatest { _useChapterContext.value = it }
            }
            launch {
                PlaybackSettingsManager.getSmartRewind(appContext).collectLatest { smartRewindEnabled = it }
            }
            launch {
                PlaybackSettingsManager.getSmartRewindLimit(appContext).collectLatest { smartRewindLimit = it }
            }
            launch {
                PlaybackSettingsManager.getVolumeBoost(appContext).collectLatest { boost ->
                    _volumeBoost.value = boost
                    launch(Dispatchers.Main) { applyVolume(boost, _playbackVolume.value) }
                }
            }
            launch {
                PlaybackSettingsManager.getVolume(appContext).collectLatest { volume ->
                    _playbackVolume.value = volume
                    launch(Dispatchers.Main) { applyVolume(_volumeBoost.value, volume) }
                }
            }
            launch {
                PlaybackSettingsManager.getAutoplayLibrary(appContext).collectLatest { autoplayLibrary = it }
            }
            launch {
                PlaybackSettingsManager.getAutoplayRestartFinished(appContext).collectLatest { autoplayRestartFinished = it }
            }
        }
    }

    private fun getRepository(context: Context): LibraryRepository {
        return repository ?: RoomLibraryRepository(context, AppDatabase.getDatabase(context).libraryDao())
    }

    /**
     * Whether loading [playItem]'s target should reset the position to 0:00. A finished book
     * restarts on a MANUAL tap always, and on an autoplay transition only when the restart-finished
     * preference is on (iOS parity: `autoplayRestartEnabled`); `fromBeginning` (library "Play from
     * beginning") always restarts. A sync's re-arm of another device's last played book ([isSyncRestore]) never
     * does: a finished book stays finished while it plays on there, and restarting it here would send 0 back.
     * Pure — pinned by PlaybackRestartDecisionTest.
     */
    internal fun shouldRestartFromZero(
        isFinished: Boolean,
        fromBeginning: Boolean,
        isAutoplayTransition: Boolean,
        autoplayRestartFinished: Boolean,
        isSyncRestore: Boolean = false,
    ): Boolean = (isFinished && !isSyncRestore && (!isAutoplayTransition || autoplayRestartFinished)) || fromBeginning

    /**
     * The loaded book's whole-book position in seconds, or null while the player isn't ready on it (a load or
     * transition in flight, a stream that failed and left the player idle, a volume whose timeline isn't built):
     * its position then isn't the book's, and can read 0.
     */
    fun loadedPositionSeconds(): Double? {
        val p = player ?: return null
        val item = _currentItem.value ?: return null
        if (item.uuid != _currentPlayable.value?.uuid) return null
        val timelineMissing = item.type == com.tortugapower.audiobookplayer.database.entities.ItemType.BOUND &&
            _currentPlayable.value?.timeline?.isEmpty != false
        if (!canReadLivePosition(_isTransitioning.value, p.playbackState, timelineMissing)) return null
        return controllerToWholeBookMs(p) / 1000.0
    }

    /** Whether the player's position is the loaded book's. Pure — pinned by LivePositionDecisionTest. */
    internal fun canReadLivePosition(isTransitioning: Boolean, playbackState: Int, timelineMissing: Boolean): Boolean =
        !isTransitioning && !timelineMissing &&
            (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_ENDED)

    /**
     * The speed a book loads at (iOS `SpeedService.getSpeed` + `LibraryService.getItemSpeed`): the
     * global speed when Global Speed Control is ON; else the speed of the book's folder when it is in
     * one ([inFolder]: `item.folder?.speed ?? item.speed`), or the book's own, to 2 decimals. A speed
     * never set is 1x (iOS stores 1 by default), and so is a non-positive one. Pure — pinned by
     * SpeedResolutionTest.
     */
    internal fun resolveSpeed(
        globalSpeedControl: Boolean,
        globalSpeed: Float,
        itemSpeed: Double?,
        inFolder: Boolean,
        folderSpeed: Double?,
    ): Float {
        val speed = when {
            globalSpeedControl -> globalSpeed
            inFolder -> folderSpeed?.toFloat() ?: 1.0f
            else -> itemSpeed?.toFloat() ?: 1.0f
        }
        // Rounded like a set speed: a stored one can carry float noise (an earlier build's 1.3000001, or
        // iOS's Float sent as a Double, 1.2999999523)
        return if (speed > 0f) roundedSpeed(speed).toFloat() else 1.0f
    }

    /** [resolveSpeed] straight from DataStore, so the launch restore can't race the pref collectors. */
    private suspend fun speedFor(context: Context, item: LibraryItemEntity): Float {
        val parentPath = item.relativePath?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }
        val folder = parentPath?.let { getRepository(context).getItemByPath(it) }
        return resolveSpeed(
            globalSpeedControl = PlaybackSettingsManager.getGlobalSpeedControl(context).first(),
            globalSpeed = PlaybackSettingsManager.getSpeed(context).first(),
            itemSpeed = item.speed,
            inFolder = folder != null,
            folderSpeed = folder?.speed,
        )
    }

    /**
     * Remote-streaming gate (iOS parity: `PlayerLoaderService.loadPlayer` throws `fileMissing`): a
     * not-downloaded item — BookPlayer cloud OR a Jellyfin/ABS stream item — needs an active
     * LITE/PRO session to play. Gated on the ACCOUNT, not the stored URL: presigned URLs stay
     * valid for days after sign-out and must not keep playing. Applied by [playItem] (with the
     * file-missing error) AND by [restoreLastPlayedItem] (silently — a cold start just restores
     * nothing), so the restore path can't resurrect a book the gate would block.
     */
    private suspend fun remoteStreamingBlocked(
        context: Context,
        item: LibraryItemEntity,
        processedDir: File,
    ): Boolean = withContext(Dispatchers.IO) {
        val fileExists = item.relativePath?.let { File(processedDir, it).exists() } ?: false
        if (fileExists) return@withContext false
        val account = com.tortugapower.audiobookplayer.repository.RoomAccountRepository(
            AppDatabase.getDatabase(context).accountDao()
        ).getAccount()
        !TaskAccessPolicy.canStreamRemoteItems(account?.tier)
    }

    /** Back-fill embedded artwork for any item missing it (extract -> save -> persist). Runs on IO. */
    private suspend fun extractMissingArtwork(items: List<LibraryItemEntity>, context: Context) {
        val processedDir = File(context.filesDir, "Processed")
        val artworkDir = File(context.filesDir, "Artworks")
        for (entity in items) {
            if (entity.artworkURL != null) continue
            val file = File(processedDir, entity.relativePath ?: "")
            if (!file.exists()) continue
            if (!artworkDir.exists()) artworkDir.mkdirs()
            val artworkFile = File(artworkDir, "${entity.uuid}.jpg")
            if (ArtworkManager.extractAndSaveArtwork(file, artworkFile)) {
                entity.artworkURL = artworkFile.absolutePath
                getRepository(context).updateItemArtwork(entity)
            }
        }
    }

    /**
     * Extract & store a single BOOK's embedded chapters on first play if none are stored yet — covers
     * synced books and imports predating chapter extraction (iOS's loadChaptersIfNeeded parity).
     */
    private suspend fun ensureChaptersExtracted(item: LibraryItemEntity, context: Context) {
        if (item.type != com.tortugapower.audiobookplayer.database.entities.ItemType.BOOK) return
        val repo = getRepository(context)
        if (repo.getChaptersForBook(item.uuid).first().isNotEmpty()) return
        val file = File(File(context.filesDir, "Processed"), item.relativePath ?: return)
        if (!file.exists()) return
        val extracted = ChapterExtractionService.extractChapterEntities(file, item.uuid, (item.duration * 1000).toLong())
        val toStore = if (extracted.isNotEmpty()) {
            extracted
        } else {
            // No embedded chapters: persist ONE synthetic chapter spanning the file so we don't re-read
            // and re-parse the whole file (up to the 64 MB moov / 16 MB ID3 scan) on every subsequent
            // play — for a BOUND book that otherwise repeats per sub-book on each play/restore. This
            // mirrors PlayableItemBuilder's synthetic fallback, so the flattened chapter list is identical.
            listOf(
                com.tortugapower.audiobookplayer.database.entities.ChapterEntity(
                    bookUuid = item.uuid,
                    title = item.title,
                    start = 0.0,
                    duration = item.duration,
                    index = 0
                )
            )
        }
        // Idempotent (delete-then-insert in one transaction): the isNotEmpty() guard above is only an
        // optimization to skip re-parsing, not a lock — two concurrent first-play loads of the same
        // synced book can both pass it. The transactional replace means the book ends with exactly one
        // set of chapters, never a doubled list. See PR #20 review.
        repo.replaceChaptersForBook(item.uuid, toStore)
    }

    // Files we've already attempted a remote chapter fetch for this process, so we don't re-download the
    // moov on every play of a not-downloaded book. Not persisted (a failed/empty remote fetch must NOT
    // block real extraction once the file is downloaded, unlike the local synthetic-chapter marker).
    private val remoteChapterAttempts = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * Best-effort audio file extension for picking the chapter parser, from most to least reliable:
     * the item's `relativePath`, then its `originalFileName` (set for external items whose relativePath
     * is null, e.g. AudiobookShelf), then the remote URL's last path segment with any query/fragment
     * stripped. A streaming URL like `Items/<id>/Download` yields no extension → we fall
     * through rather than mis-detecting. Pure (no Android APIs) so it's unit-tested. Lowercased, no dot.
     */
    internal fun audioExtensionFor(item: LibraryItemEntity, url: String): String {
        val fromUrl = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        for (candidate in listOfNotNull(item.relativePath, item.originalFileName, fromUrl)) {
            val ext = candidate.substringAfterLast('.', "")
            if (ext.length in 1..5 && ext.all { it.isLetterOrDigit() }) return ext.lowercase()
        }
        return ""
    }

    /**
     * Background (non-blocking) embedded-chapter extraction for OFFLOADED/streamed files: range-fetch the
     * metadata region over HTTP and persist the chapters (iOS `loadChaptersIfNeeded` on a streamed asset).
     * A single book then refreshes its timeline live; a bound book persists only (shows next reload —
     * matching iOS, which doesn't rebuild the active bound timeline mid-session). At most once per file
     * per process; downloaded files are left to the local [ensureChaptersExtracted] path.
     */
    private fun extractRemoteChaptersInBackground(context: Context, item: LibraryItemEntity, isBound: Boolean) {
        scope.launch(Dispatchers.IO) {
            try {
                val processedDir = File(context.filesDir, "Processed")
                val repo = getRepository(context)
                val targets = if (isBound) {
                    repo.getItemsInPathSync(item.relativePath ?: "")
                        .filter { it.type == com.tortugapower.audiobookplayer.database.entities.ItemType.BOOK }
                } else {
                    listOf(item)
                }
                val pending = targets.filter { sub ->
                    val rp = sub.relativePath
                    if (rp != null && File(processedDir, rp).exists()) return@filter false          // downloaded → local path handles it
                    if (repo.getChaptersForBook(sub.uuid).first().isNotEmpty()) return@filter false // already have chapters
                    // Bound the per-process dedup set (clear on overflow — a re-attempt is harmless).
                    if (remoteChapterAttempts.size >= REMOTE_ATTEMPT_CAP) remoteChapterAttempts.clear()
                    remoteChapterAttempts.add(sub.uuid)                                             // false: attempted this session
                }
                // Playback has just resolved and saved these URLs: only books still without one are looked
                // up (one lookup for the lot — a streamed volume's books share their server item).
                repo.resolveStreamingUrls(pending.filter { it.remoteURL.isNullOrEmpty() })
                var extractedAny = false
                for (sub in pending) {
                    val url = sub.remoteURL?.takeIf { it.isNotEmpty() } ?: continue
                    val ext = audioExtensionFor(sub, url)
                    val headers = MediaServerSessions.shared(context).headersFor(url)
                    val chapters = ChapterExtractionService.extractChapterEntitiesRemote(
                        url, headers, ext, sub.uuid, (sub.duration * 1000).toLong()
                    )
                    // Only persist a genuinely multi-chapter result (a single span adds nothing over the
                    // synthetic fallback, and persisting it would wrongly block real extraction after download).
                    if (chapters.size > 1) {
                        repo.replaceChaptersForBook(sub.uuid, chapters)
                        extractedAny = true
                    }
                }
                // Single book: swap in the richer chapter list live (bound = persist-only per iOS).
                if (extractedAny && !isBound && _currentItem.value?.uuid == item.uuid) {
                    rebuildCurrentPlayableChapters(context, item.uuid)
                }
            } catch (e: Exception) {
                android.util.Log.e("PlaybackManager", "Remote chapter extraction failed: ${e.message}")
            }
        }
    }

    /**
     * Rebuild the current SINGLE book's in-memory playable from freshly-stored chapters (no player
     * reload — one file, chapters are virtual), so the chapter list / notification title / `<>` nav
     * update live mid-playback. No-op if the current item changed while the remote fetch ran.
     */
    private suspend fun rebuildCurrentPlayableChapters(context: Context, uuid: String) {
        if (_currentItem.value?.uuid != uuid) return
        val fresh = getRepository(context).getItemById(uuid) ?: return
        if (fresh.type == com.tortugapower.audiobookplayer.database.entities.ItemType.BOUND) return
        val chapters = getRepository(context).getChaptersForBook(uuid).first()
        val playable = PlayableItemBuilder.buildSingle(fresh, chapters)
        withContext(Dispatchers.Main) {
            if (_currentPlayable.value?.uuid != uuid) return@withContext
            _currentPlayable.value = playable
            refreshCurrentChapterIndex()
        }
    }

    /**
     * Build the Media3 playlist for a [playable]: one MediaItem per backing file (see
     * [PlayableItem.fileGroups]). A file holding a single chapter (e.g. a BOUND sub-book) shows that
     * chapter's title; a file holding the whole book shows the book title. Artwork falls back to the
     * book's. This is the one place MediaItems are built for both BOUND and single books.
     */
    private fun buildMediaItems(playable: PlayableItem, processedDir: File): List<MediaItem> {
        return playable.fileGroups().map { group ->
            val first = group.first()
            val file = first.relativePath?.let { File(processedDir, it) }
            val uri = when {
                file != null && file.exists() -> android.net.Uri.fromFile(file)
                !first.remoteURL.isNullOrEmpty() -> android.net.Uri.parse(first.remoteURL)
                else -> android.net.Uri.EMPTY
            }
            val mediaTitle = if (group.size == 1) first.title else playable.title
            val artwork = first.artworkURL ?: playable.artworkURL
            val fallbackAuthor = unknownAuthorLabel
            MediaItem.Builder()
                .setMediaId(first.uuid.ifEmpty { first.relativePath ?: "${playable.uuid}#${first.index}" })
                .setUri(uri)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(mediaTitle)
                        .setArtist(playable.author ?: fallbackAuthor)
                        .setAlbumTitle(playable.title)
                        .setArtworkUri(artwork?.let {
                            if (it.startsWith("http")) android.net.Uri.parse(it)
                            else android.net.Uri.fromFile(File(it))
                        })
                        .build()
                )
                .build()
        }
    }

    private fun startProgressTracker(context: Context) {
        progressTrackerJob?.cancel()
        progressTrackerJob = scope.launch {
            while (_isPlaying.value) {
                // Tick fast (smooth seek bar) only while something is actually collecting positionMs.
                // PlayerScreen's collectAsStateWithLifecycle unsubscribes when the Activity isn't
                // RESUMED (screen off / backgrounded — even with the player open), so subscriptionCount
                // is 0 then and we fall back to the slow cadence: no 500ms wake-ups with no consumer.
                // The subscriptionCount observer in initialize restarts this loop the moment a collector
                // reappears, so the fast rate resumes promptly.
                val step = PlaybackTickPolicy.tickStepMs(_positionMs.subscriptionCount.value > 0)
                kotlinx.coroutines.delay(step)
                if (!_isPlaying.value) break
                // Emit the live WHOLE-BOOK position for the UI (positionMs is whole-book; invert the
                // session window, which may be per-chapter or whole-book).
                _positionMs.value = currentWholeBookMs()
                // Advance the whole-book chapter index at the same cadence (covers embedded chapters
                // within a file, which fire no MediaItem transition).
                refreshCurrentChapterIndex()
                // Persist progress on a ~10s WALL-CLOCK cadence (field-backed, so loop restarts don't
                // reset it and push persistence back indefinitely).
                val now = System.currentTimeMillis()
                if (PlaybackTickPolicy.shouldPersist(now, lastProgressPersistMs)) {
                    lastProgressPersistMs = now
                    updateProgress(context)
                    StatisticsManager.updateActiveSessionDuration(context)
                }
            }
        }
    }

    /** Saves where the playing book is and waits for the save: its row can trail the player by a save's interval. */
    suspend fun saveProgressNow(context: Context) {
        updateProgress(context)?.join()
    }

    /**
     * Saves the player's position to the book it holds ([currentPlayable]). The current item can be another one, still
     * loading, whose place this isn't. The save it started, or null when there was nothing to save.
     *
     * A save dates the book as played now, and the newest date wins on the server. So a book that isn't playing is
     * saved only as it pauses ([paused]), ends or is sought: saved again later, as another book loads, its old place
     * would replace the one another device has played to since.
     */
    private fun updateProgress(
        context: Context,
        forceFinished: Boolean = false,
        sought: Boolean = false,
        paused: Boolean = false,
        unfinishes: Boolean = false,
    ): Job? {
        if (!_isPlaying.value && !paused && !forceFinished && !sought) return null
        val playable = _currentPlayable.value ?: return null
        val item = _currentItem.value?.takeIf { it.uuid == playable.uuid }
        // The current book is in the player but not ready: all there is to read is where it starts
        if (item != null && _isTransitioning.value) {
            // A place the listener picks: smart rewind doesn't count from before. Its own seek dates nothing: the book wasn't
            // heard, and another device's play can still be the newest.
            if (sought && held.unheard?.wentBack != true) item.lastPlayDate = System.currentTimeMillis()
            return null
        }
        val p = player ?: return null
        
        // Safety: Only update if the player is actually on an item in this context
        val isPlayerActive = p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING
        if (!isPlayerActive && !forceFinished && !(sought && p.playerError != null)) return null

        if (playable.isBoundBook && playable.timeline.isEmpty) return null // no files to be in
        // Whole-book seconds, inverting whatever window the session presents (book/chapter/single) on the
        // calling (main) thread before any IO hop.
        val currentPos = controllerToWholeBookMs(p) / 1000.0

        val totalDuration = item?.duration ?: playable.duration
        val reachedEnd = forceFinished || FinishedPolicy.isAtEnd(currentPos, totalDuration)
        // The player's copy too, as on iOS: the player's Mark as finished/unfinished reads the flag, and a listing asks
        // it whether the server's last play is newer (ContentsListing), which this device's own isn't. Not its
        // percentage, which nothing reads from it.
        val playedAt = System.currentTimeMillis()
        if (reachedEnd) item?.isFinished = true
        item?.currentTime = currentPos
        item?.lastPlayDate = playedAt

        // Never un-finishes the book, as iOS's playback saves don't: Mark as unfinished, the library's Jump to start,
        // a restart from 0 and another device's newer play do, the last two once it plays ([unfinishes])
        return scope.launch(Dispatchers.IO) {
            if (unfinishes) getRepository(context).updateItemProgress(playable.uuid, currentPos, isFinished = false)
            else getRepository(context).savePlaybackProgress(playable.uuid, currentPos, reachedEnd, playedAt)
        }
    }

    private fun applyVolume(boost: Boolean, volume: Float) {
        // Player.setVolume only accepts 0.0 to 1.0.
        // Boost is handled by LoudnessEnhancer in AudioPlayerService.
        player?.volume = volume.coerceIn(0.0f, 1.0f)
    }

    /**
     * Where the book in the player goes on from when it was [lastPlayed] at [wholeBookMs]: smart rewind takes it back a
     * little, by how long ago that was, as on iOS. Asked before the play: after it, the start is heard twice, and a stream
     * buffers again.
     */
    private fun rewound(wholeBookMs: Long, lastPlayed: Long?): Long {
        if (!smartRewindEnabled || lastPlayed == null) return wholeBookMs
        val chapterStartMs = _currentPlayable.value?.chapterAt(wholeBookMs)?.let { (it.start * 1000).toLong() } ?: 0L
        val pauseSecs = (System.currentTimeMillis() - lastPlayed) / 1000
        return wholeBookMs - smartRewindMs(pauseSecs, smartRewindLimit, wholeBookMs - chapterStartMs)
    }

    /** Takes the book in the player back from [atMs], or from where it is ([rewound]): as a seek by the user, which saves it */
    private fun goBack(atMs: Long? = null, lastPlayed: Long? = _currentItem.value?.lastPlayDate) {
        val here = currentWholeBookMs()
        val to = rewound(atMs ?: here, lastPlayed)
        if (to != here) seekWholeBook(to)
    }

    /** Plays the book in the player from [atMs], or from where it is, a little back: only once until it's heard */
    private fun goBackAndPlay(
        atMs: Long? = null,
        lastPlayed: Long? = _currentItem.value?.lastPlayDate,
        unfinishes: Boolean = held.unheard?.unfinishes == true,
    ) {
        val unheard = held.unheard
        // Before the seek, whose own listener reads it
        held.stage = Stage.Unheard(isReady = unheard?.isReady != false, wentBack = true, unfinishes = unfinishes)
        if (atMs != null || unheard?.wentBack != true) goBack(atMs, lastPlayed)
        player?.play()
    }

    /**
     * How far smart rewind goes back after a pause of [pauseSecs]: not at all after a very short one, and never past
     * the start of the chapter playing (iOS `handleSmartRewind`: `min(rewindTimeMin, timeInChapter, timePassed)`). Back in the
     * previous chapter, an end-of-chapter sleep timer would fire again right after a resume.
     * Pure — pinned by SmartRewindTest.
     */
    internal fun smartRewindMs(pauseSecs: Long, limitSecs: Int, timeInChapterMs: Long): Long {
        if (pauseSecs < 2) return 0L
        val rewindSecs = (pauseSecs / 10 + 2).coerceAtMost(limitSecs.toLong())
        return (rewindSecs * 1000L).coerceAtMost(timeInChapterMs.coerceAtLeast(0L))
    }

    fun syncLastPlayed(context: Context, item: LibraryItemEntity) {
        // On Main, and AWAIT the controller (+ the local restore) rather than bailing on player == null: the
        // fetch-triggered re-arm frequently lands before the MediaController has connected (cold sign-in),
        // and returning early there silently dropped the re-arm, leaving the stale locally-restored book.
        scope.launch {
            awaitPlayer() ?: return@launch
            awaitLoad()
            if (isPlaying.value) return@launch // never override active playback, nor a book just asked for

            // Same item and near-identical position — skip to avoid an unnecessary reload.
            val current = _currentItem.value
            if (current?.uuid == item.uuid && Math.abs(current.currentTime - item.currentTime) < 2.0) {
                return@launch
            }

            android.util.Log.d("PlaybackManager", "🔄 Syncing last played item from remote: ${item.title} at ${item.currentTime}s")
            playItem(context, item, autoplay = false, isSyncRestore = true)
        }
    }

    fun playItem(
        context: Context,
        item: LibraryItemEntity,
        autoplay: Boolean = true,
        // Restart from 0:00 even if the book isn't finished (library "Play from beginning"). Handled in
        // here — not by the caller mutating the entity — so the seek below can't race the async DB reset.
        fromBeginning: Boolean = false,
        isAutoplayTransition: Boolean = false,
        // A sync placing the player at another device's last played book: a finished one isn't restarted
        isSyncRestore: Boolean = false,
        // Whether the player screen opens once it plays
        showPlayer: Boolean = true,
    ) {
        if (autoplay && blockedByStorage()) return
        if (item.uuid == _currentItem.value?.uuid) {
            val ongoing = finding
            // Already loading: that goes on, now to play
            if (ongoing != null && autoplay) {
                ongoing.showPlayer = showPlayer
                askedToPlay(if (isAutoplayTransition) PlayIntent.AUTOPLAY else PlayIntent.USER)
                return
            }
            // Already playing: just show the player
            if (ongoing == null && player?.isPlaying == true) {
                _showPlayerScreen.value = true
                return
            }
        }

        val startsOver =
            shouldRestartFromZero(item.isFinished, fromBeginning, isAutoplayTransition, autoplayRestartFinished, isSyncRestore)
        val shown = if (startsOver) startedOver(item) else item
        val intent = when {
            !autoplay -> PlayIntent.NONE
            isAutoplayTransition -> PlayIntent.AUTOPLAY
            else -> PlayIntent.USER
        }
        // A play that comes later than a silent load isn't a tap on its book: the player screen stays closed
        startLoad(intent, showPlayer = autoplay && showPlayer) { load ->
            // Its own row: a caller's can be older, or without the media server it streams from (the widget's, the watch's)
            val book = getRepository(context).getItemById(item.uuid) ?: item
            val processedDir = File(context.filesDir, "Processed")
            if (remoteStreamingBlocked(context, book, processedDir)) {
                val alerts = _playIntent.value.waits
                giveUpLoad(context)
                // Same wording as iOS's BPPlayerError.fileMissing — deliberately does NOT suggest
                // signing in (we don't know whether this user even has a subscription to restore).
                if (alerts) _playbackError.value =
                    context.getString(R.string.playback_error_file_missing) + "\n" + (book.relativePath ?: "")
                return@startLoad
            }
            silenceHeldBook()
            val found = resolveBook(context, book, load, startsOver)
            if (found != null) {
                connectedPlayer() // a book opened from a widget or a link can be ready before it, as the app starts
                putInPlayer(load, atNewestPlay(load, found))
                return@startLoad
            }
            // Nothing playable resolved (e.g. no backing files / all URIs empty). Alerts only if somebody is waiting
            // for it to play: the post-fetch last-played re-arm loads in silence, and an alert popping without a user
            // action reads as a random error (found in the stable-hostId E2E: a fresh sign-in on a second device
            // auto-loaded a media-server book and alerted before the user touched anything). A real tap on the same
            // book loads it again and surfaces the right dialog then.
            val alerts = _playIntent.value.waits
            giveUpLoad(context)
            if (alerts) sayItCannotPlay(context, book, load.expiredServerId, load.serverMissing)
        }
        // Resolving the book re-seeds the same position once the timeline is known.
        showAsCurrent(context, shown, positionMs = (shown.currentTime * 1000).toLong())
        if (autoplay && !isAutoplayTransition) restartAutoSleepTimer()
    }

    /** Says why [item], which somebody is waiting for, can't play. One thing: what the user can do about it, if anything. */
    private suspend fun sayItCannotPlay(
        context: Context,
        item: LibraryItemEntity,
        expiredServerId: Long?,
        serverMissing: Boolean,
        connectionLost: Boolean = false,
    ) {
        if (expiredServerId != null) {
            _expiredStream.value = ExpiredStream(expiredServerId, item.uuid)
            return
        }
        val processedDir = File(context.filesDir, "Processed")
        // Its own row: a caller's can come without the media server it streams from
        val book = getRepository(context).getItemById(item.uuid) ?: item
        // Cross-device external item with no matching local server: the connect-your-server prompt
        // INSTEAD of the generic error (never both).
        val missing = missingExternalServerPrompt(serverMissing, book, processedDir, connectionLost)
        if (missing != null) {
            _missingExternalServer.value = missing
        } else {
            val lastSource = determineLastTriedSource(context, book, processedDir)
            _playbackError.value = context.getString(R.string.playback_error_cannot_play, lastSource)
        }
    }

    /**
     * Stops the book before as another one is asked for, as iOS does. Its place is saved as it stops. A paused one is
     * paused again: headphones unplugged from now on are told apart from the last time (forgetPlay).
     */
    private fun silenceHeldBook() {
        finding?.let { if (it.beforeIs == Before.PLAYING) it.beforeIs = Before.SILENCED }
        player?.pause()
    }

    /** [item] as it is once it starts over */
    private fun startedOver(item: LibraryItemEntity): LibraryItemEntity =
        item.copy(currentTime = 0.0, percentCompleted = 0.0, isFinished = false).also { it.externalResources = item.externalResources }

    /** What the player needs of a book: its model and files, and where in them it goes on */
    private class ResolvedBook(
        val item: LibraryItemEntity,
        val playable: PlayableItem,
        val files: List<MediaItem>,
        val speed: Float,
        /** [Stage.Unheard.unfinishes] */
        val unfinishes: Boolean,
    )

    /** A whole-book time in the player's coordinates (file + offset). For a single BOOK it's the offset. */
    private fun PlayableItem.filePosition(wholeBookMs: Long): BoundTimeline.PlayerPosition =
        if (isBoundBook) timeline.toLocal(wholeBookMs) else BoundTimeline.PlayerPosition(0, wholeBookMs)

    /** Gathers the backing items, back-fills any missing artwork, then builds the playback model. Null: nothing to play. */
    private suspend fun resolveBook(context: Context, book: LibraryItemEntity, load: Load, startsOver: Boolean = false): ResolvedBook? {
        val isBound = book.type == com.tortugapower.audiobookplayer.database.entities.ItemType.BOUND
        val processedDir = File(context.filesDir, "Processed")
        val (playable, refreshed) = buildPlayableModel(context, book, isBound, processedDir, load)
        val files = withContext(Dispatchers.IO) { buildMediaItems(playable, processedDir) }.ifEmpty { return null }
        val item = if (startsOver) startedOver(refreshed) else refreshed
        return ResolvedBook(item, playable, files, speedFor(context, item), unfinishes = startsOver)
    }

    /** [found], from where another device last played it if that was after this one. Asked only for somebody who waits for it. */
    private suspend fun atNewestPlay(load: Load, found: ResolvedBook): ResolvedBook {
        val newer = if (_playIntent.value.waits) newerPlay(found.item, load.cloudAnswer) else null
        if (newer == null) return found
        val item = found.item.copy(
            currentTime = newer.currentTime, percentCompleted = LibraryContentsSync.normalizedRemotePercent(newer),
            isFinished = newer.isFinished, lastPlayDate = newer.playedAtMs,
        ).also { it.externalResources = found.item.externalResources }
        val fromStart = shouldRestartFromZero(
            FinishedPolicy.isAtEnd(newer.currentTime, item.duration), false,
            isAutoplayTransition = _playIntent.value == PlayIntent.AUTOPLAY, autoplayRestartFinished = autoplayRestartFinished,
        )
        return ResolvedBook(
            if (fromStart) startedOver(item) else item, found.playable, found.files, found.speed,
            unfinishes = fromStart || !newer.isFinished,
        )
    }

    /**
     * The play-time check, as iOS's (`SyncService.newerPlay`): what the server has of [book] if another device played it
     * after this one did, whichever way it moved it, else null. This device's own place would be sent as the newest play,
     * and replace that one. Without an answer in [PLAY_TIME_CHECK_MS] the play starts from here, and a later one is dropped.
     * [answer]: the cloud's, when the book's link was just asked for: the same request.
     */
    private suspend fun newerPlay(book: LibraryItemEntity, answer: CloudAnswer? = null): SyncableItem? {
        val context = appContext ?: return null
        val listing = if (answer != null) answer.listing else try {
            if (getRepository(context).isCloudSyncActive()) BookUrlRefresh.cloudListing(PLAY_TIME_CHECK_MS)(book) else null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null // no network
        }
        // The book's date is read now, not when the server was asked: a seek meanwhile is this device's newest play
        return listing?.content?.firstOrNull { it.uuid.equals(book.uuid, ignoreCase = true) }
            ?.takeIf { isNewerPlay(it.lastPlayDateTimestamp, book.lastPlayDate) }
    }

    private val SyncableItem.playedAtMs: Long get() = ((lastPlayDateTimestamp ?: 0.0) * 1000).toLong()

    /**
     * Puts [found] in the player, playing if somebody is waiting for it. Nothing here may suspend: a position read halfway
     * would be the book before's.
     */
    private fun putInPlayer(load: Load, found: ResolvedBook) {
        val p = player ?: return
        val play = _playIntent.value.waits
        val showPlayer = finding?.showPlayer == true
        load.stage = Stage.Unheard(isReady = false, wentBack = play, unfinishes = found.unfinishes)
        _currentItem.value = found.item
        _currentPlayable.value = found.playable
        // BOUND books expose a whole-book timeline to the session; single books pass through.
        _currentTimeline.value = if (found.playable.isBoundBook) found.playable.timeline else null
        val savedMs = (found.item.currentTime * 1000).toLong()
        val positionMs = if (play) rewound(savedMs, found.item.lastPlayDate) else savedMs
        // Whole-book, for the UI: the player isn't ready on it yet
        _positionMs.value = positionMs
        _playbackSpeed.value = found.speed

        val start = found.playable.filePosition(positionMs)
        p.setMediaItems(found.files, start.mediaItemIndex, start.positionMs)
        p.prepare()
        if (play) {
            p.play()
            if (showPlayer) _showPlayerScreen.value = true
        } else {
            // A silent load never plays, as iOS's load(autoplay: false): Media3 keeps playWhenReady from
            // before, on after a book played to its end, so the new book would start by itself.
            p.pause()
        }
        p.setPlaybackSpeed(found.speed)
        applyVolume(_volumeBoost.value, _playbackVolume.value)
    }

    /** The book looked for came to nothing. The player still holds the one before: it stays, as on iOS, and plays on if it was. */
    private suspend fun giveUpLoad(context: Context) {
        _currentPlayable.value?.let { getRepository(context).getItemById(it.uuid) }
            ?.let { showAsCurrent(context, it, positionMs = currentWholeBookMs()) }
        val left = finding ?: return
        load = left.before
        when {
            !_playIntent.value.waits || left.beforeIs == Before.PAUSED -> setPlayIntent(PlayIntent.NONE)
            left.beforeIs == Before.SILENCED -> goBackAndPlay()
            else -> player?.play() // it's playing still, or about to: this one was refused before it was silenced
        }
    }

    /** Makes [item] the book the app shows, at the whole-book [positionMs], and the one it opens with next time */
    private fun showAsCurrent(context: Context, item: LibraryItemEntity, positionMs: Long) {
        _currentItem.value = item
        _positionMs.value = positionMs
        // Update navigation states
        scope.launch(Dispatchers.IO) {
            val repo = getRepository(context)
            val next = repo.getAdjacentItem(item.uuid, next = true) != null
            val prev = repo.getAdjacentItem(item.uuid, next = false) != null
            launch(Dispatchers.Main) {
                _hasNextItem.value = next
                _hasPreviousItem.value = prev
            }
        }
        scope.launch {
            PlaybackSettingsManager.setLastItemUuid(context, item.uuid)
        }
    }

    // On IO: both call sites launch on the Main-dispatcher [scope], and the File.exists checks below
    // (one per sub-item for a BOUND book) are blocking disk reads that don't belong on the main thread.
    private suspend fun determineLastTriedSource(
        context: Context,
        item: LibraryItemEntity,
        processedDir: File,
    ): String = withContext(Dispatchers.IO) {
        val isBound = item.type == com.tortugapower.audiobookplayer.database.entities.ItemType.BOUND
        val hasLocalFile = if (isBound) {
            val subItems = getRepository(context).getItemsInPathSync(item.relativePath ?: "")
            subItems.isNotEmpty() && subItems.all { sub ->
                val file = sub.relativePath?.let { File(processedDir, it) }
                file != null && file.exists()
            }
        } else {
            val file = item.relativePath?.let { File(processedDir, it) }
            file != null && file.exists()
        }

        val hasExternalResource = item.externalResources.any { it.providerName != "hardcover" }

        val sourceResId = when {
            hasLocalFile -> R.string.playback_source_file_system
            hasExternalResource -> R.string.playback_source_external_resource
            !item.remoteURL.isNullOrEmpty() -> R.string.playback_source_server_url
            item.relativePath != null -> R.string.playback_source_file_system
            else -> R.string.playback_source_server_url
        }
        context.getString(sourceResId)
    }

    /**
     * The server to prompt "connect your server" for after [item] failed to play, or null when connecting one
     * wouldn't help: [ExternalServiceUtils.missingServerPrompt] decides. [connectionLost]: it failed for lack of a
     * connection, so its cloud link may have a file after all.
     */
    private suspend fun missingExternalServerPrompt(
        serverMissing: Boolean,
        item: LibraryItemEntity,
        processedDir: File,
        connectionLost: Boolean = false,
    ): ExternalServiceUtils.MissingServer? = withContext(Dispatchers.IO) {
        val hasLocalFile = item.relativePath?.let { File(processedDir, it).exists() } == true
        // Pure decision lives in ExternalServiceUtils (testable without this singleton).
        ExternalServiceUtils.missingServerPrompt(
            serverMissing, item.externalResources, hasLocalFile,
            hasRemoteUrl = !item.remoteURL.isNullOrEmpty(),
            connectionLost = connectionLost,
        )
    }

    fun playItemByPath(context: Context, path: String, autoplay: Boolean = true, showPlayer: Boolean = true) {
        scope.launch(Dispatchers.IO) {
            val item = getRepository(context).getItemByIdOrPath(path)
            if (item != null) {
                launch(Dispatchers.Main) {
                    playItem(context, item, autoplay = autoplay, showPlayer = showPlayer)
                    if (!autoplay) pause() // the same book, already playing
                    // A load that plays opens the player itself
                    if (!showPlayer || !autoplay) _showPlayerScreen.value = showPlayer
                }
            } else {
                // e.g. a stale Android Auto browse row for a deleted/moved item — don't silently vanish.
                android.util.Log.w("PlaybackManager", "playItemByPath: no library item for path '$path'")
            }
        }
    }

    /** Builds the in-memory playback model (chapters, artwork back-fill, timeline) for [item]. Off the
     *  main thread. */
    private suspend fun buildPlayableModel(
        context: Context,
        item: LibraryItemEntity,
        isBound: Boolean,
        processedDir: File,
        load: Load
    ): Pair<PlayableItem, LibraryItemEntity> = withContext(Dispatchers.IO) {
        val refreshedItem = refreshRemoteUrlsIfNecessary(context, item, isBound, processedDir, load)
        val p = if (isBound) {
            val subItems = getRepository(context).getItemsInPathSync(refreshedItem.relativePath ?: "")
            val books = subItems.filter { it.type == com.tortugapower.audiobookplayer.database.entities.ItemType.BOOK }
            extractMissingArtwork(books, context)
            books.forEach { ensureChaptersExtracted(it, context) }
            val chaptersBySubBook = books.associate {
                it.uuid to getRepository(context).getChaptersForBook(it.uuid).first()
            }
            PlayableItemBuilder.buildBound(refreshedItem, subItems, chaptersBySubBook)
        } else {
            extractMissingArtwork(listOf(refreshedItem), context)
            ensureChaptersExtracted(refreshedItem, context)
            PlayableItemBuilder.buildSingle(refreshedItem, getRepository(context).getChaptersForBook(refreshedItem.uuid).first())
        }
        // Fire-and-forget: for offloaded/streamed files, range-fetch embedded chapters in the background
        // (doesn't block play start). Single book refreshes its timeline live; bound persists for reload.
        extractRemoteChaptersInBackground(context, refreshedItem, isBound)
        Pair(p, refreshedItem)
    }

    /** Pause playback (no-op if already paused). Used by the sleep timer so it never accidentally resumes. */
    fun pause() {
        forgetPlay()
        player?.pause()
    }

    /** Nobody wants the play that waits any more: paused, or the player's own pause (headphones unplugged, sound lost) */
    internal fun forgetPlay() = setPlayIntent(PlayIntent.NONE)

    /**
     * Every play and pause that reaches the session's player ([com.tortugapower.audiobookplayer.service.BookTimelinePlayer]).
     * Returns whether the player is to do it. [fromApp]: this object's own, already decided here.
     */
    internal fun onSessionPlayWhenReady(playWhenReady: Boolean, fromApp: Boolean): Boolean {
        if (!playWhenReady) {
            if (!fromApp) forgetPlay()
            return true
        }
        if (!fromApp) {
            // Told already, and another app took the sound for a moment: the player asks for it back
            if (isPlaying.value && !_playIntent.value.waits) return true
            askedToPlay() // it tells the player itself, once it's known where from
            return false
        }
        if (!isLoadingBook) setPlayIntent(PlayIntent.NONE) // the player is told; else it's an earlier play, arriving as another book was asked for
        return true
    }

    /**
     * Somebody asks to play what the app shows. A book still loading plays once it's there. One the player hasn't got (it
     * was refused) or failed on is loaded again, as on iOS: its link can be dead, or its server back or signed in to since.
     */
    private fun askedToPlay(by: PlayIntent = PlayIntent.USER) {
        if (isPlaying.value) return
        // As the app starts, before its controller is connected, the last book is still to load
        if (isLoadingBook || player == null) {
            setPlayIntent(by)
        } else {
            // An empty player told to play would do it with the next book put in it, a sync's too
            val shown = _currentItem.value ?: return
            if (shown.uuid != _currentPlayable.value?.uuid || load.stage == Stage.Failed) {
                appContext?.let { playItemByPath(it, shown.uuid, showPlayer = _showPlayerScreen.value) }
                return
            }
            playHeldBook(shown, by)
        }
        if (by == PlayIntent.USER) restartAutoSleepTimer()
    }

    /** Plays [book], which the player holds, from where another device last played it if that was after this one ([newerPlay]) */
    private fun playHeldBook(book: LibraryItemEntity, by: PlayIntent) {
        val p = player ?: return
        // Read before the wait, which shows the player as buffering
        val ended = p.playbackState == Player.STATE_ENDED
        val lastPlayed = book.lastPlayDate
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        setPlayIntent(by)
        check?.cancel()
        check = scope.launch {
            val newer = newerPlay(book)
            if (!_playIntent.value.waits) return@launch // paused meanwhile: the next play asks again
            when {
                newer != null -> playFrom(book, newer.currentTime, newer.isFinished, newer.playedAtMs)
                // Not sought meanwhile
                ended && book.lastPlayDate == lastPlayed -> playFrom(book, book.duration, finished = true, lastPlayed)
                else -> goBackAndPlay()
            }
        }
    }

    /** Plays [book], which the player holds, from [at], where it was [lastPlayed]. Left at its end, it starts over, as on iOS. */
    private fun playFrom(book: LibraryItemEntity, at: Double, finished: Boolean, lastPlayed: Long?) {
        val fromStart = FinishedPolicy.isAtEnd(at, book.duration)
        val unfinishes = fromStart || !finished
        book.isFinished = !unfinishes
        SleepTimerManager.rearmEndOfChapter()
        goBackAndPlay(if (fromStart) 0 else (at * 1000).toLong(), lastPlayed, unfinishes)
    }

    /** iOS restarts the last sleep timer when the user plays, a book just picked included; never for an autoplay */
    private fun restartAutoSleepTimer() {
        if (autoSleepTimerEnabled) SleepTimerManager.restartLastEnabledTimer()
    }

    /**
     * Puts the last-played book back in the player (playlist, saved position, speed/volume), silently: nothing is said
     * if it can't, and it plays only if somebody asked to meanwhile.
     */
    private suspend fun restoreLastPlayedItem(appContext: Context, load: Load) {
        val item = PlaybackSettingsManager.getLastItemUuid(appContext).first()?.let { getRepository(appContext).getItemById(it) }
        // Same account gate as playItem, silent flavor: without it, a signed-out user's last book
        // restores on launch and its stale presigned URL resumes just fine for days.
        val found = item?.takeUnless { remoteStreamingBlocked(appContext, it, File(appContext.filesDir, "Processed")) }
            ?.let { resolveBook(appContext, it, load) }
        if (found == null) return giveUpLoad(appContext)
        val placed = atNewestPlay(load, found)
        putInPlayer(load, placed)
        showAsCurrent(appContext, placed.item, _positionMs.value)
    }

    /**
     * Persists progress, then stops playback and unloads the current item. Must be called on the
     * main thread. Used when the loaded book's backing file is about to be deleted (Storage
     * Management), so ExoPlayer releases the file instead of stalling mid-playback.
     */
    fun stopAndUnloadCurrentItem(context: Context) {
        updateProgress(context)
        finding?.job?.cancel()
        check?.cancel()
        load = Load(Stage.Empty)
        pause() // stop() keeps playWhenReady, and the next book's play would then change nothing to be told of
        player?.stop()
        player?.clearMediaItems()
        _isPlaying.value = false
        recomputeIsPlaying()
        _currentItem.value = null
        _currentPlayable.value = null
        _currentTimeline.value = null
        _positionMs.value = 0L
        _showPlayerScreen.value = false
        scope.launch {
            PlaybackSettingsManager.setLastItemUuid(context, null)
        }
    }

    /**
     * Applies the remote-streaming gate to the CURRENTLY loaded item — called on sign-out/account
     * deletion. Without it a signed-out session keeps playing its loaded remote book (the presigned
     * URL stays valid for days), and because the media service outlives an app swipe, the same
     * loaded playlist would resume on the next launch without re-entering any gated load path.
     * Local books are left playing untouched.
     */
    suspend fun enforceRemoteStreamingGate(context: Context) {
        val item = _currentItem.value ?: return
        val processedDir = File(context.filesDir, "Processed")
        if (!remoteStreamingBlocked(context, item, processedDir)) return
        withContext(Dispatchers.Main) { stopAndUnloadCurrentItem(context) }
    }

    /**
     * Suspends until the MediaController has connected, or [timeoutMs] elapses. Entry points that can arrive before
     * initialization completes (e.g. a widget tap cold-starting the process) must await this instead of hitting the
     * `player ?: return` no-op guards. The launch restore can still be under way: a play then waits for its book, and a
     * pick replaces it. What needs a book in the player (a skip) awaits it too ([awaitLoad]).
     */
    suspend fun awaitPlayer(timeoutMs: Long = 5_000): Player? =
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { connectedPlayer() }

    /** Suspends until the load under way, if any, is over: its book in the player, or another tapped. On the main thread. */
    suspend fun awaitLoad() {
        finding?.job?.join()
    }

    private suspend fun connectedPlayer(): Player {
        while (true) {
            player?.let { return it }
            delay(50)
        }
    }

    /** Start playback (no-op if already playing). Used by the "play" deep link, which must never pause. */
    fun play() {
        if (player == null || isPlaying.value || blockedByStorage()) return
        askedToPlay()
    }

    fun togglePlayPause() {
        // Toggle on the SAME intent the button displays (isPlaying = queued || playWhenReady while
        // READY/BUFFERING), not Media3's raw isPlaying: while buffering or during the queued-load window the
        // button shows "playing", so a tap must pause rather than call play() again.
        if (isPlaying.value) {
            pause()
        } else {
            play()
        }
    }

    fun seekForward() {
        val p = player ?: return
        seekWholeBook(chapterAdjustedForwardTarget(currentWholeBookMs(p), _forwardInterval.value * 1000L))
    }

    fun seekBackward() {
        val p = player ?: return
        seekWholeBook(chapterAdjustedRewindTarget(currentWholeBookMs(p), _rewindInterval.value * 1000L))
    }

    /** Whole-book ms target for a rewind, clamped to the current chapter (see [ChapterSkipPolicy]). */
    private fun chapterAdjustedRewindTarget(currentMs: Long, intervalMs: Long): Long {
        val chapter = currentPlayable.value?.chapterAt(currentMs) ?: return currentMs - intervalMs
        return ChapterSkipPolicy.rewindTarget(currentMs, intervalMs, (chapter.start * 1000).toLong())
    }

    /** Whole-book ms target for a forward skip, clamped to the current chapter (see [ChapterSkipPolicy]). */
    private fun chapterAdjustedForwardTarget(currentMs: Long, intervalMs: Long): Long {
        val chapter = currentPlayable.value?.chapterAt(currentMs) ?: return currentMs + intervalMs
        return ChapterSkipPolicy.forwardTarget(currentMs, intervalMs, (chapter.end * 1000).toLong())
    }

    /** Current whole-book position (ms) of the loaded book — for callers like bookmark creation. */
    fun currentWholeBookMs(): Long = player?.let { currentWholeBookMs(it) } ?: 0L

    /** Current playback position in whole-book ms, inverting the virtualized controller window. */
    private fun currentWholeBookMs(p: Player): Long =
        controllerToWholeBookMs(p)

    /**
     * The whole-book seeks sent through [MediaPlaybackService.APP_ACTION_SEEK_WHOLE_BOOK] that the controller
     * doesn't show yet ([PendingWholeBookSeek]), and the backstop that drops them after
     * [PENDING_WHOLE_BOOK_SEEK_MS] (a seek to where it already is reports no discontinuity).
     */
    private val pendingWholeBookSeek = PendingWholeBookSeek()
    private var pendingWholeBookSeekJob: kotlinx.coroutines.Job? = null

    private fun clearPendingWholeBookSeek() {
        pendingWholeBookSeek.clear()
        pendingWholeBookSeekJob?.cancel()
        pendingWholeBookSeekJob = null
    }

    /**
     * The chapter the controller's current entry stands for while the session presents the per-chapter
     * playlist ([com.tortugapower.audiobookplayer.service.BookTimelinePlayer]'s CHAPTER mode), else null. Read
     * from the entry itself ([ChapterQueueWindow.EXTRA_CHAPTER_INDEX]): a long book lists only the chapters
     * around the current one, so an entry's position isn't its chapter. It's what the controller presents — a
     * snapshot consistent with the index/position read in the same breath — NOT [_useChapterContext], which is
     * set synchronously and can LEAD the controller across the IPC hop on a context toggle. BookTimelinePlayer
     * (the producer) keys off the flag; this consumer must key off what's actually presented, or a toggle
     * mid-tick would invert with the wrong layer and momentarily misread the position (a corrupted persist if
     * it coincided with a save).
     */
    private fun controllerChapterIndex(p: Player): Int? =
        p.currentMediaItem?.mediaMetadata?.extras
            ?.getInt(ChapterQueueWindow.EXTRA_CHAPTER_INDEX, -1)
            ?.takeIf { it >= 0 }

    /**
     * Invert the controller's (virtualized session) current position to whole-book ms, matching whatever
     * window BookTimelinePlayer is currently presenting:
     *  - CHAPTER playlist: `(chapterIndex, chapter-relative)` via the chapter layer.
     *  - whole-book window / single-book passthrough: `(fileIndex, per-file)` via the file layer (which
     *    is identity at file 0 for the 1-window/single-file cases).
     * The session shows this controller its current entry alone, at index 0 (MediaPlaybackService.playerCommandsFor):
     * the index is a file's only while the controller still shows the file playlist a load just sent.
     */
    private fun controllerToWholeBookMs(p: Player): Long {
        pendingWholeBookSeek.positionFor(_currentPlayable.value)?.let { return it }
        val timeline = _currentPlayable.value?.timeline
        val positionMs = p.currentPosition
        if (timeline == null || timeline.isEmpty) return positionMs
        val chapter = controllerChapterIndex(p)
        return if (chapter != null) {
            timeline.wholeBookOfChapter(chapter, positionMs)
        } else {
            timeline.toAbsoluteMs(p.currentMediaItemIndex, positionMs)
        }
    }

    /**
     * Seek to an absolute whole-book position (ms) via the app's controller, in whichever coordinate
     * space the session currently exposes:
     *  - BOUND + book context: the session is a single whole-book window, so seek the whole-book ms
     *    directly (BookTimelinePlayer maps it back to the right sub-book).
     *  - chapter context: the session shows chapters, and seeks the whole-book position itself.
     *  - single BOOK: position is already whole-book.
     *  - not open yet: the session seeks ([dropsSeeksUntilOpen]).
     * The service's media-button handler seeks the real ExoPlayer directly via
     * [seekRelativeAcrossChapters] instead (it bypasses the session).
     */
    fun seekWholeBook(wholeBookMs: Long) {
        val p = player ?: return
        val playable = _currentPlayable.value
        // Meant for the current book, while the player still holds the one before
        if (playable != null && playable.uuid != _currentItem.value?.uuid) return
        val timeline = playable?.timeline
        when {
            playable == null || timeline == null || timeline.isEmpty -> {
                clearPendingWholeBookSeek()
                p.seekTo(wholeBookMs.coerceAtLeast(0L))
            }
            // CHAPTER windows: the session seeks the whole-book position itself. A window index would count from the
            // window this controller last received, and the session's may have moved since (ChapterQueueWindow).
            pendingWholeBookSeek.isPendingFor(playable) || controllerChapterIndex(p) != null || dropsSeeksUntilOpen(p) ->
                seekWholeBookInSession(p, playable, wholeBookMs.coerceIn(0L, timeline.totalDurationMs))
            // WHOLE_BOOK window (BOUND book context) or single-book passthrough: the window is whole-book.
            else -> {
                clearPendingWholeBookSeek()
                p.seekTo(wholeBookMs.coerceIn(0L, timeline.totalDurationMs))
            }
        }
    }

    /**
     * Whether the controller would drop a seek without a word: in the first book after a start, until the player has
     * opened it (the widget's skip comes then). Once it's open, a book that still can't be sought in (a raw .aac) must
     * not be: ExoPlayer would take it back to its start.
     */
    private fun dropsSeeksUntilOpen(p: Player): Boolean =
        held.unheard?.isReady == false && !p.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)

    /**
     * Have the session seek [targetMs] whole-book ([MediaPlaybackService.APP_ACTION_SEEK_WHOLE_BOOK]), reading
     * the target as the position until the seeks sent come back: their discontinuities, a refused command, or
     * after a few seconds whatever happened (a seek to where it already is reports no discontinuity).
     */
    private fun seekWholeBookInSession(p: Player, playable: PlayableItem, targetMs: Long) {
        val controller = p as? MediaController ?: return
        pendingWholeBookSeek.sent(playable, targetMs)
        pendingWholeBookSeekJob?.cancel()
        pendingWholeBookSeekJob = scope.launch {
            kotlinx.coroutines.delay(PENDING_WHOLE_BOOK_SEEK_MS)
            pendingWholeBookSeek.clear()
        }
        val result = controller.sendCustomCommand(
            SessionCommand(MediaPlaybackService.APP_ACTION_SEEK_WHOLE_BOOK, Bundle.EMPTY),
            Bundle().apply { putLong(MediaPlaybackService.EXTRA_POSITION_MS, targetMs) }
        )
        result.addListener({
            val code = runCatching { result.get().resultCode }.getOrDefault(SessionError.ERROR_UNKNOWN)
            if (code != SessionResult.RESULT_SUCCESS) {
                android.util.Log.w("PlaybackManager", "Whole-book seek refused ($code)")
                pendingWholeBookSeek.back()
            }
        }, MoreExecutors.directExecutor()) // a MediaController completes its futures on its application thread (main)
    }

    /**
     * Seek the REAL ExoPlayer by [deltaMs] (negative = backward), crossing sub-book boundaries on the
     * whole-book timeline. Used by the media session service's media-button / Bluetooth handlers, which hold
     * the real player and operate in per-file coordinates (they bypass the virtualizing session). The
     * in-app controls go through [seekForward]/[seekBackward]/[seekWholeBook] instead.
     */
    fun seekRelativeAcrossChapters(player: Player, deltaMs: Long) {
        if (isLoadingBook) return // the book before's, silent: nobody would hear its place move
        // Operates on the REAL (file) playlist, so the file layer of the whole-book timeline applies to
        // both BOUND and single books (single = one file span, identity). Sourced from _currentPlayable
        // like the rest of the file (not _currentTimeline).
        val timeline = _currentPlayable.value?.timeline
        val currentAbs = if (timeline != null && !timeline.isEmpty) {
            timeline.toAbsoluteMs(player.currentMediaItemIndex, player.currentPosition)
        } else {
            player.currentPosition
        }
        // Clamp to the current chapter (same rule as the in-app buttons) before seeking.
        val chapter = currentPlayable.value?.chapterAt(currentAbs)
        val targetAbs = when {
            chapter == null -> currentAbs + deltaMs
            deltaMs < 0 -> ChapterSkipPolicy.rewindTarget(currentAbs, -deltaMs, (chapter.start * 1000).toLong())
            else -> ChapterSkipPolicy.forwardTarget(currentAbs, deltaMs, (chapter.end * 1000).toLong())
        }
        if (timeline != null && !timeline.isEmpty) {
            val local = timeline.toLocal(targetAbs.coerceIn(0L, timeline.totalDurationMs))
            player.seekTo(local.mediaItemIndex, local.positionMs)
        } else {
            player.seekTo(targetAbs.coerceAtLeast(0L))
        }
    }

    /** Seek to an absolute whole-book position. Alias kept for existing callers; see [seekWholeBook]. */
    fun seekTo(positionMs: Long) {
        seekWholeBook(positionMs)
    }

    // --- Android Auto Now Playing helpers ---

    /**
     * Step the playback speed to the next preset (wrapping), since Android Auto can't present a speed
     * picker. Applied and persisted by [setPlaybackSpeed]. Returns the new speed.
     */
    fun cyclePlaybackSpeed(context: Context): Float {
        val next = nextSpeedPreset(_playbackSpeed.value)
        setPlaybackSpeed(context, next)
        return next
    }

    /** First speed preset strictly greater than [current], wrapping to the first. Pure (testable). */
    internal fun nextSpeedPreset(current: Float): Float =
        SPEED_PRESETS.firstOrNull { it > current + 0.001f } ?: SPEED_PRESETS.first()

    /**
     * The play/pause button's INTENT state (pure, testable) — the Android analogue of iOS
     * `PlayerManager.isPlaying`. True when a play is [queued] (tapped play, still loading/fetching the URL
     * before the player is prepared) OR the player wants to play ([playWhenReady]) while it is READY or
     * BUFFERING. Buffering therefore reads as "playing" (the user tapped play); only a genuine pause
     * (playWhenReady=false) or a non-playing state (IDLE/ENDED, e.g. after an error or book end) reads as
     * "paused".
     */
    internal fun isPlayingIntent(queued: Boolean, playWhenReady: Boolean, state: Int): Boolean =
        queued || (playWhenReady && (state == Player.STATE_READY || state == Player.STATE_BUFFERING))

    /** Outcome of a car-initiated bookmark, so the caller can surface feedback. */
    sealed interface BookmarkOutcome {
        data class Created(val timeSeconds: Double) : BookmarkOutcome
        data class Existed(val timeSeconds: Double) : BookmarkOutcome
        data object Failed : BookmarkOutcome
    }

    /**
     * Create a bookmark at the current whole-book position (dedup against an existing one), from the car.
     * Whole-book seconds so it round-trips like the in-app bookmarks (PlayerViewModel.addBookmark); sync
     * scheduling is handled by the repository.
     */
    suspend fun createBookmarkAtCurrentPosition(context: Context): BookmarkOutcome {
        // The book the position is of, and the one heard last: another one can be loading
        val bookUuid = _currentPlayable.value?.uuid ?: return BookmarkOutcome.Failed
        val timeSeconds = currentWholeBookMs() / 1000.0
        val repository = getRepository(context)
        val existing = repository.getBookmarkAtTime(bookUuid, timeSeconds)
        if (existing != null) return BookmarkOutcome.Existed(existing.time)
        repository.addBookmark(BookmarkEntity(bookUuid = bookUuid, time = timeSeconds))
            ?: return BookmarkOutcome.Failed // the book vanished under the player; nothing was written
        return BookmarkOutcome.Created(timeSeconds)
    }

    fun playNext(context: Context) {
        scope.launch {
            val current = _currentItem.value ?: return@launch
            val nextItem = getRepository(context).getAdjacentItem(current.uuid, next = true)
            if (nextItem != null) {
                playItem(context, nextItem)
            }
        }
    }

    fun playPrevious(context: Context) {
        scope.launch {
            val current = _currentItem.value ?: return@launch
            val prevItem = getRepository(context).getAdjacentItem(current.uuid, next = false)
            if (prevItem != null) {
                playItem(context, prevItem)
            }
        }
    }

    /**
     * Apply [speed] now and persist it, as iOS's `SpeedService.setSpeed` does: on the loaded book and
     * its folder (synced as metadata updates), so they come back at this speed when Global Speed Control
     * is off, and as the global speed only while Global Speed Control is on. Debounced: the speed slider
     * calls this on every drag tick.
     */
    fun setPlaybackSpeed(context: Context, speed: Float) {
        val rounded = roundedSpeed(speed)
        val playerSpeed = rounded.toFloat()
        _playbackSpeed.value = playerSpeed
        val item = _currentItem.value
        scope.launch(Dispatchers.Main) {
            player?.setPlaybackSpeed(playerSpeed)
            // The loaded entity too, on Main with its other writers: a full-row save of it (a streamed book's
            // URL refresh) would otherwise put the old speed back
            item?.speed = rounded
        }
        speedPersistJob?.cancel()
        speedPersistJob = scope.launch(Dispatchers.IO) {
            delay(SPEED_PERSIST_DEBOUNCE_MS)
            if (PlaybackSettingsManager.getGlobalSpeedControl(context).first()) {
                PlaybackSettingsManager.setSpeed(context, playerSpeed)
            }
            if (item != null) getRepository(context).updateItemSpeed(item.uuid, rounded)
        }
    }

    /**
     * [speed] to 2 decimals, as iOS rounds every speed change (`round(speed * 100) / 100`): steps of 0.1
     * add up to 1.3000001 in Float, which would reach the label, the book's row and the server.
     * Pure — pinned by SpeedResolutionTest.
     */
    fun roundedSpeed(speed: Float): Double = (speed * 100).roundToInt() / 100.0

    fun setPlaybackVolume(context: Context, volume: Float) {
        scope.launch {
            PlaybackSettingsManager.setVolume(context, volume)
        }
    }

    /**
     * Crown volume (watch standalone): nudge the system media-stream (device) volume one step. Goes to
     * [AudioManager][android.media.AudioManager] through [DeviceVolume] — media3 1.10 stopped honouring
     * device-volume commands sent through a `MediaController` for local playback. No-op before
     * [initialize], so the call is safe from any target.
     */
    fun increaseDeviceVolume() { deviceVolumeControl?.increase() }
    fun decreaseDeviceVolume() { deviceVolumeControl?.decrease() }

    /** Pure 0..1 mapping of [volume] within [[minVolume], [maxVolume]] (0 when the range is empty). Unit-tested. */
    fun deviceVolumeFraction(volume: Int, minVolume: Int, maxVolume: Int): Float =
        DeviceVolume.fractionOf(volume, minVolume, maxVolume)

    fun toggleVolumeBoost(context: Context) {
        scope.launch {
            PlaybackSettingsManager.setVolumeBoost(context, !_volumeBoost.value)
        }
    }

    /**
     * Saves each not-downloaded sub-book's media-server URL, in one lookup per streamed volume: buildBound
     * reads sub-books back from the database. Local-only (the URL is never synced). [onLookup] gets
     * what the servers said. Returns the uuids that got one.
     */
    private suspend fun saveSubStreams(
        context: Context,
        repo: LibraryRepository,
        subItems: List<LibraryItemEntity>,
        processedDir: File,
        onLookup: (MediaServerStreams.Lookup) -> Unit,
    ): Set<String> {
        val remote = subItems.filter { sub -> sub.relativePath?.let { File(processedDir, it).isFile } != true }
        val urls = repo.externalStreamUrlsFor(remote, onLookup)
        val dao = AppDatabase.getDatabase(context).libraryDao()
        urls.forEach { (uuid, url) -> dao.updateLinks(uuid, url, artworkURL = null) }
        return urls.keys
    }

    /** What the media servers said while looking up what to stream is noted in [load], for if the book fails */
    private suspend fun refreshRemoteUrlsIfNecessary(
        context: Context,
        item: LibraryItemEntity,
        isBound: Boolean,
        processedDir: File,
        load: Load
    ): LibraryItemEntity {
        val repo = getRepository(context)
        val isLocal = if (isBound) {
            val subItems = repo.getItemsInPathSync(item.relativePath ?: "")
            // Empty sub-items on a bound book = offloaded/never-fetched contents → treat as NOT local so
            // we fetch the sub-item list below (List.all is vacuously true on an empty list, which would
            // otherwise skip the fetch and hand buildBound an empty timeline). iOS does the same via
            // PlayerLoaderService awaiting syncListContents when getMaxItemsCount == 0.
            subItems.isNotEmpty() && subItems.all { sub ->
                val file = sub.relativePath?.let { File(processedDir, it) }
                file != null && file.exists()
            }
        } else {
            val file = item.relativePath?.let { File(processedDir, it) }
            file != null && file.exists()
        }

        if (!isLocal) {
            // First resolve external server stream URLs (Jellyfin/Audiobookshelf). One lookup serves
            // both purposes: a non-null URL IS the "a saved server can serve this" signal the
            // media-server-first branch below keys on (no second server read + token decrypt). A bound
            // book has no file of its own: its sub-books are resolved below.
            val externalUrl = if (isBound) null else repo.externalStreamUrlsFor(listOf(item), load::note)[item.uuid]
            val resolvedItem = item.also { if (externalUrl != null) it.remoteURL = externalUrl }
            // The fresh links are stored as links only, never by writing the book back (LibraryDao.updateLinks): the
            // re-read below then has them, with the position as it is now
            val dao = AppDatabase.getDatabase(context).libraryDao()
            val saveLinks: suspend (String, String, String?) -> Unit = { uuid, url, artwork -> dao.updateLinks(uuid, url, artwork) }

            try {
                if (isBound) {
                    VolumeUrlRefresh(
                        // Bounded so a slow/unreachable server can't hang playback (OkHttp also has timeouts).
                        fetchContents = { path ->
                            kotlinx.coroutines.withTimeoutOrNull(CONTENTS_FETCH_TIMEOUT_MS) {
                                NetworkClient.libraryApi.getContents(path)
                            }?.takeIf { it.isSuccessful }?.body()
                        },
                        insertMissing = { path, contents ->
                            // Offloaded bound book whose sub-items were never fetched: insert the missing ones
                            // (subscribed accounts only) so buildBound has a timeline to build. Reuses the same
                            // upsert as the background contents-sync task.
                            if (repo.isCloudSyncActive()) {
                                val known = repo.getItemsInPathSync(path)
                                val generatedUuids = mutableSetOf<String>()
                                val upsertedPaths = mutableSetOf<String>()
                                contents.content.forEach { remoteSub ->
                                    if (known.none { it.uuid == remoteSub.uuid || it.relativePath == remoteSub.relativePath }) {
                                        // skipParentUpdate: recomputing the parent chain once per sub-item is
                                        // O(items × siblings) DB round-trips during playback load. One batch
                                        // recompute below covers every inserted item (same shape as
                                        // FetchContentsProcessor).
                                        LibraryContentsSync.upsertItem(dao, null, remoteSub, generatedUuids, skipParentUpdate = true)
                                        upsertedPaths.add(remoteSub.relativePath)
                                    }
                                }
                                if (upsertedPaths.isNotEmpty()) {
                                    LibraryContentsSync.updateParentFoldersBatch(dao, upsertedPaths)
                                }
                            }
                        },
                        booksIn = { path -> repo.getItemsInPathSync(path) },
                        saveStreams = { books -> saveSubStreams(context, repo, books, processedDir, load::note) },
                        saveLinks = saveLinks,
                    ).refresh(resolvedItem.relativePath ?: "")
                    android.util.Log.d("PlaybackManager", "✅ Refreshed remote URLs for bound item sub-books")
                } else {
                    // Media-server-first: a saved Jellyfin/ABS server keeps streaming (LAN speed, zero S3
                    // egress), and the BookPlayer cloud copy plays only what no server serves, stored URL or not.
                    val cloudServed = BookUrlRefresh(
                        // Bounded like the volume's fetch: it now runs for books with no stored URL too, such as a
                        // media-server book whose server isn't saved here, which should reach its prompt promptly.
                        fetchCloudFile = { book ->
                            load.cloudAnswer = CloudAnswer(null) // asked, whatever comes of it: not asked again
                            BookUrlRefresh.cloudListing(CONTENTS_FETCH_TIMEOUT_MS)(book).also { load.cloudAnswer = CloudAnswer(it) }
                        },
                        saveLinks = saveLinks,
                    ).refresh(resolvedItem, externalUrl)
                    if (cloudServed) android.util.Log.d("PlaybackManager", "✅ Refreshed remote URL for single item: ${resolvedItem.title}")
                }
            } catch (e: Exception) {
                // Each link was stored as it was resolved: what's left plays from what's stored
                StorageMonitor.reportFailure(context, e)
                android.util.Log.e("PlaybackManager", "❌ Failed to refresh remote URL(s): ${e.message}")
            }
        }
        return repo.getItemById(item.uuid) ?: item
    }

    fun release() {
        controllerFuture?.let {
            MediaController.releaseFuture(it)
        }
        player = null
        controllerFuture = null
    }
}

/** Who wants the book the app shows to play while the player can't be told yet, as iOS's `PlayIntent` */
enum class PlayIntent {
    NONE,

    /** From any surface: the app, the notification, headphones, the car, the widget, the watch */
    USER,

    /** Going on to the next book by itself */
    AUTOPLAY;

    /** Whether a play waits */
    val waits: Boolean get() = this != NONE
}

/**
 * Pure whole-book progress arithmetic (0..1): [positionMs] over the book's total duration, clamped, and
 * 0 when the duration is unknown or non-positive. Extracted from [PlaybackManager.wholeBookProgress] so it
 * can be unit-tested without the Android-bound singleton (same rationale as `PlaybackTickPolicy`).
 */
internal fun wholeBookProgressFor(positionMs: Long, durationSeconds: Double?): Float {
    val durationMs = ((durationSeconds ?: 0.0) * 1000).toLong()
    return if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
}
