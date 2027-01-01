package com.tortugapower.audiobookplayer.service

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.session.DefaultMediaNotificationProvider
import com.tortugapower.audiobookplayer.logic.MediaButtonStart
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.core.content.IntentCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.tortugapower.audiobookplayer.logic.MediaServerSessions
import com.tortugapower.audiobookplayer.logic.PlaybackForeground
import com.tortugapower.audiobookplayer.logic.PlaybackManager
import com.tortugapower.audiobookplayer.logic.PlaybackSettingsManager
import com.tortugapower.audiobookplayer.network.SessionExpiredException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Abstract Media3 playback service shared by the phone ([com.tortugapower.audiobookplayer.service]'s
 * `AudioPlayerService`) and the Wear standalone player. It owns everything that is identical on both
 * targets — Media3/ExoPlayer/audio-focus behave the same on a phone and a watch, unlike iOS which had to
 * fork its watch player for `AVAudioSession`:
 *
 *  - the ExoPlayer build (audio attributes + focus, "becoming noisy", per-item wake mode);
 *  - the [MediaServerDataSource] that authorises each request of an external-server stream (and of its
 *    notification cover art) as it's opened, and the [StreamRetryPolicy] that takes a refusal as final;
 *  - the [BookTimelinePlayer] wrap that gives the OS notification / lock-screen scrubber the in-app
 *    player's whole-book / chapter context;
 *  - the [LoudnessBooster] volume boost, wired to the shared volume-boost setting;
 *  - the shared [BaseLibrarySessionCallback] (command withholding + rewind/fast-forward/speed custom
 *    actions + Bluetooth media-button remap) and Bluetooth/headset seek behavior.
 *
 * A concrete target subclasses this and supplies only its own pieces: the session-launch [PendingIntent]
 * ([createSessionActivity]), the Now Playing custom-button row with its localized names
 * ([buildMediaButtonPreferences]), and the session callback ([createSessionCallback] — typically a
 * [BaseLibrarySessionCallback] subclass adding a browse tree / target-specific custom actions). Only the
 * concrete subclass is a registered `<service>` in a manifest; this base never is.
 */
abstract class MediaPlaybackService : MediaLibraryService() {

    protected var player: ExoPlayer? = null
        private set
    protected var mediaSession: MediaLibrarySession? = null
        private set
    /**
     * The volume-boost effect. Every LoudnessEnhancer call runs on the booster's own thread: creating
     * or releasing an audio effect is a synchronous binder call into audioserver that can stall for
     * seconds on some devices, and doing it on the main thread was Sentry ANDROID-BOOKPLAYER-11.
     */
    private val loudnessBooster = LoudnessBooster()

    /**
     * Mirror of the "Progress Bar Seeking" setting (iOS: `changePlaybackPositionCommand.isEnabled`):
     * whether OS surfaces — notification / lock screen, Android Auto, Bluetooth AVRCP — may scrub. The
     * in-app controller ([PlaybackManager]) is never gated; only what the OS shows changes.
     */
    @Volatile private var remoteSeekEnabled = true
    private var sessionCallback: MediaLibrarySession.Callback? = null

    /** The session's player, for the app's whole-book seeks ([APP_ACTION_SEEK_WHOLE_BOOK]) */
    private var timelinePlayer: BookTimelinePlayer? = null

    protected val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /** The Activity to launch when the user taps the media notification (phone: opens the player). */
    protected abstract fun createSessionActivity(): PendingIntent?

    /** The session callback — subclass a [BaseLibrarySessionCallback] to keep the shared transport
     *  behavior and add browse / target-specific custom actions on top. */
    protected abstract fun createSessionCallback(): MediaLibrarySession.Callback

    /** The Now Playing custom-button row. Localized display names live in the target's resources, so
     *  this is target-supplied; rebuilt on speed change via [refreshMediaButtons]. */
    protected abstract fun buildMediaButtonPreferences(): List<CommandButton>

