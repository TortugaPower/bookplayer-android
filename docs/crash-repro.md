# Reproducing production crashes on the emulator

Every crash fix in this repo ships with two things: a unit test that reproduces the failing
condition, and a scripted emulator scenario under `scripts/chaos/` that demonstrates the crash on
the build before the fix and its absence after. The emulator proves the mechanism; the Sentry
per-release event breakdown a week after rollout proves the fleet. Both are required before an
issue is marked "resolved in release" in Sentry.

## Emulators

`scripts/chaos/create-avds.sh` creates the two AVDs the recipes assume (downloads the system
images on first run):

| AVD | Image | Why |
|---|---|---|
| `bp-lowend-31` | API 31 google_apis, Pixel 3a profile, 2 GB RAM, 2 cores | The low-end Android 12 phones that dominate the crash list. Per-app heap growth limit boots at 192 MB. `google_apis` (not Play) so `adb root` works. |
| `bp-api36` | API 36 google_apis, Pixel 7 profile | Android 15+/16 foreground-service rules: the dataSync 6 h budget, `onTimeout`, promotion deadlines. |

Boot: `$ANDROID_HOME/emulator/emulator -avd bp-lowend-31 -no-snapshot-load -no-boot-anim -no-audio`.
Install the build under test with `adb install -r -g app/build/outputs/apk/dev/debug/app-dev-debug.apk`
(the `dev` flavor needs no secrets and is debuggable, which `run-as` in the scripts requires).

## Recipes

### ANDROID-BOOKPLAYER-13 — DataStore corruption crash loop

`scripts/chaos/corrupt-playback-settings.sh`

Zero-fills `files/datastore/playback_settings.preferences_pb` and launches the app twice.

* Before: both launches die with `CorruptionException: Unable to parse preferences proto`
  (`InvalidProtocolBufferException: Protocol message contained an invalid tag (zero)`).
* After: the app starts, logs `W/PlaybackSettings: playback_settings is corrupt; resetting to defaults`,
  and rewrites the file. Unit test: `PlaybackSettingsCorruptionTest`.

### ANDROID-BOOKPLAYER-17 / -18 — OOM importing a file with a huge embedded cover

```
scripts/chaos/make-huge-cover-m4b.sh core/src/test/resources/chapterfixtures/m4b_MALFORMED.m4b /tmp/cover.m4b 60
scripts/chaos/heap-limit.sh 64m
adb shell pm clear com.tortugapower.audiobookplayer      # a same-named file is otherwise deduplicated
scripts/chaos/import-file.sh /tmp/cover.m4b
```

Cover art lives inside `moov/udta`, so a 60 MB cover makes a 60 MB `moov` (the Sentry files had
a 29 MB one). Import used to make **two** allocations the size of the cover, one line apart in
`ImportManager.createBookItem`:

1. `ArtworkManager.extractAndSaveArtwork` — `MediaMetadataRetriever.embeddedPicture` returns the
   whole picture as one array.
2. `AudioChapterExtractor` — read the whole `moov` into one array to find the chapter track.

Either one fails on a nearly full heap (the crashing phones had 10–13 MB of headroom at a 256 MB
limit; Sentry caught the second because production heaps happened to get past the first). The
`dev` build's live heap on a cleared install is only ~15 MB, so the limit has to come down to 64 MB
before a 60 MB allocation fails; the app still starts fine there.

* Before (verified 2026-09-02): `OutOfMemoryError: Failed to allocate a 62664136 byte allocation ...
  growth limit 67108864` at `ArtworkManager.extractAndSaveArtwork(ArtworkManager.kt:29)`; with the
  extractor alone fixed, the same file died there. With a `free`-atom `moov` instead
  (`make-huge-moov-m4b.sh`, no cover), the pre-fix build died in `FileByteSource.readAt` ←
  `AudioChapterExtractor.readTopLevelBox` ← `ChapterExtractionService` ← `createBookItem` — the
  production stack. Process dies, no item created.
* After: both files import at the 64 MB limit — 1 item, the fixture's 4 chapters, and a 49 KB
  artwork JPEG downsampled straight from the 60 MB PNG. No single read exceeds a few KB.
  Unit tests: `AudioChapterExtractorMemoryTest`, `EmbeddedCoverLocatorTest` (sources that refuse reads
  over 8 MB), `ArtworkManagerTest` (a real tiny PNG comes out as a JPEG).

