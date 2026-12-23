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
import java.util.concurrent.ConcurrentHashMap

object PlaybackManager {
    // Speed steps the Android Auto speed button cycles through (a picker isn't possible in the car).
    // Chosen to line up with Media3's built-in ICON_PLAYBACK_SPEED_* glyphs so the button shows the speed.
    private val SPEED_PRESETS = listOf(0.8f, 1.0f, 1.2f, 1.5f, 1.8f, 2.0f)

    // Upper bound on the on-play cloud fetch (an offloaded bound book's contents, a single book's signed URL),
    // so a slow server can't hang playback (fail-soft: fall through to whatever else plays it).
    private const val CONTENTS_FETCH_TIMEOUT_MS = 15_000L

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

    // Completed once the last-played-item restore has populated the playlist (or determined
    // there's nothing to restore). awaitPlayer gates on it so a widget tap that cold-starts the
    // process neither no-ops on an empty playlist nor gets its playItem clobbered by a
    // late-finishing restore.
    private val restoreSettled = kotlinx.coroutines.CompletableDeferred<Unit>()

    // Playback headers for external media servers, keyed by the stream URL's authority (host:port).
    // Registered when playItem receives headers and seeded from the external_servers table on a
    // miss, so internal re-entries (auto-advance, next/previous) and session restore after process
    // death resolve the same auth as the original play without threading headers through every call
    // site. Keying by authority also pins the headers to their server's host: a request to any other
    // host (including a redirect target) resolves nothing.
    private val externalHostHeaders = ConcurrentHashMap<String, Map<String, String>>()
    @Volatile private var externalHeadersSeeded = false

    private fun hostKey(uri: android.net.Uri): String? = uri.authority?.lowercase()

    /** Register/refresh the playback headers for a server's host (e.g. on play or after re-auth). */
    fun registerHeadersForUri(uri: android.net.Uri, headers: Map<String, String>) {
        hostKey(uri)?.let { externalHostHeaders[it] = headers }
    }

    /**
     * The auth headers to attach to a playback request for [uri], or null if the URI doesn't belong
     * to a configured external server. Called from Media3's loading threads (never the main thread);
     * a miss seeds the map from the DB once per process, which covers restoring a persisted session
     * URI after process death.
     */
    fun getHeadersForUri(uri: android.net.Uri): Map<String, String>? {
        val key = hostKey(uri) ?: return null
        val headers = externalHostHeaders[key] ?: run {
            if (!externalHeadersSeeded) {
                val context = appContext ?: return null
                kotlinx.coroutines.runBlocking { seedExternalHostHeaders(context) }
            }
            externalHostHeaders[key]
        } ?: return null
        // Registered when the book loaded: an AudiobookShelf access token in them expires an hour later, so the
        // session's current one goes instead (refreshed first when it's about to expire)
        return AbsSessions.currentOrNull?.currentHeadersBlocking(uri.toString(), headers) ?: headers
    }

    /**
     * The stream at [uri] answered 401 to [sent] ([getHeadersForUri]'s): the headers to open it once more with, an
     * AudiobookShelf session's token refreshed. Null when there's none (the session ended, or it isn't one). Never on
     * the main thread.
     *
     * @throws com.tortugapower.audiobookplayer.network.SessionRefreshFailedException when the refresh failed but the
     * session stays
     */
    fun headersAfterRejection(uri: android.net.Uri, sent: Map<String, String>): Map<String, String>? =
        AbsSessions.currentOrNull?.headersAfterRejectionBlocking(uri.toString(), sent)

    /** In-memory-only check (safe on the main thread): is [uri] a registered external-server host? */
    fun hasHeadersForUri(uri: android.net.Uri): Boolean =
        hostKey(uri)?.let { externalHostHeaders.containsKey(it) } ?: false

    /** The book whose media server rejected its stored token on its last load, with no cloud copy covering it; else null */
    @Volatile private var rejectedLookupUuid: String? = null

    // Set when a media server rejects the book's stored token: its stream lookup, or a 401/403 mid-playback. The UI's
    // alert offers to sign in to that server again ([currentItemServer]).
    private val _externalStreamAuthError = MutableStateFlow(false)
    val externalStreamAuthError: StateFlow<Boolean> = _externalStreamAuthError.asStateFlow()

    private val _playbackError = MutableStateFlow<String?>(null)
    val playbackError: StateFlow<String?> = _playbackError.asStateFlow()

    fun clearPlaybackError() {
        _playbackError.value = null
    }

    fun reportExternalStreamAuthError() {
        _externalStreamAuthError.value = true
    }

    fun clearExternalStreamAuthError() {
        _externalStreamAuthError.value = false
    }

    /**
     * The saved media server the current book streams from (a volume's book: its volume's): the one to sign in to
     * again from the session-expired alert. Null when it plays from no saved server.
     */
    suspend fun currentItemServer(): com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity? =
        withContext(Dispatchers.IO) {
            val context = appContext ?: return@withContext null
            val item = _currentItem.value ?: return@withContext null
            val db = AppDatabase.getDatabase(context)
            val owner = MediaServerStreams.ownerOf(item.uuid, db.libraryDao()) ?: return@withContext null
            ExternalServiceUtils.serverForResource(
                com.tortugapower.audiobookplayer.repository.ExternalServerRepository(db.externalServerDao()), owner.resource,
            )
        }

    /** [server] was signed in to again: the player's requests to it carry the new token from now on */
    fun serverSignedIn(server: com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity) {
        val headers = ExternalServiceUtils.playbackHeaders(server.type, server.token, server.customHeaders) ?: return
        registerHeadersForUri(android.net.Uri.parse(server.url), headers)
    }