    /**
     * A media button restarting the service below Android 12 (MediaButtonStart): media3 only calls startForeground
     * once playback starts, so a key that doesn't start it (a pause from a disconnecting headset or car) would leave
     * startForegroundService's obligation unmet and Android 11 declares an ANR. Met here at once with a brief
     * notification on media3's own channel, removed again; a key that starts playback is promoted by media3 as usual.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (MediaButtonStart.mustPromote(Build.VERSION.SDK_INT, intent?.action, ::isForegroundNow)) {
            meetForegroundObligation()
        }
        return super.onStartCommand(intent, flags, startId)
    }

    /**
     * Whether ActivityManager's own record has this service in the foreground. Not `foregroundServiceType`: it keeps
     * the last type after media3 has demoted the service (measured for ForegroundStartRefusals, #124), which would
     * skip the obligation and bring the ANR back.
     */
    @Suppress("DEPRECATION") // getRunningServices still returns the caller's own services, the only use here
    private fun isForegroundNow(): Boolean =
        getSystemService(ActivityManager::class.java)?.getRunningServices(Int.MAX_VALUE)
            ?.any { it.service == ComponentName(this, javaClass) && it.foreground } == true

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun meetForegroundObligation() {
        try {
            val notifications = getSystemService(NotificationManager::class.java)
            val channelId = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
            if (notifications.getNotificationChannel(channelId) == null) {
                notifications.createNotificationChannel(
                    NotificationChannel(
                        channelId,
                        getString(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_NAME_RESOURCE_ID),
                        NotificationManager.IMPORTANCE_LOW,
                    )
                )
            }
            val notification = NotificationCompat.Builder(this, channelId)
                .setSmallIcon(androidx.media3.session.R.drawable.media3_notification_small_icon)
                .setSilent(true)
                .build()
            ServiceCompat.startForeground(
                this, MEDIA_BUTTON_START_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            android.util.Log.w("MediaPlaybackService", "Couldn't meet the media button start's foreground obligation", e)
        }
    }

    /** Called once the session is built, for target-specific observers (phone: Android Auto Recent
     *  refresh). The shared volume-boost and speed observers are already running by this point. */
    protected open fun onSessionReady() {}

    /** Android refused the service's foreground start; media3 caught it, and playback goes on in the background */
    protected open fun onForegroundStartRefused() {}

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        setListener(object : Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                PlaybackForeground.onPromotionRefused()
                onForegroundStartRefused()
            }
        })

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(false)

        // DefaultDataSource handles file://, asset://, etc. automatically
        val dataSourceFactory = DefaultDataSource.Factory(this) {
            MediaServerDataSource(httpDataSourceFactory.createDataSource(), MediaServerSessions.shared(this))
        }

        player = ExoPlayer.Builder(this)
            // handleAudioFocus = true: ExoPlayer requests/holds audio focus while playing. Required for
            // Android Auto — the car only routes audio to its speakers for the app that holds media
            // focus, so without it playback advances but is silent in the car (progress moves, no sound).
            // Also gives correct ducking/pause on calls & nav prompts, matching iOS's AVAudioSession.
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            // Safe default before the first item resolves; narrowed per-item below (a Wi-Fi lock is
            // only needed while actually streaming). Requires only the WAKE_LOCK permission; ExoPlayer
            // acquires/releases the wake lock (and Wi-Fi lock, in NETWORK mode) with the play state.
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setMediaSourceFactory(
                // A raw .aac or .amr has no index, and a seek in one, opening it at its place included, went to its start. Its
                // places are worked out from its bitrate: close, and only in files with no better way.
                DefaultMediaSourceFactory(this, DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true))
                    .setDataSourceFactory(dataSourceFactory)
                    .setLoadErrorHandlingPolicy(StreamRetryPolicy())
            )
            .build()

        player?.let { p ->
            // Narrow the wake mode per item: hold the Wi-Fi lock only while a chapter actually streams
            // from a remote URL; local files need just the CPU lock (saves battery for the common
            // local-playback case). Re-evaluated on each transition, so BOUND books with mixed
            // local/remote chapters get the right mode per chapter.
            p.addListener(object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    p.setWakeMode(wakeModeFor(mediaItem))
                }

                // The LoudnessEnhancer must attach to the REAL audio session, which ExoPlayer only
                // assigns once audio initializes (it's 0/UNSET at build time — attaching then fails
                // with ERROR_NO_INIT on many devices, e.g. Samsung, leaving boost a silent no-op).
                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    loudnessBooster.attach(audioSessionId)
                }

                // The player's own pauses, headphones unplugged or the sound lost to another app. Read on the REAL player:
                // while a play waits for its book the session shows "playing", and its controllers aren't told. A lost
                // sound is told again at every pause until the next play: only the first is news.
                private var soundLost = false

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    val lost = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                    if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY || (lost && !soundLost)) {
                        PlaybackManager.forgetPlay()
                    }
                    soundLost = !playWhenReady && (soundLost || lost)
                }

                // Read here on the REAL player: the cause chain doesn't survive the session-controller
                // bundling that PlaybackManager, told of the same error right after, sees.
                override fun onPlayerError(error: PlaybackException) {
                    val causes = generateSequence<Throwable>(error) { it.cause }
                    PlaybackManager.noteStreamFailure(
                        expiredServerId = causes.firstNotNullOfOrNull { it as? SessionExpiredException }?.serverId,
                        connectionLost = causes.any {
                            it is HttpDataSource.HttpDataSourceException && it !is HttpDataSource.InvalidResponseCodeException
                        },
                    )
                }
            })

            // Wrap the ExoPlayer so the session (and thus the OS notification scrubber) reports a
            // whole-book timeline for BOUND books in book context, matching the in-app player. The
            // real ExoPlayer `p` keeps its per-file playlist (gapless auto-advance); the service still
            // drives `p` directly for media-button seeks and the LoudnessEnhancer / wake mode.
            val sessionPlayer = BookTimelinePlayer(
                wrapped = p,
                timelineFlow = PlaybackManager.currentTimeline,
                chapterContextFlow = PlaybackManager.useChapterContext,
                playableFlow = PlaybackManager.currentPlayable,
                chapterIndexFlow = PlaybackManager.currentChapterIndex,
                scope = serviceScope,
                playIntentFlow = PlaybackManager.playIntent,
                isLoadingBook = { PlaybackManager.isLoadingBook },
                onPlayWhenReady = { PlaybackManager.onSessionPlayWhenReady(it, fromApp = isFromApp()) },
            ).also { timelinePlayer = it }

            val callback = createSessionCallback().also { sessionCallback = it }
            val builder = MediaLibrarySession.Builder(this, sessionPlayer, callback)
                // media3 keeps session ids in a process-wide registry and refuses a duplicate. With the
                // default "" id, one session that was never released — a build that failed after
                // registering, an OEM retrying service creation in the same process — made every later
                // service creation die with "Session ID must be unique" (Sentry ANDROID-BOOKPLAYER-1A).
                // Controllers connect through the service's ComponentName, never by id, so each instance
                // simply takes a fresh one.
                .setId("bookplayer-${SESSION_SEQUENCE.getAndIncrement()}")
                .setMediaButtonPreferences(buildMediaButtonPreferences())
                // Load notification artwork through the same data source factory as playback, so
                // external-server covers (auth via headers, not URL tokens) render in the media
                // notification too.
                .setBitmapLoader(
                    CacheBitmapLoader(
                        DataSourceBitmapLoader(DataSourceBitmapLoader.DEFAULT_EXECUTOR_SERVICE.get(), dataSourceFactory)
                    )
                )
            createSessionActivity()?.let { builder.setSessionActivity(it) }
            mediaSession = builder.build()

            // Attach the boost now only if the player already has a real session id
            // (it usually doesn't — onAudioSessionIdChanged above handles the normal path).
            if (p.audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
                loudnessBooster.attach(p.audioSessionId)
            }
        }

        // Observe volume boost setting
        serviceScope.launch {
            PlaybackSettingsManager.getVolumeBoost(this@MediaPlaybackService).collectLatest { enabled ->
                loudnessBooster.setEnabled(enabled)
            }
        }

        // Progress Bar Seeking: (re)advertise the seek commands to every connected OS controller when
        // the setting flips, so the lock-screen scrubber appears/disappears without a reconnect.
        serviceScope.launch {
            PlaybackSettingsManager.getProgressBarSeeking(this@MediaPlaybackService).collectLatest { enabled ->
                remoteSeekEnabled = enabled
                applyRemoteSeekPolicy()
            }
        }

        // Keep the Now Playing speed button's glyph in sync with the live playback speed.
        serviceScope.launch {
            PlaybackManager.playbackSpeed.drop(1).collect { refreshMediaButtons() }
        }

        onSessionReady()
    }

    /** Rebuild + push the Now Playing custom-button row to reflect current speed / chapter / bookmark state. */
    protected fun refreshMediaButtons() {
        mediaSession?.setMediaButtonPreferences(buildMediaButtonPreferences())
    }

    /** Re-send each connected controller's available commands under the current seek policy. */
    private fun applyRemoteSeekPolicy() {
        val session = mediaSession ?: return
        val callback = sessionCallback as? BaseLibrarySessionCallback ?: return
        session.connectedControllers.forEach { controller ->
            session.setAvailableCommands(
                controller,
                callback.sessionCommandsFor(session, controller),
                callback.playerCommandsFor(session, controller)
            )
        }
    }

    /**
     * Our own in-process [androidx.media3.session.MediaController] (PlaybackManager, and the Wear
     * bridges that drive it). The media-notification controller is also our package but represents the
     * platform session — the lock screen / System UI read its commands — so it is NOT in-app.
     */
    private fun isInAppController(session: MediaSession, controller: MediaSession.ControllerInfo): Boolean =
        controller.packageName == packageName &&
            controller.controllerVersion != MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION &&
            !session.isMediaNotificationController(controller)

    /** Whether the command being handled is our own controller's. Nobody's (the app swiped away) isn't. */
    private fun isFromApp(): Boolean =
        mediaSession?.let { session -> session.controllerForCurrentRequest?.let { isInAppController(session, it) } } == true

    /**
     * CPU-only wake lock for local files; CPU + Wi-Fi lock only when the item streams from a remote
     * URL (so the Wi-Fi radio isn't held awake during local playback).
     */
    private fun wakeModeFor(mediaItem: MediaItem?): Int {
        val scheme = mediaItem?.localConfiguration?.uri?.scheme?.lowercase()
        return if (scheme == "http" || scheme == "https") C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL
    }

    /**
     * Seek the player by the live configured interval. Delegates to PlaybackManager so a BOUND book's
     * skip crosses sub-book (chapter) boundaries on the whole-book timeline instead of clamping inside
     * the current file — same behavior as the in-app transport controls.
     */
    protected fun seekRelative(forward: Boolean) {
        val p = player ?: return
        val seconds = if (forward) PlaybackManager.forwardInterval.value else PlaybackManager.rewindInterval.value
        val deltaMs = seconds * 1000L
        PlaybackManager.seekRelativeAcrossChapters(p, if (forward) deltaMs else -deltaMs)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaSession
    }

    /**
     * media3 promotes and demotes the service from here: published to [PlaybackForeground] first, so a demotion is
     * announced while the app still holds the foreground.
     */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        PlaybackForeground.onNotificationUpdate(startInForegroundRequired)
        super.onUpdateNotification(session, startInForegroundRequired)
    }

    override fun onDestroy() {
        PlaybackForeground.onNotificationUpdate(false)
        // Stop the settings + BookTimelinePlayer collectors before releasing the player, so a late
        // flow emission can't drive invalidateState()/getState() against a released ExoPlayer.
        serviceScope.cancel()
        mediaSession?.run {
            // The session is released even if the player throws: it is what the registry holds.
            try {
                player.release()
            } finally {
                release()
                mediaSession = null
                timelinePlayer = null
            }
        }
        loudnessBooster.release()
        player = null
        super.onDestroy()
    }

    /**
     * The shared session callback: withholds the standard skip / relative-seek player commands (so
     * System UI can't replace our custom rewind / fast-forward glyphs), advertises the custom transport
     * actions, handles rewind / fast-forward / speed-cycle, and remaps Bluetooth/headset gestures to
     * seek-by-interval. A target extends this to add a browse tree ([MediaLibrarySession.Callback]'s
     * `onGetChildren` etc.) and its own custom actions ([customSessionCommands] + [onCustomSessionCommand]).
     */
    open inner class BaseLibrarySessionCallback : MediaLibrarySession.Callback {
        /** Custom session commands to advertise on connect, on top of rewind / forward / speed. Override
         *  to add target-specific actions (phone: add-bookmark). */
        protected open fun customSessionCommands(): List<SessionCommand> = emptyList()

        /** Handle a target-specific custom action (phone: add-bookmark). Return null to fall through to
         *  the framework default. Rewind / forward / speed are already handled by the base. */
        protected open fun onCustomSessionCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult>? = null

        /**
         * Withhold the standard skip / relative-seek player commands so System UI can't replace our
         * custom rewind / fast-forward icons with its own skip-track glyphs. Everything else (play/pause,
         * speed, volume, media-item changes) stays. The scrubber's command (seek-in-current-item) is
         * additionally withheld from OS controllers while Progress Bar Seeking is off; the app's own
         * controller always keeps it (the in-app seek bar is not what the setting is about). Seek-to-item
         * deliberately stays: in chapter context the session shows one playlist entry per chapter, and
         * Android Auto's queue picks a chapter through it — iOS likewise disables only the scrubber
         * (`changePlaybackPositionCommand`), never chapter selection.
         *
         * The app's own controller gets the current entry only, not the playlist (COMMAND_GET_TIMELINE): all it reads
         * is on that entry, and media3 can leave it on a playlist that isn't the session's. After a load it shows the
         * files it sent until the session's update arrives, and a command sent once the session has run the load but
         * before that update (a second load, a volume change) makes media3 take those files for the session's playlist.
         * A chapter's index was then read against them: past their count the app crashed ("Invalid PlayerInfo update",
         * docs/crash-repro.md), within it the position was another file's. Without the command, every update carries
         * the entry it's about.
         */
        fun playerCommandsFor(session: MediaSession, controller: MediaSession.ControllerInfo): Player.Commands {
            val builder = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                .remove(Player.COMMAND_SEEK_TO_NEXT)
                .remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .remove(Player.COMMAND_SEEK_TO_PREVIOUS)
                .remove(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .remove(Player.COMMAND_SEEK_BACK)
                .remove(Player.COMMAND_SEEK_FORWARD)
            if (isInAppController(session, controller)) {
                builder.remove(Player.COMMAND_GET_TIMELINE)
            } else if (!remoteSeekEnabled) {
                builder.remove(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            }
            return builder.build()
        }

        /**
         * Our custom rewind / fast-forward / speed actions on top of the library-INCLUSIVE default set:
         * for a MediaLibrarySession, DEFAULT_SESSION_COMMANDS omits the browse (library) commands, so a
         * MediaBrowser (Android Auto) would be PERMISSION_DENIED on getLibraryRoot/getChildren and never
         * render the browse tree.
         */
        fun sessionCommandsFor(session: MediaSession, controller: MediaSession.ControllerInfo): SessionCommands =
            MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                .add(SessionCommand(APP_ACTION_REWIND, Bundle.EMPTY))
                .add(SessionCommand(APP_ACTION_FORWARD, Bundle.EMPTY))
                .add(SessionCommand(APP_ACTION_CYCLE_SPEED, Bundle.EMPTY))
                .apply {
                    // Only the app's controller has a whole-book position to send (PlaybackManager.seekWholeBook)
                    if (isInAppController(session, controller)) add(SessionCommand(APP_ACTION_SEEK_WHOLE_BOOK, Bundle.EMPTY))
                    customSessionCommands().forEach { add(it) }
                }
                .build()

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(playerCommandsFor(session, controller))
                .setAvailableSessionCommands(sessionCommandsFor(session, controller))
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            return when (customCommand.customAction) {
                APP_ACTION_REWIND -> {
                    seekRelative(forward = false)
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                APP_ACTION_FORWARD -> {
                    seekRelative(forward = true)
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                // Speed persists → the playbackSpeed observer rebuilds the button with the new glyph.
                APP_ACTION_CYCLE_SPEED -> {
                    PlaybackManager.cyclePlaybackSpeed(this@MediaPlaybackService)
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                // The app's controller seeking in chapter context (PlaybackManager.seekWholeBook): by whole-book
                // position, never by an index into a window that may have moved; offered to no other controller.
                APP_ACTION_SEEK_WHOLE_BOOK -> {
                    val player = timelinePlayer
                    if (player != null && isInAppController(session, controller) && args.containsKey(EXTRA_POSITION_MS)) {
                        player.seekWholeBook(args.getLong(EXTRA_POSITION_MS))
                        Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    } else {
                        Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                    }
                }
                else -> onCustomSessionCommand(session, controller, customCommand, args)
                    ?: super.onCustomCommand(session, controller, customCommand, args)
            }
        }

        override fun onMediaButtonEvent(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            intent: Intent
        ): Boolean {
            val keyEvent = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                ?: return super.onMediaButtonEvent(session, controllerInfo, intent)
            // Remap the Bluetooth/headset gestures to seek-by-interval (audiobook-friendly):
            // NEXT (2 taps) / dedicated fast-forward -> forward; PREVIOUS (3 taps) / rewind -> back.
            // We consume both the down and up events for these keys (acting once, on key-down) so the
            // default skip handling never runs.
            return when (keyEvent.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT,
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> {
                    if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                        seekRelative(forward = true)
                    }
                    true
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                KeyEvent.KEYCODE_MEDIA_REWIND,
                KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> {
                    if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                        seekRelative(forward = false)
                    }
                    true
                }
                else -> super.onMediaButtonEvent(session, controllerInfo, intent)
            }
        }
    }

    companion object {
        /**
         * The brief notification meeting a media button start's foreground obligation: never media3's (1001), which a
         * paused book may be showing, nor the sync service's (1002)
         */
        private const val MEDIA_BUTTON_START_NOTIFICATION_ID = 1003

        /** Per-process sequence for media session ids; see the `setId` call in [onCreate]. */
        private val SESSION_SEQUENCE = java.util.concurrent.atomic.AtomicInteger()

        const val APP_ACTION_REWIND = "com.tortugapower.audiobookplayer.action.REWIND"
        const val APP_ACTION_FORWARD = "com.tortugapower.audiobookplayer.action.FORWARD"
        // Now Playing speed-cycle custom action (shared: phone Auto + Wear).
        const val APP_ACTION_CYCLE_SPEED = "com.tortugapower.audiobookplayer.action.CYCLE_SPEED"
        // The app's own controller seeking a whole-book position ([EXTRA_POSITION_MS]): every seek in chapter
        // context, and any that comes before the book is open (PlaybackManager.seekWholeBook).
        const val APP_ACTION_SEEK_WHOLE_BOOK = "com.tortugapower.audiobookplayer.action.SEEK_WHOLE_BOOK"
        const val EXTRA_POSITION_MS = "com.tortugapower.audiobookplayer.extra.POSITION_MS"
    }
}