How: `ContainerReaders.kt` walks MP4 boxes / ID3 frames as byte *ranges*; the extractor
materializes only the chapter `trak`, and `EmbeddedCoverLocator` hands `ArtworkManager` the
`covr`/`APIC` range, which is decoded through a stream with `inSampleSize`. Containers the locator
does not parse (FLAC, OGG…) still go through `MediaMetadataRetriever`, with an `OutOfMemoryError`
guard so a giant picture costs the cover, not the import. The `:app` `CoverArtResolver` (covers
resolved lazily for the library list, Android Auto and its remote prefetch) goes through the same
`ArtworkManager.saveEmbeddedArtwork`, keeping its "no art" negative cache distinct from transient failures.

Notes on the import flow, learned the hard way: an `ACTION_VIEW file://` intent only stages the
file and opens the import sheet; the item is created after **Accept** and then choosing
**Library** in the "Import Complete" dialog. `import-file.sh` drives both through the accessibility
tree. Files pushed to `/sdcard/Android/data/<pkg>` after `adb root` are unreadable by the app
(`EACCES`); the script copies into the app's private files dir instead.

### ANDROID-BOOKPLAYER-19 / -15 — FOREIGN KEY failures writing child rows for a vanished book

Both `playback_sessions.bookUuid` (-19, `StatisticsDao.insertSession`) and `chapters.bookUuid`
(-15, `LibraryDao.replaceChaptersForBook` from the play-time chapter extraction) reference
`library_items.uuid`. Both writers run asynchronously after a play/load, so the book can be gone by
the time they land: deleted by the user, or replaced by a sync pull (uuid churn). The failed insert
threw out of a coroutine with no handler and took the process down.

Reproduction is unit-level (the race is a timing window, not a UI path):
`LibraryDaoTest.replaceChaptersForBook_skipsWhenTheBookIsGone` (in-memory Room, real FK) and
`StatisticsManagerTest.testStartSession_bookNoLongerInLibrary_recordsNothing` /
`testDaoFailure_isLoggedNotThrown_andLaterEventsStillWork`.

Fix: both DAO writes check the parent row **inside the same transaction** and write nothing when it is
gone (`StatisticsDao.startSession` returns null, `replaceChaptersForBook` returns). Statistics
coroutines additionally run under a `CoroutineExceptionHandler` — bookkeeping must never take
playback down, whatever the DB throws (this also covers a full disk on the heartbeat write).

### ANDROID-BOOKPLAYER-23 — FOREIGN KEY failure adding a bookmark for a vanished book

The third `library_items` child writer, missed by the -19 / -15 fix: `bookmarks.bookUuid` references
`library_items.uuid`, and `LibraryDao.insertBookmark` wrote without checking the parent. The player
keeps its `LibraryItemEntity` in memory, so a sync pull that deletes or replaces the row (uuid churn)
leaves "Create bookmark" pointing at a uuid that no longer exists. The in-app delete path cannot
trigger it (`LibraryViewModel.deleteItem` stops playback first); the field event happened at book end,
with the post-book review dialog up.

`scripts/chaos/bookmark-vanished-book.sh` — imports the well-formed m4b fixture, opens it, makes a
baseline bookmark, deletes the row with the image's `sqlite3` through `run-as` (the sync pull, minus
the network), then taps "Create bookmark" again. Before the fix the process dies with
`SQLiteConstraintException: FOREIGN KEY constraint failed` at `LibraryDao_Impl.insertBookmark`; after
it, nothing is written and the player stays open. Unit-level: `LibraryDaoTest.insertBookmarkIfBookExists_*`
and `SyncingLibraryRepositoryTest.addBookmark_bookGone_writesNothingAndSchedulesNoSync`.

Fix: `LibraryDao.insertBookmarkIfBookExists` checks the parent row **inside the same transaction** and
returns null when it is gone; `LibraryRepository.addBookmark` is nullable, the syncing repository
schedules no SET_BOOKMARK task for a bookmark that was never written, and both callers
(`PlayerViewModel.addBookmark`, `PlaybackManager.createBookmarkAtCurrentPosition` → `BookmarkOutcome.Failed`)
treat null as "no bookmark" instead of confirming one.