    // Set when the user tries to PLAY an external (media-server) item and no locally-configured
    // server matches its hostId — the cross-device case: the book synced down, the server config
    // didn't (configs are per-device). Carries the provider type and, when the hostId is one, the
    // server's address for the dialog copy; the UI offers a jump to Media Servers settings. Only
    // ever set from playItem's nothing-playable branch — never from launch restore or speculative
    // URL refreshes.
    private val _missingExternalServer = MutableStateFlow<ExternalServiceUtils.MissingServer?>(null)
    val missingExternalServer: StateFlow<ExternalServiceUtils.MissingServer?> = _missingExternalServer.asStateFlow()

    fun clearMissingExternalServer() {
        _missingExternalServer.value = null
    }

    // Whether the load now in the player was the user's: written by playItem (its autoplay: true for a tap,
    // Next, an autoplay transition; false for the post-fetch last-played re-arm), resolveSessionMediaItems
    // (an Android Auto pick, true) and restoreLastPlayedItem (the launch restore, false). A player error alerts
    // when it's true or when play was asked for since (playWhenReady, from any surface: onPlayerError,
    // shouldAlertPlayerError). Errors from a silent load don't alert on their own: the E2E for stable host
    // identity caught the fetch re-arm popping the generic error on a fresh second-device sign-in before the
    // user touched anything.
    @Volatile
    private var lastLoadUserInitiated = true

    /** [playItem]'s load, until its book is in the player. The next load cancels it: the user left it for another book. */
    private var loadJob: Job? = null