### ANDROID-BOOKPLAYER-E / -F — "Broadcast already finished" on every launch with a widget placed

One bug under two fingerprints: `-E` throws in our `finally { pendingResult.finish() }`
(`AudioWidgetLargeProvider.goAsyncLaunch`), `-F` inside the framework's own `QueuedWork` runnable
that `finish()` defers to while a SharedPreferences `apply()` is pending — same `PendingResult`, same
second `sendFinished`. Every event (20/20, 3 users) is a vivo on Funtouch 13 (V2146, V2109); the
activity-shaped ones land 0.1–1.8 s after process start with nothing but lifecycle breadcrumbs, and
one user crash-looped 13 times in two minutes, cleared the app's data (fresh Sentry user id) and
crashed again. Nobody taps a widget 100 ms into a launch: the broadcast in flight was our own.
`PlaybackManager`'s first `combine` emission (`itemChanged=true`) made `WidgetPlaybackNotifier`
broadcast `APPWIDGET_UPDATE` at our own receiver whenever a widget was placed, so every process start
took a `goAsync()` result — which that ROM finishes on its own before we do. The APK's only
`PendingResult.finish()` callers are the receiver's two compiled `finally` paths (dexdump), so the
second finish is not app code. The "one dispatch reaches `goAsync()` twice" theory is wrong:
`super.onReceive` handles `APPWIDGET_*`, the `when` handles `ACTION_*`, disjoint — and a second
`goAsync()` returns null (an NPE), not this.

Not reproducible on a stock emulator (AOSP never finishes a `goAsync()` result behind the receiver's
back), so `scripts/chaos/widget-self-broadcast.sh` demonstrates the trigger instead: with a widget on
the home screen it cold-starts the app and counts, in `dumpsys activity broadcasts history`, the
`APPWIDGET_UPDATE` broadcasts the app sent to its own provider. Before the fix: 1 per launch. After:
0, and the launcher's `RemoteViews` still changed (the widget was rebuilt in-process). Unit-level:
`WidgetPlaybackNotifierTest` pins that a book change rebuilds the placed ids through the renderer and
sends no broadcast.

Fix: the rendering moved verbatim into `AudioWidgetLargeRenderer`; playback and theme changes go
through `WidgetPlaybackNotifier.rebuild`, which cancels a rebuild still in flight and calls `refresh`
directly — no receiver, no `PendingResult`. The receiver keeps `goAsync()` for what genuinely arrives from outside (the launcher's
`APPWIDGET_*`, the widget's tap PendingIntents) and its `finish()` now tolerates
`IllegalStateException`; that guard only reaches the direct finish (the deferred one throws on the
framework's thread), which is why the in-process path is the fix and the guard is the backstop.
Acceptance: both issues quiet on the first release carrying this.

### ANDROID-BOOKPLAYER-1A — "Session ID must be unique" creating the playback service

media3 keeps session ids in a process-wide registry and refuses a duplicate; the service used the
default `""` id. A session registered but never released in the same process — a `build()` that
failed after registering, an OEM retrying service creation without killing the process (both
reports are OPPO / ColorOS) — made every later service creation die at `MediaLibrarySession.Builder.build()`.
Not reproducible on a stock emulator (a failed `onCreate` kills the process there, which also clears
the registry). Fix: each instance takes a fresh `bookplayer-<n>` id (controllers connect through the
ComponentName, never the id), and `onDestroy` releases the session even if the player's release throws.
Smoke: start playback and check `adb shell dumpsys media_session | grep bookplayer-`.

### ANDROID-BOOKPLAYER-Q — media3 `IllegalStateException` in `MediaUtils.mergePlayerInfo`

"Invalid PlayerInfo update, old index: 0 (count=1), new index = 34". A bug in media3's controller, still on its main
branch in December 2026: the 1.11.0 bump didn't fix it. Upstream it's androidx/media#3239, whose report has another
cause (a controller that only listens), but whose November 2026 comment is this one, with the same workaround.

- After a load, the app's controller shows the files it sent (`playerInfo`) and keeps what the session last said aside
  (`pendingPlayerInfo`) until the session's next update.
- The session runs the commands and acknowledges them in one main-thread turn, and its update arrives in the next. A
  command in between finds none pending, so `dispatchRemoteSessionTask` replaces `pendingPlayerInfo` with those files.
- An update leaves the playlist out when the session has already sent it. The chapter's index is then checked against
  the files, and it throws. In a volume with more files than that index nothing throws, but the app reads that file's
  position until the playlist next changes.

A second load isn't needed: a reload and one volume change are enough, or a first load and two. The app sends those by
itself, since each write to `playback_settings` makes both volume collectors in `PlaybackManager.initialize` send the
volume again. So the fix isn't about loads: the app's controller no longer gets the playlist (`playerCommandsFor`
withholds `COMMAND_GET_TIMELINE`), and every update carries the entry it's about.

`AppControllerPlaylistTest` steps each case with media3's own session and controller. There's no chaos script: the
command has to land within a few main-thread messages of the load, which can't be timed from outside the app.

What the bump changed for us (1.7.1 → 1.11.0):
- `MediaNotification.Provider` gained a required `getNotificationChannelInfo()`; the Wear
  `OngoingMediaNotificationProvider` delegates it to the default provider.
- 1.10 stopped honouring device-volume commands from a `MediaController` for local playback — the
  Wear crown's path. Volume now goes through `AudioManager` (`DeviceVolume`, tested under Robolectric);
  ExoPlayer's `setDeviceVolumeControlEnabled` is gone with it.
- `MediaSession` getters now throw off the application looper (1.11); all our calls are on main.
- No notification for an idle player holding items (1.8) does not apply: every `setMediaItems` is
  followed by `prepare()`.

Smoke after the bump: phone playback, media notification, media-button seek/pause on the emulator;
**Wear crown volume + ongoing activity, and Android Auto, still need a manual pass** on real hardware.

### ANDROID-BOOKPLAYER-12 / -10 / -1D / -1G / -S / -V — device out of storage

Six groups, one condition. Two shapes: `SQLITE_IOERR_SHMSIZE` on `PRAGMA journal_mode` is the
database failing to *open* (SQLite can't size its WAL shared-memory file at zero bytes free — every
launch dies); `SQLiteFullException` / `ENOSPC` is a write failing while the app runs (a progress
tick, a settings save, a download). Storage most often fills *while* the app runs, so the guard has
two layers sharing one state, `StorageMonitor` (`:core`):

- **Measured**: free bytes on the app's data volume at launch, on resume, before any transfer of
  known size, and every 10 s while the state is short. Below 32 MB is *critical*.
- **Observed**: a write that failed for lack of space (recognised anywhere in the cause chain) flips
  the state to critical and stays sticky until a later measurement sees 64 MB free again.

What the state drives: `MainActivity` shows the storage screen instead of the app when critical at
launch (nothing touches the database); `MainScreen` shows a banner; the sync engine runs nothing
while critical and holds downloads while a transfer is known not to fit (`StoragePolicy`); downloads
and imports pre-flight their size against free space with a 64 MB reserve; **playback is refused, and
running playback is paused, while critical** — listening progress can't be saved, and losing the
user's place is not acceptable; a dialog explains. Every long-lived coroutine scope that writes
(`PlaybackManager`, the sync engine and host, statistics, settings, imports, Wear publishers,
widget, shortcuts) runs under `StorageMonitor.exceptionHandler`: a full-disk failure is recorded, any
other exception still crashes as before. The unused WorkManager dependency is gone — its auto-init
wrote to its own database at process start and was the first thing to die at zero bytes free.

Recipes (`scripts/chaos/fill-disk.sh`; note the root-vs-app free-space difference in its header):

```
# launch with no free space → storage screen, no exit; free space → "Check again" restarts the app
adb shell "run-as com.tortugapower.audiobookplayer sh -c 'rm -f databases/bookplayer.db-shm databases/bookplayer.db-wal'"
scripts/chaos/fill-disk.sh fill; <launch>; scripts/chaos/fill-disk.sh free
# free space runs out during playback → paused within one progress tick (≤10 s), dialog, media-key play refused;
# free space → banner clears within 10 s, play works again
<play a book>; scripts/chaos/fill-disk.sh fill; …; scripts/chaos/fill-disk.sh free
# an import that would leave less than the reserve is refused (stage the file, then leave ~70 MB app-visible)
scripts/chaos/fill-disk.sh fill 214000; <open the file>; scripts/chaos/fill-disk.sh free
```

Verified 2026-09-03 on `bp-lowend-31`: before, launch at zero bytes died (`SQLiteFullException` on
WorkManager's `WM.task-1`, then `SQLITE_IOERR_SHMSIZE` from the account flow); after, all three
recipes complete with no process exit. The recovery restart was also exercised under load ("Check
again" → `recreate()` → sync host start, with an import fired straight after): the host was created
200 ms after the tap and promoted at once. While gated, a handful of startup scopes still touch the
database once each and log `A write failed because storage is full` — that is the handler doing its
job, not a leak. Unit tests: `StorageMonitorTest` (classification of the
Sentry shapes, thresholds, hysteresis, the handler forwarding non-storage errors),
`StoragePolicyTest`. Not covered yet: writes launched from ViewModel scopes (rename, delete, bookmarks)
while the disk is full — the banner appears within one heartbeat, but a write racing it can still
throw; a repository-level guard is the follow-up.

### ANDROID-BOOKPLAYER-11 — Background ANR creating the LoudnessEnhancer

The main thread was parked in `LoudnessEnhancer.<init>` → `AudioFlinger::createEffect`, a synchronous
binder call into audioserver, called from ExoPlayer's `onAudioSessionIdChanged` listener (which runs on
the application looper). On a low-end Redmi (Android 14) that call stalled long enough for a Background
ANR. Fix: `LoudnessBooster` (`:core/service`) owns the effect on its own single-thread executor; the
service only posts attach / setEnabled / release commands, so a stalled audioserver stalls that thread
and nothing else. Commands apply in order (latest session wins, the boost setting is remembered across
re-attach, release drops later commands).

Not reproducible on the emulator — its audioserver never stalls. The contract is unit-tested instead
(`LoudnessBoosterTest`: a factory that blocks on a latch must not block `attach()`; ordering; failure;
release). Sanity check on a device or emulator: play, toggle *Volume boost* in settings a few times;
`adb shell dumpsys media.audio_flinger | grep -i loudness` shows the effect attached to the session.

### ANDROID-BOOKPLAYER-21 — foreground start refused on a resume without a user gesture

`ForegroundServiceStartNotAllowedException` from media3's own `startForegroundService(self)` when it
promotes `AudioPlayerService` after playback resumes in the background. Not an audio-focus story: a
phone call is a *transient* loss, which ExoPlayer models as suppression with `playWhenReady` still
true, so media3's engaged check stays true and the service stays foreground through the call. The
failure needs, in this order: a real pause; media3's user-engaged timeout (`DEFAULT_FOREGROUND_SERVICE_TIMEOUT_MS`,
10 minutes, also the maximum — `setForegroundServiceTimeoutMs` clamps), after which the next
notification update calls `stopForeground` and the OS resets the record's allowance
(`resetFgsRestrictionLocked`); a quiet UID — while the sync host is a foreground service, any
foreground start of ours is allowed (`code:PROC_STATE_FGS`), and the host idle-stops ~60 s after its
queues empty; and then a resume with no user gesture behind it. Android's own exemption list has no
entry for media; what a headset press gets is `MediaSessionService.tempAllowlistTargetPkgIfPossible`,
which allowlists the *target* of a key sent by *someone else* — never a package for a key it dispatched
itself. In BookPlayer the gesture-less resumes are the watch's remote play (`WearCommandListenerService.play`
→ `PlaybackManager.togglePlayPause()` from a Play-Services-bound listener) and, probably, Android Auto's
controller commands. On media3 1.7 (1.1.3) the artwork-loaded retry crashed; media3 1.11 (1.2.0)
catches both attempts and routes them to `MediaSessionService.Listener.onForegroundServiceStartNotAllowedException`,
which the app does not implement: playback runs in a plain background service with no notification.

`scripts/chaos/remote-resume-after-demotion.sh <mode>` on `bp-lowend-31` or `bp-api36` (dev build; same verdicts on API 31 and Android 16): the dev flavor
adds `DebugPlaybackReceiver` (`src/dev`, an `am broadcast` resume with no gesture) and the
`bookplayer_media_fgs_timeout_ms` global setting (`DebugKnobs`, read once in `AudioPlayerService.onCreate`)
to reach the demoted state in 15 s instead of 10 min; the script then waits until nothing of ours is
foreground and reads ActivityManager's verdict line. Measured: `direct` and `mediakey` (the app
dispatching the key itself) → `Disallowed (DENIED)`, audio playing, no foreground service, no
notification; `shellkey` (`input keyevent KEYCODE_MEDIA_PLAY`, the headset path) → `Allowed
(TEMP_ALLOWED_WHILE_IN_USE)`. Rig gotchas: `pm clear` between runs; until #125 the sync host was started on every
launch and its dataSync foreground service masked the refusal until it idle-stopped (the rig still waits
for a quiet UID, since playback itself enqueues sync work); `cmd media_session dispatch` is broken on the
API 31 image ("packageName may not be
empty"); `adb shell date '+%m-%d %H:%M:%S.000'` must be quoted for the device shell; a demoted service
record prints no `isForeground=` line at all. `bp-api36` needs 9.8 GB free for its userdata partition.

Fix (the Pocket Casts shape, deliberately not a workaround of the OS): `AudioPlayerService` sets media3's
`MediaSessionService.Listener`, and `ForegroundStartRefusals` counts the refusals since the last promotion
and reports the first of each streak as a handled Sentry event (`fgs.playback_continued`; later refusals are
`fgs` breadcrumbs), with a `wear`
breadcrumb naming the watch command kind so the report says where the resume came from. Playback is left
running: it is what the user asked for, and the next gesture restores the notification (`shellkey`
measures that path as allowed). `REPORTED BY APP: yes` in the rig's output is the acceptance.

Streak signal (fixed after 1.2.0): #124 ended a streak when `Service.getForegroundServiceType()` was
non-zero on the next notification update. That field keeps the LAST type after media3 demotes the service
(measured on API 31: `type=2` with ActivityManager's own record saying not foreground), so the streak reset
after every refusal and each refused attempt became its own Sentry event — media3 re-attempts the
promotion on every notification update while the app plays on in the background, eight events in ~90 s
on the rig. The signal is now ActivityManager's `RunningServiceInfo.foreground` for our own service
(`ForegroundStartRefusals.isForeground`). The rig prints the streak after its verdict
(`STREAK: occurrences=[1,2,3,…] events (occurrence 1): 1`, `STREAK_WATCH_S` to lengthen the watch); the
acceptance is one "occurrence 1" per streak. The rig's verdict alone (`REPORTED BY APP: yes`) had let the
bug through: it proved a refusal was reported, not that repeats were de-duplicated.

### ANDROID-BOOKPLAYER-1E — "Bad notification for startForeground"

One TECNO (Android 12) report on 1.1.2; the breadcrumbs show only rapid background/foreground cycling.
Android 12+ dropped the cause from this message and the stack has no app frames, so the report cannot
say which service was promoting. Both promotion sites now leave an `fgs` breadcrumb
(`TaskConcurrencyServiceHost` before `startForeground`, `AudioPlayerService.onUpdateNotification` when
`startInForegroundRequired`). Nothing to fix until it recurs with a breadcrumb attached.

### ANDROID-BOOKPLAYER-1P / -1R — tapping a link on a device with no browser

`scripts/chaos/no-browser.sh`

Disables Chrome (`pm disable-user`), the only `https` handler on a google_apis image, launches the app
and taps Settings → "View project on GitHub". Compose's platform `UriHandler` rethrows the
`ActivityNotFoundException` from `startActivity` as an `IllegalArgumentException("Can't open …")`, and
nine call sites (Tip Jar contributors, Settings links, Account terms/privacy, Hardcover) used it bare.

* Before: `FATAL EXCEPTION: main … IllegalArgumentException: Can't open https://github.com/TortugaPower/bookplayer-android`
  and the process is gone (`pidof` empty). Same shape as the Sentry report, from a different link.
* After: the process is alive and `NotificationService` logs a toast from the package ("No app on this
  device can open links."; toast windows are not in the accessibility dump, so logcat is the check).
  `BookPlayerTheme` installs `SafeUriHandler` as `LocalUriHandler`, so every
  call site is covered without changing any of them. Unit test: `SafeUriHandlerTest`.
* Verified 2026-09-11 on `bp-lowend-31` (Pixel 3a profile, API 31 — the report was a Pixel 3 on 12).
  Re-enable Chrome afterwards: `adb shell pm enable com.android.chrome`.

Follow-up (the raw `startActivity` sites outside the wrapper): the four cast/Bluetooth shortcuts in `PlayerSheets`
and `openStorageSettings` already catch and fall back; the share and debug-info launches go through
`Intent.createChooser`, which resolves to the system picker and cannot throw. The one unguarded call was the
single-mail-app support path — now `launchSupportEmail` (`logic/SupportInfo.kt`), which turns a composer that
disappeared between resolving and starting into the same clipboard fallback iOS shows when `canSendMail()` is
false; `LaunchSupportEmailTest` drives the real throw with Robolectric's `checkActivities(true)`.

### ANDROID-BOOKPLAYER-2F — the sync host read an engine a refused promotion never built

`scripts/chaos/sync-host-promotion-refused.sh` on `bp-api36` (API 35+: the dataSync time limit; `google_apis`, so
`adb root` works)

Shrinks the dataSync budget to 10 s (`device_config put activity_manager data_sync_fgs_timeout_duration 10000`),
opens the app and sends it home (the budget only burns while the app isn't on screen), starts the sync host from
the shell, waits for `FGS (dataSync) timed out`, then starts it again. Android refuses the promotion: "Time limit
already exhausted for foreground service type dataSync". In the field the second start is the app's own, allowed
from the background because playback holds a foreground service. That's why the crash also stopped audio.

* Before (1.2.0 – 1.3.0): `onCreate` caught the refusal and returned before building the engine, and `onDestroy`
  read the `lateinit` engine. FATAL `UninitializedPropertyAccessException` (Sentry titles it
  `CompletionHandlerException`, an R8 naming artifact); the process is gone. The rig prints
  `PROCESS: <pid> → gone` and one new app crash.
* After: the host builds nothing. The engine is built once per process, off the main thread (`SyncRuntime`), and
  the host only keeps the process alive. The refusal is logged, the host stops, and the process and its engine
  live on: `PROCESS: <pid> → <same pid>`, no new crash.
* The budget's 24 h bookkeeping survives until a reboot or an uninstall: reboot between runs.
* ANDROID-BOOKPLAYER-2E (a background ANR in the host's `onCreate` while building the network clients' TLS on the
  main thread) isn't reproducible on the emulator. It's gone with the same change, since nothing is built in the
  host or on the main thread. Unit tests: `SyncRuntimeTest` (one engine, built off the main thread, a failed build
  reported and retried), `TaskConcurrencyManagerLifecycleTest` (runs once, no worker before the start-up steps, a
  full disk waited out), `TaskConcurrencyServiceHostTest` (no lifecycle path reads an engine).

### Not yet scripted

| Issue | Planned recipe |
|---|---|
| -1H / -X sync-host promotion timeout | `bp-lowend-31`, 500-item library, cold start; or a debug flag blocking the main thread 12 s after launch. The host now promotes before opening the database (hardening, not a verified fix). Beware the false positive: freeing a multi-GB *written* fill file freezes the emulator's storage for minutes and any pending host start then "times out" — `fill-disk.sh` keeps a ballast for that reason. |

## Sentry conventions

* Resolve fixed issues **in the release** that ships the fix (`com.tortugapower.audiobookplayer@X.Y.Z+code`),
  never plain "resolved": builds stay in the field for months, and only "in release" ignores the
  stragglers while still reopening on a regression in the fixed build.
* The release labelled `1.0.0+14` is the public 1.1.0 build (its `versionName` was never bumped).
* `dev`-flavor builds do **not** report to Sentry unless `SENTRY_DEV_REPORTING=true` is in
  `local.properties`. Before that gate, emulator reproductions landed in the production issue list as
  fresh fingerprints (`environment:dev` on the 1.1.3+20 release) — the -1N / -1K / -1M / -1J issues
  were archived for that reason. When you do opt in, filter the issue list by `environment:prod`.