    private suspend fun seedExternalHostHeaders(context: Context) {
        // Through the repository, not the DAO: stored credentials are encrypted at rest.
        val servers = com.tortugapower.audiobookplayer.repository.ExternalServerRepository(
            AppDatabase.getDatabase(context).externalServerDao()
        ).allServers.first()
        for (server in servers) {
            val headers = ExternalServiceUtils.playbackHeaders(server.type, server.token, server.customHeaders) ?: continue
            registerHeadersForUri(android.net.Uri.parse(server.url), headers)
        }
        externalHeadersSeeded = true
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
    // internal side-effects (progress tracker, smart-rewind, statistics, pause time) — deliberately NOT the
    // public button state, which must reflect intent (below), not whether audio is literally advancing.
    private val _isPlaying = MutableStateFlow(false)

    private val _playbackState = MutableStateFlow(Player.STATE_IDLE)
    val playbackState: StateFlow<Int> = _playbackState.asStateFlow()

    // The user's INTENT to play (mirrors iOS PlayerManager.isPlaying), so the play/pause button shows
    // "playing" from the moment play is tapped — through the async load/URL-fetch window (playbackQueuedFlag)
    // and through buffering (playWhenReadyFlag while READY/BUFFERING) — and only reads "paused" when truly
    // paused/idle/ended. Media3's raw isPlaying is false during buffering, which wrongly flipped the button
    // back to "play" mid-stream. [isPlayingIntent] is the pure rule; [recomputeIsPlaying] re-applies it when
    // an input changes. Plain flags + a MutableStateFlow (not combine+stateIn) so the object stays free of an
    // eager Dispatchers.Main coroutine at init — keeping PlaybackManager usable from JVM unit tests.
    private var playWhenReadyFlag = false
    private var playbackQueuedFlag = false
    private val _isPlayingIntent = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlayingIntent.asStateFlow()

    private fun recomputeIsPlaying() {
        _isPlayingIntent.value = isPlayingIntent(playbackQueuedFlag, playWhenReadyFlag, _playbackState.value)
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

    private var lastPauseTime: Long = 0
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
    // Set while a load that changes the book plays it (a library tap, Next, the auto-advance, an Android
    // Auto pick), cleared once that playback starts. iOS plays every fresh load with `autoPlayed: true`,
    // so only resuming the book already loaded re-arms the auto sleep timer (`if !autoPlayed`).
    private var loadPlayPending = false
    // Global Speed Control (iOS `globalSpeedEnabled`, default OFF = each book keeps its own speed) is
    // read straight from DataStore by each load path (speedFor / resolveSpeed).
    private var speedPersistJob: Job? = null
    private const val SPEED_PERSIST_DEBOUNCE_MS = 300L
    private val _isTransitioning = MutableStateFlow(false)
    val isTransitioning: StateFlow<Boolean> = _isTransitioning.asStateFlow()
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
                            player?.pause()
                            _playbackBlockedByStorage.value = true
                        }
                    } else {
                        _playbackBlockedByStorage.value = false
                    }
                }
        }

        // Seed the external-server header map eagerly (off the main thread), so the runBlocking
        // fallback inside getHeadersForUri stays a cold-restore edge case rather than the norm.
        scope.launch(Dispatchers.IO) {
            try {
                seedExternalHostHeaders(appContext)
            } catch (e: Exception) {
                android.util.Log.w("PlaybackManager", "Failed to seed external host headers", e)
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
                            mediaController.pause()
                            _playbackBlockedByStorage.value = true
                            return
                        }
                        if (_isPlaying.value == playing) return
                        _isPlaying.value = playing
                        if (!playing) {
                            lastPauseTime = System.currentTimeMillis()
                            updateProgress(appContext)
                        } else {
                            // Real playback has started — the load/buffering "queued" window is over.
                            playbackQueuedFlag = false
                            loadPlayPending = false
                            recomputeIsPlaying()
                            if (smartRewindEnabled) {
                                applySmartRewind()
                            }
                            // Persist once on the genuine play-start transition so lastPlayDate/recents
                            // reflect the book immediately (not up to ~10s later). Done HERE, not in
                            // startProgressTracker — that also restarts when a UI collector reappears
                            // (subscriptionCount observer), and we must not reset the ~10s persist clock or
                            // write to the DB on every PlayerScreen resume.
                            lastProgressPersistMs = System.currentTimeMillis()
                            updateProgress(appContext)
                            startProgressTracker(appContext)
                        }
                        StatisticsManager.setPlaybackState(appContext, _currentItem.value, playing)
                    }

                    // Track the user's play/pause INTENT (not actual playback) so the button reflects it
                    // through buffering. An explicit pause (playWhenReady=false) also cancels a queued play.
                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        playWhenReadyFlag = playWhenReady
                        if (!playWhenReady) {
                            playbackQueuedFlag = false
                            // A pause ends whatever transition was in flight.
                            loadPlayPending = false
                        }
                        recomputeIsPlaying()
                        // Play INTENT from any surface (player, notification, Auto, Wear, Bluetooth) —
                        // iOS restarts the last sleep timer in play(), not on the actual audio start,
                        // so a rebuffer never re-arms it.
                        if (shouldRestartAutoSleepTimer(playWhenReady, autoSleepTimerEnabled, loadPlayPending)) {
                            SleepTimerManager.restartLastEnabledTimer()
                        }
                    }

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
                            updateProgress(appContext)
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
                        // Playback bottomed out (natural end, stop, OR a stream that errored during
                        // buffering → IDLE). Clear the queued intent so it can't strand the button on
                        // "playing": onIsPlayingChanged(true) never fired, so nothing else would clear it.
                        // Not the book before ending while the current one loads: that one is still to play.
                        if ((state == Player.STATE_IDLE || state == Player.STATE_ENDED) && loadJob?.isActive != true) {
                            playbackQueuedFlag = false
                            loadPlayPending = false
                        }
                        // Loaded without playing (a prepare only): the user's next play is a resume
                        if (state == Player.STATE_READY && player?.playWhenReady == false) loadPlayPending = false
                        recomputeIsPlaying()
                        if (state == Player.STATE_ENDED) {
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
                            } else if (autoplayLibrary && loadJob?.isActive != true) { // else the user already picked the next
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
                        } else if (state == Player.STATE_READY && loadJob?.isActive != true) {
                            // Not the book before, still playing (a skip, a rebuffer) while the current one loads
                            _isTransitioning.value = false
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        // The book before, while the current one loads: that one says so itself if it fails too
                        if (loadJob?.isActive == true) return
                        // Whether playback was asked for, from any surface (the app, the notification, the
                        // lock screen, a headset, Auto, Wear). Read before the pause below.
                        val playRequested = player?.playWhenReady == true
                        // Back to paused, as iOS drops a failed item: Media3 keeps playWhenReady through an
                        // error, so the next load of this player, even a silent one, would start playing.
                        player?.pause()
                        playbackQueuedFlag = false
                        loadPlayPending = false
                        recomputeIsPlaying()
                        // A 401 on an external stream is already surfaced by its own re-auth alert
                        // (externalStreamAuthError, set by the auth data source before the player
                        // errors out) — don't stack the generic dialog on top of it.
                        if (_externalStreamAuthError.value) return
                        // Silent loads (launch restore, post-fetch last-played re-arm) fail
                        // silently: an alert with no user action reads as a random error. A play
                        // asked for afterwards retries it, and that one alerts.
                        if (!shouldAlertPlayerError(lastLoadUserInitiated, playRequested)) return
                        scope.launch {
                            val currentItem = _currentItem.value
                            if (currentItem != null) {
                                val processedDir = File(appContext.filesDir, "Processed")
                                // Cross-device media-server book with no matching local server:
                                // the connect-your-server prompt, never the generic error.
                                val missing = missingExternalServerPrompt(appContext, currentItem, processedDir)
                                if (missing != null) {
                                    _missingExternalServer.value = missing
                                    return@launch
                                }
                                // Its server rejected the sign-in and the cloud link it fell back to has no file
                                val networkFailure = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                                if (failedOnRejectedSession(rejectedLookupUuid, currentItem.uuid, networkFailure)) {
                                    reportExternalStreamAuthError()
                                    return@launch
                                }
                                val lastSource = determineLastTriedSource(appContext, currentItem, processedDir)
                                val message = appContext.getString(R.string.playback_error_cannot_play, lastSource)
                                _playbackError.value = message
                            }
                        }
                    }
                })

                // Restore last played item after controller is ready
                scope.launch(Dispatchers.IO) {
                    try {
                        restoreLastPlayedItem(appContext, mediaController)
                    } finally {
                        // Settle even when there was nothing to restore, so awaitPlayer callers
                        // (widget taps on a cold-started process) stop waiting.
                        restoreSettled.complete(Unit)
                    }
                }

                // Apply current speed and volume when player is ready
                mediaController.setPlaybackSpeed(_playbackSpeed.value)
                applyVolume(_volumeBoost.value, _playbackVolume.value)
            } catch (e: Exception) {
                restoreSettled.complete(Unit)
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
     * Whether a play-intent transition should re-arm the last sleep timer: only a PLAY (not a pause),
     * only with the Auto Sleep Timer setting on, and never for the play of a load that changed the book
     * ([isLoadPlay]; iOS `handleAutoTimer` runs `if !autoPlayed`). Pure — pinned by AutoSleepTimerDecisionTest.
     */
    internal fun shouldRestartAutoSleepTimer(
        playWhenReady: Boolean,
        autoSleepTimerEnabled: Boolean,
        isLoadPlay: Boolean,
    ): Boolean = playWhenReady && autoSleepTimerEnabled && !isLoadPlay

    /**
     * Whether a load plays a book that wasn't loaded (iOS: `load(autoplay: true)` → `play(autoPlayed:
     * true)`): a library tap on another book, Next, the auto-advance, an Android Auto pick. Playing the
     * loaded book again (a tap on it, a resume) is the user's play. Pure — pinned by AutoSleepTimerDecisionTest.
     */
    internal fun isLoadPlay(autoplay: Boolean, loadingUuid: String, loadedUuid: String?): Boolean =
        autoplay && loadingUuid != loadedUuid

    /**
     * Whether a player error alerts (iOS alerts only when playback was queued): when the failed load was the
     * user's own ([lastLoadUserInitiated]: a tap, Next, an autoplay transition, an Android Auto pick), or when
     * playback was asked for ([playRequested], from any surface). A silent load (the launch restore, the re-load
     * after a sync) fails silently until then. Pure — pinned by PlayerErrorAlertTest.
     */
    internal fun shouldAlertPlayerError(lastLoadUserInitiated: Boolean, playRequested: Boolean): Boolean =
        lastLoadUserInitiated || playRequested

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
                    val headers = getHeadersForUri(android.net.Uri.parse(url))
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
    private fun buildMediaItems(playable: PlayableItem, processedDir: File, headers: Map<String, String>? = null): List<MediaItem> {
        return playable.fileGroups().map { group ->
            val first = group.first()
            val file = first.relativePath?.let { File(processedDir, it) }
            val uri = when {
                file != null && file.exists() -> android.net.Uri.fromFile(file)
                !first.remoteURL.isNullOrEmpty() -> {
                    val baseUri = android.net.Uri.parse(first.remoteURL)
                    headers?.let { registerHeadersForUri(baseUri, it) }
                    baseUri
                }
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

    /** Saves where the loaded book is and waits for the save: its row can trail the player by a save's interval. */
    suspend fun saveProgressNow(context: Context) {
        updateProgress(context)?.join()
    }

    /**
     * Saves the player's position to the book it holds ([currentPlayable]). The current item can be another one, still
     * loading, whose place this isn't. The save it started, or null when there was nothing to save.
     */
    private fun updateProgress(context: Context, forceFinished: Boolean = false): Job? {
        val playable = _currentPlayable.value ?: return null
        val item = _currentItem.value?.takeIf { it.uuid == playable.uuid }
        // The current book is in the player but not ready: all there is to read is where it starts
        if (item != null && _isTransitioning.value) return null
        val p = player ?: return null
        
        // Safety: Only update if the player is actually on an item in this context
        val isPlayerActive = p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING
        if (!isPlayerActive && !forceFinished) return null

        if (playable.isBoundBook && playable.timeline.isEmpty) return null // no files to be in
        // Whole-book seconds, inverting whatever window the session presents (book/chapter/single) on the
        // calling (main) thread before any IO hop.
        val currentPos = controllerToWholeBookMs(p) / 1000.0

        val totalDuration = item?.duration ?: playable.duration
        val reachedEnd = forceFinished || FinishedPolicy.isAtEnd(currentPos, totalDuration)
        // The player's copy too, as iOS's markAsCompleted sets it: the player's Mark as finished/unfinished reads it
        if (reachedEnd) item?.isFinished = true

        // Never un-finishes the book, as iOS's playback saves don't: Mark as unfinished, the library's Jump to start
        // and a restart from 0 do
        return scope.launch(Dispatchers.IO) {
            getRepository(context).savePlaybackProgress(playable.uuid, currentPos, reachedEnd)
        }
    }

    private fun applyVolume(boost: Boolean, volume: Float) {
        // Player.setVolume only accepts 0.0 to 1.0.
        // Boost is handled by LoudnessEnhancer in AudioPlayerService.
        player?.volume = volume.coerceIn(0.0f, 1.0f)
    }

    private fun applySmartRewind() {
        if (lastPauseTime == 0L) return
        val pauseDuration = (System.currentTimeMillis() - lastPauseTime) / 1000 // in seconds
        if (pauseDuration < 2) return // No rewind for very short pauses

        val p = player ?: return
        val wholeBookMs = currentWholeBookMs(p)
        val chapterStartMs = _currentPlayable.value?.chapterAt(wholeBookMs)?.let { (it.start * 1000).toLong() } ?: 0L
        val rewindMs = smartRewindMs(pauseDuration, smartRewindLimit, wholeBookMs - chapterStartMs)
        // The same distance in the controller's own coordinates: it stays inside the chapter, so inside its item
        if (rewindMs > 0) p.seekTo(p.currentPosition - rewindMs)
        lastPauseTime = 0
    }

    /**
     * How far smart rewind goes back after a pause of [pauseSecs]: never past the start of the chapter
     * playing (iOS `handleSmartRewind`: `min(rewindTimeMin, timeInChapter, timePassed)`). Back in the
     * previous chapter, an end-of-chapter sleep timer would fire again right after a resume.
     * Pure — pinned by SmartRewindTest.
     */
    internal fun smartRewindMs(pauseSecs: Long, limitSecs: Int, timeInChapterMs: Long): Long {
        val rewindSecs = (pauseSecs / 10 + 2).coerceAtMost(limitSecs.toLong())
        return (rewindSecs * 1000L).coerceAtMost(timeInChapterMs.coerceAtLeast(0L))
    }

    fun syncLastPlayed(context: Context, item: LibraryItemEntity) {
        // On Main, and AWAIT the controller (+ the local restore) rather than bailing on player == null: the
        // fetch-triggered re-arm frequently lands before the MediaController has connected (cold sign-in),
        // and returning early there silently dropped the re-arm, leaving the stale locally-restored book.
        scope.launch {
            awaitPlayer() ?: return@launch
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
        headers: Map<String, String>? = null,
        // Restart from 0:00 even if the book isn't finished (library "Play from beginning"). Handled in
        // here — not by the caller mutating the entity — so the seek below can't race the async DB reset.
        fromBeginning: Boolean = false,
        isAutoplayTransition: Boolean = false,
        // A sync placing the player at another device's last played book: a finished one isn't restarted
        isSyncRestore: Boolean = false,
    ) {
        lastLoadUserInitiated = autoplay
        // Cleared again on every path where this load never reaches playback (storage/streaming
        // block, nothing playable, player error, an explicit pause), so a stalled load can't keep the
        // user's later play presses from re-arming the auto sleep timer.
        loadPlayPending = false
        if (autoplay && blockedByStorage()) return
        loadPlayPending = isLoadPlay(autoplay, item.uuid, _currentItem.value?.uuid)
        // If it's already playing the requested item, just show the player
        if (item.uuid == _currentItem.value?.uuid && player?.isPlaying == true) {
            _showPlayerScreen.value = true
            return
        }

        // Only update progress of the previous item if we're actually switching books
        if (_currentItem.value?.uuid != item.uuid) {
            updateProgress(context)
        }
        
        val restartFromZero =
            shouldRestartFromZero(item.isFinished, fromBeginning, isAutoplayTransition, autoplayRestartFinished, isSyncRestore)
        if (restartFromZero) {
            item.currentTime = 0.0
            item.isFinished = false
            item.percentCompleted = 0.0
            scope.launch(Dispatchers.IO) {
                getRepository(context).updateItemProgress(item.uuid, 0.0, false)
            }
        }
        
        _isTransitioning.value = true
        // Queue the play INTENT up front so the button shows "playing" during the async load / URL-fetch
        // window below (before the player is even prepared); cleared once real playback starts or is paused.
        if (autoplay) {
            playbackQueuedFlag = true
            recomputeIsPlaying()
        }
        // The async playable build below re-seeds the same position once the timeline is known.
        showAsCurrent(context, item, positionMs = (item.currentTime * 1000).toLong())
        val processedDir = File(context.filesDir, "Processed")
        
        loadJob?.cancel()
        loadJob = scope.launch(Dispatchers.Main) {
            if (remoteStreamingBlocked(context, item, processedDir)) {
                playbackQueuedFlag = false
                loadPlayPending = false
                recomputeIsPlaying()
                showHeldBookAsCurrent(context)
                // Same wording as iOS's BPPlayerError.fileMissing — deliberately does NOT suggest
                // signing in (we don't know whether this user even has a subscription to restore).
                _playbackError.value =
                    context.getString(R.string.playback_error_file_missing) + "\n" + (item.relativePath ?: "")
                return@launch
            }

            val isBound = item.type == com.tortugapower.audiobookplayer.database.entities.ItemType.BOUND
            // Gather the backing items, back-fill any missing artwork, then build the playback model.
            val (playable, refreshedItem) = buildPlayableModel(context, item, isBound, processedDir, userInitiated = autoplay)
            if (restartFromZero) {
                // The refreshed row is a fresh DB read that can race the async reset write above —
                // re-apply the restart so the seek below can't land on the stale saved position.
                refreshedItem.currentTime = 0.0
                refreshedItem.isFinished = false
                refreshedItem.percentCompleted = 0.0
            }
            val mediaItems = buildMediaItems(playable, processedDir, headers)
            // This book's speed (per-book unless Global Speed Control is on); applied below.
            val speed = speedFor(context, refreshedItem)
            connectedPlayer() // a book opened from a widget or a link can be ready before it, as the app starts
            if (mediaItems.isNotEmpty()) {
                _currentItem.value = refreshedItem
                updateProgress(context) // the book before, which played on until now
                // From here to setMediaItems nothing may suspend: a position read in between would be the book before's
                _currentPlayable.value = playable
                // BOUND books expose a whole-book timeline to the session; single books pass through.
                _currentTimeline.value = if (isBound) playable.timeline else null
                _playbackSpeed.value = speed
                // Resolve the saved whole-book time into the player coordinate (file + offset) it maps to.
                val local = if (isBound) {
                    playable.timeline.toLocal((refreshedItem.currentTime * 1000).toLong())
                } else {
                    BoundTimeline.PlayerPosition(0, (refreshedItem.currentTime * 1000).toLong())
                }
                // Seed the whole-book position for the UI (positionMs is whole-book); the real player is
                // seeded in file coordinates just below.
                _positionMs.value = (item.currentTime * 1000).toLong()
                player?.setMediaItems(mediaItems, local.mediaItemIndex, local.positionMs)
                player?.prepare()
                if (autoplay) {
                    player?.play()
                    _showPlayerScreen.value = true
                } else {
                    // A silent load never plays, as iOS's load(autoplay: false): Media3 keeps playWhenReady from
                    // before, on after a book played to its end, so the new book would start by itself.
                    player?.pause()
                }
                player?.setPlaybackSpeed(_playbackSpeed.value)
                applyVolume(_volumeBoost.value, _playbackVolume.value)
            } else {
                // Nothing playable resolved (e.g. no backing files / all URIs empty): playback will never
                // start, so no state transition would clear the queued intent. Clear it here so the button
                // doesn't strand on "playing".
                playbackQueuedFlag = false
                loadPlayPending = false
                recomputeIsPlaying()
                showHeldBookAsCurrent(context)

                // Alerts only for USER-INITIATED plays (autoplay=true). The post-fetch
                // last-played re-arm and launch restore load with autoplay=false — an alert
                // popping without a user action reads as a random error (found in the stable-
                // hostId E2E: a fresh sign-in on a second device auto-loaded a media-server book
                // and alerted before the user touched anything). A real tap on the same book
                // retries with autoplay=true and surfaces the right dialog then.
                // A rejected token is already surfaced by its own alert (refreshRemoteUrlsIfNecessary).
                if (autoplay && !_externalStreamAuthError.value) {
                    // Cross-device external item with no matching local server: show the
                    // connect-your-server prompt INSTEAD of the generic error (never both).
                    val missing = missingExternalServerPrompt(context, refreshedItem, processedDir)
                    if (missing != null) {
                        _missingExternalServer.value = missing
                    } else if (failedOnRejectedSession(rejectedLookupUuid, refreshedItem.uuid)) {
                        reportExternalStreamAuthError()
                    } else {
                        val lastSource = determineLastTriedSource(context, refreshedItem, processedDir)
                        val message = context.getString(R.string.playback_error_cannot_play, lastSource)
                        _playbackError.value = message
                    }
                }
            }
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

    /** After a load that came to nothing: the player still holds the book before, and maybe plays it. It stays, as on iOS. */
    private suspend fun showHeldBookAsCurrent(context: Context) {
        _currentPlayable.value?.let { getRepository(context).getItemById(it.uuid) }
            ?.let { showAsCurrent(context, it, positionMs = currentWholeBookMs()) }
        _isTransitioning.value = false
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
     * The server to prompt "connect your server" for, or null when this isn't that case.
     * True exactly when the item is a media-server item (non-hardcover resource), has no local
     * audio, and [ExternalServiceUtils.serverForResource] resolves no configured server for its
     * hostId — i.e. playback failed BECAUSE the server this book streams from isn't set up on
     * this device.
     */
    private suspend fun missingExternalServerPrompt(
        context: Context,
        item: LibraryItemEntity,
        processedDir: File,
    ): ExternalServiceUtils.MissingServer? = withContext(Dispatchers.IO) {
        val hasLocalFile = item.relativePath?.let { File(processedDir, it).exists() } == true
        val servers = com.tortugapower.audiobookplayer.repository.ExternalServerRepository(
            AppDatabase.getDatabase(context).externalServerDao()
        )
        // Pure decision lives in ExternalServiceUtils (testable without this singleton).
        ExternalServiceUtils.missingServerPrompt(
            servers, item.externalResources, hasLocalFile,
            hasRemoteUrl = !item.remoteURL.isNullOrEmpty(),
        )
    }

    fun playItemByPath(context: Context, path: String, autoplay: Boolean = true, showPlayer: Boolean = true) {
        updateProgress(context)
        scope.launch(Dispatchers.IO) {
            val item = getRepository(context).getItemByIdOrPath(path)
            if (item != null) {
                launch(Dispatchers.Main) {
                    playItem(context, item, autoplay = autoplay)
                    if (!autoplay) player?.pause() // the same book, already playing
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
     *  main thread. Shared by [playItem] and the Android Auto browse resolver. */
    private suspend fun buildPlayableModel(
        context: Context,
        item: LibraryItemEntity,
        isBound: Boolean,
        processedDir: File,
        userInitiated: Boolean
    ): Pair<PlayableItem, LibraryItemEntity> = withContext(Dispatchers.IO) {
        val refreshedItem = refreshRemoteUrlsIfNecessary(context, item, isBound, processedDir, userInitiated)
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

    /** File media items + start position, for an external session (Android Auto) to set on the player. */
    data class SessionMediaItems(val items: List<MediaItem>, val startIndex: Int, val startPositionMs: Long)

    /**
     * Android Auto browse-play: load [path], set up the playback MODEL + player settings (currentItem/
     * playable/timeline for [com.tortugapower.audiobookplayer.service.BookTimelinePlayer] virtualization,
     * speed/volume), and RETURN the file media items + start position for the SESSION to set on its player
     * itself. We must NOT set the player here (the session does that from the return value): pushing an
     * empty/non-idle playlist would crash `SimpleBasePlayer.getState`. Returns null if [path] can't resolve.
     */
    suspend fun resolveSessionMediaItems(context: Context, path: String): SessionMediaItems? {
        val item = getRepository(context).getItemByPath(path) ?: return null
        if (_currentItem.value?.uuid != item.uuid) updateProgress(context)
        // A browse-play is a MANUAL tap, never an autoplay transition — same rule as playItem (a
        // finished book restarts from 0:00 regardless of the autoplay-restart preference). Picking
        // another book is a load, though: its play doesn't re-arm the auto sleep timer (iOS CarPlay).
        val isLoad = isLoadPlay(autoplay = true, item.uuid, _currentItem.value?.uuid)
        if (shouldRestartFromZero(item.isFinished, fromBeginning = false, isAutoplayTransition = false, autoplayRestartFinished = autoplayRestartFinished)) {
            item.currentTime = 0.0; item.isFinished = false; item.percentCompleted = 0.0
            getRepository(context).updateItemProgress(item.uuid, 0.0, false)
        }
        val processedDir = File(context.filesDir, "Processed")
        val isBound = item.type == com.tortugapower.audiobookplayer.database.entities.ItemType.BOUND
        // A browse-play in the car is the user's own pick.
        val (playable, refreshedItem) = buildPlayableModel(context, item, isBound, processedDir, userInitiated = true)
        val mediaItems = buildMediaItems(playable, processedDir, null)
        if (mediaItems.isEmpty()) return null
        // Only a pick that resolved loads anything: after a failed one the session keeps the loaded book
        PlaybackSettingsManager.setLastItemUuid(context, item.uuid)
        val speed = speedFor(context, refreshedItem)

        // As in playItem: the player still holds the book before, until the session sets these files on it
        loadJob?.cancel()
        _isTransitioning.value = true
        loadPlayPending = isLoad
        lastLoadUserInitiated = true

        _currentItem.value = refreshedItem
        updateProgress(context)
        _currentPlayable.value = playable
        _currentTimeline.value = if (isBound) playable.timeline else null
        val local = if (isBound) playable.timeline.toLocal((refreshedItem.currentTime * 1000).toLong())
                    else BoundTimeline.PlayerPosition(0, (refreshedItem.currentTime * 1000).toLong())
        _positionMs.value = (refreshedItem.currentTime * 1000).toLong()
        _playbackSpeed.value = speed
        player?.setPlaybackSpeed(speed)
        applyVolume(_volumeBoost.value, _playbackVolume.value)
        return SessionMediaItems(mediaItems, local.mediaItemIndex, local.positionMs)
    }

    /** Pause playback (no-op if already paused). Used by the sleep timer so it never accidentally resumes. */
    fun pause() {
        player?.pause()
    }

    /**
     * Rebuilds the last-played book into the controller (playlist, saved position, speed/volume).
     * Runs on IO; the final player mutation hops to Main and is AWAITED, so when this returns the
     * playlist is actually populated — [awaitPlayer] relies on that via [restoreSettled].
     */
    private suspend fun restoreLastPlayedItem(appContext: Context, mediaController: MediaController) {
        val lastUuid = PlaybackSettingsManager.getLastItemUuid(appContext).first() ?: return
        val item = getRepository(appContext).getItemById(lastUuid) ?: return
        val processedDir = File(appContext.filesDir, "Processed")

        // Same account gate as playItem, silent flavor: without it, a signed-out user's last book
        // restores on launch and its stale presigned URL resumes just fine for days.
        if (remoteStreamingBlocked(appContext, item, processedDir)) return

        // Update navigation states
        val next = getRepository(appContext).getAdjacentItem(item.uuid, next = true) != null
        val prev = getRepository(appContext).getAdjacentItem(item.uuid, next = false) != null

        // Build the playback model (back-filling artwork) and the Media3 playlist.
        val isBound = item.type == com.tortugapower.audiobookplayer.database.entities.ItemType.BOUND
        // Silent: a restore at launch never raises an alert.
        val refreshedItem = refreshRemoteUrlsIfNecessary(appContext, item, isBound, processedDir, userInitiated = false)
        val playable = if (isBound) {
            val subItems = getRepository(appContext).getItemsInPathSync(refreshedItem.relativePath ?: "")
            val books = subItems.filter { it.type == com.tortugapower.audiobookplayer.database.entities.ItemType.BOOK }
            extractMissingArtwork(books, appContext)
            books.forEach { ensureChaptersExtracted(it, appContext) }
            val chaptersBySubBook = books.associate {
                it.uuid to getRepository(appContext).getChaptersForBook(it.uuid).first()
            }
            PlayableItemBuilder.buildBound(refreshedItem, subItems, chaptersBySubBook)
        } else {
            extractMissingArtwork(listOf(refreshedItem), appContext)
            ensureChaptersExtracted(refreshedItem, appContext)
            PlayableItemBuilder.buildSingle(refreshedItem, getRepository(appContext).getChaptersForBook(refreshedItem.uuid).first())
        }

        val mediaItems = buildMediaItems(playable, processedDir)
        if (mediaItems.isNotEmpty()) {
            val speed = speedFor(appContext, refreshedItem)
            // For a single BOOK the player offset is just the saved whole-book time.
            val local = if (isBound) {
                playable.timeline.toLocal((refreshedItem.currentTime * 1000).toLong())
            } else {
                BoundTimeline.PlayerPosition(0, (refreshedItem.currentTime * 1000).toLong())
            }
            withContext(Dispatchers.Main) {
                // The user picked a book while this one's server was being asked: theirs stays
                if (_currentItem.value != null) return@withContext
                _currentPlayable.value = playable
                _currentTimeline.value = if (isBound) playable.timeline else null
                _hasNextItem.value = next
                _hasPreviousItem.value = prev
                _isTransitioning.value = true

                // Silent: a book that fails to load here alerts only once the user plays it.
                lastLoadUserInitiated = false
                mediaController.setMediaItems(mediaItems, local.mediaItemIndex, local.positionMs)
                mediaController.prepare()

                // Apply speed and volume
                _playbackSpeed.value = speed
                mediaController.setPlaybackSpeed(speed)
                applyVolume(_volumeBoost.value, _playbackVolume.value)

                // Finalize restoration
                _currentItem.value = refreshedItem
                // Seed the intended whole-book position (positionMs is whole-book);
                // prepare() is async so the live player is still 0 here.
                _positionMs.value = (refreshedItem.currentTime * 1000).toLong()
            }
            // Offloaded book restored on cold start: fetch embedded chapters in the background too.
            extractRemoteChaptersInBackground(appContext, refreshedItem, isBound)
        }
    }

    /**
     * Persists progress, then stops playback and unloads the current item. Must be called on the
     * main thread. Used when the loaded book's backing file is about to be deleted (Storage
     * Management), so ExoPlayer releases the file instead of stalling mid-playback.
     */
    fun stopAndUnloadCurrentItem(context: Context) {
        updateProgress(context)
        loadJob?.cancel()
        player?.pause() // stop() keeps playWhenReady, and the next book's play would then change nothing to be told of
        player?.stop()
        player?.clearMediaItems()
        _isPlaying.value = false
        playWhenReadyFlag = false
        playbackQueuedFlag = false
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
     * Suspends until the MediaController has connected AND the last-played-item restore has
     * settled, or [timeoutMs] elapses. Entry points that can arrive before initialization
     * completes (e.g. a widget tap cold-starting the process) must await this instead of hitting
     * the `player ?: return` no-op guards — a bound-but-unpopulated player would make play/pause
     * and seeks silently no-op, and a playItem could be overwritten by the in-flight restore.
     */
    suspend fun awaitPlayer(timeoutMs: Long = 5_000): Player? {
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            connectedPlayer().also { restoreSettled.await() }
        }
    }

    private suspend fun connectedPlayer(): Player {
        while (true) {
            player?.let { return it }
            delay(50)
        }
    }

    /** Start playback (no-op if already playing). Used by the "play" deep link, which must never pause. */
    fun play() {
        val p = player ?: return
        if (isPlaying.value) return
        if (blockedByStorage()) return
        if (p.playbackState == Player.STATE_IDLE) {
            p.prepare()
        } else if (p.playbackState == Player.STATE_ENDED) {
            p.seekTo(0)
        }
        p.play()
    }

    fun togglePlayPause() {
        val p = player ?: return
        // Toggle on the SAME intent the button displays (isPlaying = queued || playWhenReady while
        // READY/BUFFERING), not Media3's raw isPlaying: while buffering or during the queued-load window the
        // button shows "playing", so a tap must pause rather than call play() again.
        if (isPlaying.value) {
            p.pause()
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
     *  - BOUND + chapter context: the session passes the per-file playlist through, so map to
     *    (sub-book index, per-item offset) here.
     *  - single BOOK: position is already whole-book.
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
            pendingWholeBookSeek.isPendingFor(playable) || controllerChapterIndex(p) != null ->
                seekWholeBookInSession(p, playable, wholeBookMs.coerceIn(0L, timeline.totalDurationMs))
            // WHOLE_BOOK window (BOUND book context) or single-book passthrough: the window is whole-book.
            else -> {
                clearPendingWholeBookSeek()
                p.seekTo(wholeBookMs.coerceIn(0L, timeline.totalDurationMs))
            }
        }
    }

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
     * Create a bookmark at the current whole-book position (dedup against an existing one), mirroring
     * the in-app [PlayerViewModel.addBookmark]. Whole-book seconds so it round-trips like the in-app
     * bookmarks; sync scheduling is handled by the repository.
     */
    suspend fun createBookmarkAtCurrentPosition(context: Context): BookmarkOutcome {
        val item = _currentItem.value ?: return BookmarkOutcome.Failed
        if (player == null) return BookmarkOutcome.Failed
        val timeSeconds = currentWholeBookMs() / 1000.0
        val repository = getRepository(context)
        val existing = repository.getBookmarkAtTime(item.uuid, timeSeconds)
        if (existing != null) return BookmarkOutcome.Existed(existing.time)
        repository.addBookmark(BookmarkEntity(bookUuid = item.uuid, time = timeSeconds))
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
     * reads sub-books back from the database. Local-only (the URL is never synced). [onSessionExpired] runs
     * when a server rejects its token. Returns the uuids that got one.
     */
    private suspend fun saveSubStreams(
        context: Context,
        repo: LibraryRepository,
        subItems: List<LibraryItemEntity>,
        processedDir: File,
        onSessionExpired: (() -> Unit)?,
    ): Set<String> {
        val remote = subItems.filter { sub -> sub.relativePath?.let { File(processedDir, it).isFile } != true }
        val urls = repo.externalStreamUrlsFor(remote, onSessionExpired)
        val dao = AppDatabase.getDatabase(context).libraryDao()
        urls.forEach { (uuid, url) -> dao.updateLinks(uuid, url, artworkURL = null) }
        return urls.keys
    }

    /**
     * [userInitiated]: a media server rejecting its stored token while looking up what to stream raises the
     * same alert as a stream answering 401 — only for loads the user started (silent loads never alert), and
     * only when nothing else can play the book (a cloud copy plays regardless).
     */
    private suspend fun refreshRemoteUrlsIfNecessary(
        context: Context,
        item: LibraryItemEntity,
        isBound: Boolean,
        processedDir: File,
        userInitiated: Boolean
    ): LibraryItemEntity {
        var lookupRejected = false
        val onSessionExpired: () -> Unit = { lookupRejected = true }
        // Whether the BookPlayer cloud copy covers what the media server couldn't.
        var cloudServed = false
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
            val externalUrl = if (isBound) null else repo.externalStreamUrlsFor(listOf(item), onSessionExpired)[item.uuid]
            val resolvedItem = item.also { if (externalUrl != null) it.remoteURL = externalUrl }
            // The fresh links are stored as links only, never by writing the book back (LibraryDao.updateLinks): the
            // re-read below then has them, with the position as it is now
            val dao = AppDatabase.getDatabase(context).libraryDao()
            val saveLinks: suspend (String, String, String?) -> Unit = { uuid, url, artwork -> dao.updateLinks(uuid, url, artwork) }

            try {
                if (isBound) {
                    cloudServed = VolumeUrlRefresh(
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
                        saveStreams = { books -> saveSubStreams(context, repo, books, processedDir, onSessionExpired) },
                        saveLinks = saveLinks,
                        isDownloaded = { book -> book.relativePath?.let { File(processedDir, it).isFile } == true },
                    ).refresh(resolvedItem.relativePath ?: "")
                    android.util.Log.d("PlaybackManager", "✅ Refreshed remote URLs for bound item sub-books")
                } else {
                    // Media-server-first: a saved Jellyfin/ABS server keeps streaming (LAN speed, zero S3
                    // egress), and the BookPlayer cloud copy plays only what no server serves, stored URL or not.
                    cloudServed = BookUrlRefresh(
                        // Bounded like the volume's fetch: it now runs for books with no stored URL too, such as a
                        // media-server book whose server isn't saved here, which should reach its prompt promptly.
                        fetchCloudFile = BookUrlRefresh.cloudListing(CONTENTS_FETCH_TIMEOUT_MS),
                        saveLinks = saveLinks,
                    ).refresh(resolvedItem, externalUrl)
                    if (cloudServed) android.util.Log.d("PlaybackManager", "✅ Refreshed remote URL for single item: ${resolvedItem.title}")
                }
            } catch (e: Exception) {
                // Each link was stored as it was resolved: what's left plays from what's stored
                StorageMonitor.reportFailure(context, e)
                android.util.Log.e("PlaybackManager", "❌ Failed to refresh remote URL(s): ${e.message}")
            }
            if (reportsStreamAuthError(userInitiated, lookupRejected, cloudServed)) reportExternalStreamAuthError()
        }
        rejectedLookupUuid = rejectedLookupMark(item.uuid, lookupRejected, cloudServed)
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

/**
 * Pure whole-book progress arithmetic (0..1): [positionMs] over the book's total duration, clamped, and
 * 0 when the duration is unknown or non-positive. Extracted from [PlaybackManager.wholeBookProgress] so it
 * can be unit-tested without the Android-bound singleton (same rationale as `PlaybackTickPolicy`).
 */
internal fun wholeBookProgressFor(positionMs: Long, durationSeconds: Double?): Float {
    val durationMs = ((durationSeconds ?: 0.0) * 1000).toLong()
    return if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
}
