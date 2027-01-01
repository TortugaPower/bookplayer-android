# BookPlayer (Android)

Open-source audiobook player. Native Android app, Kotlin + Jetpack Compose. Companion to the
iOS BookPlayer app and shares the same BookPlayer backend (sync, auth, subscriptions).

## Tech stack

- **Language / build:** Kotlin, Gradle (Kotlin DSL), KSP. JDK 17. `minSdk 28`, `targetSdk`/`compileSdk 35`.
- **UI:** Jetpack Compose + **Material3**, Navigation Compose, Coil (images), `konfetti` (effects).
- **Architecture:** MVVM. `ViewModel` + `StateFlow` for state; UI observes and renders.
- **DI:** **Manual** — `ViewModelProvider.Factory` per ViewModel (e.g. `LibraryViewModelFactory`),
  dependencies constructed in `BookPlayerApplication`. No Hilt/Dagger/Koin. Keep it this way unless
  a change is explicitly about introducing DI.
- **Persistence:** Room (`database/dao`, `database/entities`) compiled via KSP; DataStore Preferences for settings.
- **Networking:** Retrofit + Gson (`network/`), talking to the BookPlayer API.
- **Audio:** AndroidX **Media3** — `ExoPlayer` + `MediaSession` + Media3 UI. This is the core of the app.
- **Background work:** WorkManager.
- **Auth:** AndroidX Credentials API + Google ID (Sign in with Google). Media-server SSO (AudiobookShelf
  OpenID) runs its browser leg in a Chrome **Auth Tab** (`androidx.browser`) — see *Media-server connection flow*.
- **Monetization:** Google Play Billing + **RevenueCat** (`purchases`). `pro` is the full subscription;
  the `lite` tier gates streaming from Jellyfin / AudiobookShelf (`LitePaywallSheet`, `StreamAndSyncSheet`).
- **Observability:** Sentry.

## Project layout

Four Gradle modules: **`:core`** (a Compose-free, playback-capable Android library holding the sharable
layers), **`:app`** (the phone app), and **`:wear`** (the Wear OS app). Both `:app` and `:wear` depend
on `:core`. `:wear` boots its own `WearApp` Application that wires `:core` (Room + network + RevenueCat)
the same way the phone does; its UI is tier-gated (PRO → standalone, else → phone remote) with the
per-mode experiences and the phone→watch sign-in handoff still landing in later slices.
**`:browserdrop`** is the upload-only HTTP server behind Transfer from Computer, the Android port of
[SwiftBrowserDrop](https://github.com/TortugaPower/SwiftBrowserDrop): it depends on nothing of ours (only
coroutines), serves the same upload page as iOS, and the app owns the sheet and the import handoff.

```
core/                      # shared Android library — NO Compose, NO app types (Media3 IS allowed: playback lives here)
  src/main/java/com/tortugapower/audiobookplayer/
    database/dao|entities/ # Room (AppDatabase, DAOs, entities, Converters)
    network/               # Retrofit services / DTOs / NetworkClient / NetworkConstants; media servers:
                           #   services/ (Jellyfin + AudiobookShelf), ExternalService contracts (probe /
                           #   capabilities / QuickConnectCapable / SsoCapable), ConnectionError (:core-owned
                           #   strings), ClientIdentity, Pkce, OidcHttp (redirects-off, cookie-jar, no Sentry),
                           #   WebAuthenticator (the browser-leg interface the app implements)
    model/                 # shared data models (SyncModels, ...)
    repository/            # data access, single source of truth per domain
    logic/                 # shared domain/sync logic: SyncTaskFactory + sync processors + engine
                           #   (CoreProcessors, TaskConcurrencyManager/Service), the sync runtime (SyncRuntime,
                           #   SyncKeepAlive + the SyncKeepAliveService base, sync drains: SyncDrain/
                           #   SyncDrainScheduler/SyncDrainWorker; SyncRuntimeHost, the targets' Applications), PlayableItem/
                           #   PlayableItemBuilder/BoundTimeline, chapter extraction, settings,
                           #   SubscriptionManager, StatisticsManager, PlaybackSyncCoordinator (iface),
                           #   PlaybackManager + SleepTimerManager (the shared Media3 player orchestration,
                           #   a MediaController client — the target injects its session service),
                           #   media-server connection: ServerAddress, ConnectionRouting, ExternalServerSaver
                           #   + ExternalServerUpsert, JellyfinQuickConnect (poller), AbsOidcFlow (OIDC handshake),
                           #   MediaServerSessions (the only source of a saved server's token)
    service/               # abstract MediaPlaybackService (MediaLibraryService base: ExoPlayer build +
                           #   auth data source + BookTimelinePlayer + transport session callback) +
                           #   BookTimelinePlayer. Concrete registered services stay per-target.
    core/                  # CoreContext (app-context holder, set by the host at startup)
    datalayer/             # phone<->watch Wear Data Layer contract (WatchAuthPayload, WearDataLayer,
                           #   WatchAuthCodec — the pure, unit-tested reply codec shared by both sides)
  src/main/res/            # base + values-* for :core-OWNED strings only
app/                       # phone app — depends on :core
  src/main/java/com/tortugapower/audiobookplayer/
    ui/screens|components|theme/  # Compose screens, reusable Composables, Material3 theme
    ui/screens/settings/connection/  # the media-server connection flow (ConnectionFlowSheet + Address/
                           #   Method/Password/Headers screens, QuickConnectSheet, AuthTabWebAuthenticator)
    viewmodel/             # ViewModels + their Factories
    service/               # AudioPlayerService (subclasses :core MediaPlaybackService; adds Android Auto browse +
                           #   MediaBrowseTree)
    wear/                  # phone side of Wear: auth handoff (WearAuthListenerService) + remote-control
                           #   (WearRemotePublisher pushes state via DataClient; WearCommandListenerService
                           #   drives PlaybackManager from watch commands; WearStateBuilder/WearCommandMapper)
    widget/                # home-screen widget
    logic/                 # phone-only: the sync keep-alive service (TaskConcurrencyServiceHost) and
                           #   PhoneSyncEngine (the phone's processors for SyncRuntime),
                           #   ThemeManager, import, app-icon, tip/billing, support, passkey,
                           #   ShortcutHelper (pinned home-screen shortcuts; dynamic launcher shortcuts
                           #   live in MainActivity), PlaybackManagerSyncCoordinator (PlaybackManager/
                           #   SleepTimerManager moved to :core)
    model/                 # Media3 glue (Extensions.kt)
  src/main/res/            # values/ + 10 localized values-* dirs (ar, de, es, fr, hi, it, ja, ko, ru, zh-rCN)
wear/                      # Wear OS app — depends on :core; shares :app's applicationId (pairing), minSdk 30
  src/main/java/com/tortugapower/audiobookplayer/wear/
    WearApp.kt             # Application: wires :core (CoreContext/NetworkConstants/SubscriptionManager) and the
                           #   sync runtime (sync/: WearSyncEngine, WearSyncPolicy, WearSyncServiceHost)
    auth/                  # WearAuthClient: requests the sign-in handoff from the phone (Data Layer)
    data/                  # remote-control transport: RemoteContextRepository (observe phone state via
                           #   DataClient), WearRemoteClient (send commands), shared WearableExt helpers
    presentation/          # Wear Compose UI (MainActivity, WatchMode gate, WearRootViewModel; RemoteViewModel
                           #   + RemoteNavHost: RemoteList/NowPlaying/PlaybackControls/ChapterList screens)
browserdrop/               # standalone library (no :core/:app deps), package com.tortugapower.browserdrop
  src/main/java/.../browserdrop/  # BrowserDropServer (public API, session lifecycle) + Types; Connections.kt
                           #   (Listener + per-request Connection: routing, upload streaming, refusals);
                           #   internal/ = HTTP parsing, path/request rules, Staging, addresses, Platform
                           #   (the Android seam: assets, free space, ConnectivityManager; faked in JVM tests)
  src/main/assets/browserdrop/page/  # SwiftBrowserDrop's upload page, copied unchanged by
                           #   scripts/sync-browserdrop-page.sh <ref> (browserdrop/PAGE_SOURCE records the commit)
```

## Module conventions (`:core` / `:app`)

- **`:core` never references `:app`.** No Compose, `ui`/`widget`, `BookPlayerApplication`, or the
  app's `BuildConfig`/`R`. **Media3 IS allowed in `:core`** — `PlaybackManager` (the shared player
  orchestration, a `MediaController` client) lives here so phone + Wear reuse one codebase. `:core` also
  holds an **abstract `MediaPlaybackService`** (a `MediaLibraryService` base that builds the ExoPlayer +
  auth data source + `BookTimelinePlayer` + LoudnessEnhancer + the transport-only session callback) so
  both targets reuse one player-construction codebase. Only the **concrete, manifest-registered** service
  (phone: `AudioPlayerService` adds the Auto browse tree + notification `PendingIntent`; Wear: its own)
  stays **per-target** in `:app`/`:wear`, as does the foreground sync `Service` (a `:core` `SyncKeepAliveService`
  subclass with the target's notification) and the widget. The target
  injects its session-service `ComponentName` + hooks into `PlaybackManager.initialize`.
- **Config/Context crossing the boundary is injected, not read.** Flavored `BuildConfig` values
  (`BASE_URL`, `GOOGLE_CLIENT_ID`, `REVENUECAT_API_KEY`) are passed into `:core` at startup
  (`NetworkConstants.configure(...)`, `SubscriptionManager.initialize(..., apiKey)`); the app Context via
  `CoreContext.init(this)` in `Application.onCreate`. Never read `BuildConfig`/`R`/`BookPlayerApplication`
  from inside `:core`.
- **What `:core` needs from the target's player, it defines as an interface** and the target injects
  (e.g. `PlaybackSyncCoordinator`, implemented by `:app`'s `PlaybackManagerSyncCoordinator`).
- **`api` vs `implementation`:** a dependency whose types appear in `:core`'s **public API** is `api(...)`
  (Room, RevenueCat); otherwise `implementation(...)`. A module that uses a dependency **directly**
  declares it itself rather than relying on transitive exposure.
- **Moves preserve Kotlin package names** (zero import churn). Note Kotlin can't smart-cast a `var`
  property across module boundaries — capture to a local `val` first.
- **Each module has its own `.gitignore`** (`/build`). A `:core`-owned string keeps its base **and all**
  `values-*` translations in `:core`.
- **Tests live in the owning module.** `:core` Room/SQL tests run under Robolectric.

## Build / flavors / secrets

- **Flavors (`env` dimension):** `dev` (defaults `BASE_URL` to emulator loopback `http://10.0.2.2:5003`,
  so `devDebug` builds and unit tests run with **no secrets**) and `prod`.
- **Secrets** (`GOOGLE_CLIENT_ID`, `SENTRY_DSN`, `REVENUECAT_API_KEY`, `*_BASE_URL`) are read from a
  gitignored `local.properties` or env vars into `BuildConfig` — **never hardcode them in source**.
- **Sentry reporting** is on for `prod` builds only; a `dev` build reports only with
  `SENTRY_DEV_REPORTING=true` in `local.properties` (keeps emulator reproductions out of the issue list).
- **Release signing** comes from a gitignored `keystore.properties`; absent it, release builds unsigned.
- **Release R8 config** (`app`/`wear` `proguard-rules.pro` + `gradle.properties`): full mode, optimized
  resource shrinking and `-repackageclasses`. Anything another process resolves **by class name**
  (manifest components, Room `_Impl`, the Wear ongoing-activity surface) needs a keep rule AND an
  entry in `scripts/audit-mapping.sh`, which fails CI when such a class is renamed or moved.
- **CI** (`.github/workflows/ci.yml`): `assembleDevDebug`, `testDevDebugUnitTest`, `lintDevDebug`, then an
  unsigned minified `assembleProdRelease` (app + wear) and the mapping audit, on JDK 17. It also runs the
  release scripts' unit tests (`node --test scripts/play-release.test.mjs scripts/play-rollout.test.mjs`, and
  `python3 -I -B -m unittest discover -s` over `scripts/release-check` and `scripts/sentry-commits`). The Android
  builds Robolectric downloads while the tests run are cached there, and `release.yml` restores them.
- **Release check** (`scripts/release-check/release_check.py`): the release skill runs it on the Mac before
  anything is committed or pushed; never CI. It builds HEAD's prodRelease phone and watch apps the way Play
  delivers them (R8, bundletool's universal APK; debug-signed; no Sentry mapping upload) and checks their 64-bit
  native libraries for 16 KB pages and the mapping audit. Then, on emulators it creates and wipes
  (`bp-release-check-*`, ports 5600+), it runs fresh launch, import, playback and upgrade on the phone at minSdk
  and at targetSdk (16 KB pages), and fresh launch and upgrade on the watch at both. A crash fails at once; any
  other failure gets one retry on a wiped emulator. The upgrade starts from the previous release's tag, built once
  and cached in `~/Library/Caches/BookPlayerReleaseCheckAndroid`. It drives the UI by its English labels (`Library`,
  `Accept`, `Import Complete`, `Chapters`, a row's "N% completed"): renaming one means updating the script.
- **Release** (`.github/workflows/release.yml`, on a `release-*` branch): tests and lint, the signed prod
  bundles, then `scripts/play-release.mjs` submits phone (`production`) and watch (`wear:production`) in ONE
  Play edit as a **1% staged rollout**, each with its notes from `distribution/whatsnew/{phone,wear}/whatsnew-en-US`
  (written by the release skill; at most 500 characters, checked before the build). Both tracks are read back
  and the edit validated before committing (any difference = nothing submitted), and read back again after.
  Managed publishing is off, so Google's approval publishes it to 1%; raising the rollout is separate. A
  rollout still in progress on a track is replaced by the new release. A newer run cancels one that is still
  building, never one that is submitting (its submit waits instead). The Play key is a secret of the
  `play-release` environment (`release-*` branches only), read by the submit job alone. The CI service
  account needs Play's "Release to production, exclude devices, and use Play App Signing" permission.
- **Rollout** (`scripts/play-rollout.mjs`): `status`, `step --expect <fraction> --expect-codes <phone>,<watch>` and
  `halt` move the staged rollout along 1 → 2 → 5 → 10 → 25 → 50 → 100%, phone and watch together. `step` moves only
  the build it was told about, at `--expect`, so a change in Play Console, a release submitted meanwhile or a second
  run never moves the wrong build or skips a rung; at 100% the release completes. Unknown arguments are refused. No
  resume: a person resumes a halted rollout in Play Console. A daily claude.ai routine (environment
  `bookplayer-play-rollout`) runs it after judging the new version in Sentry.

## Conventions

- **Prefer native Android / Compose / Material3 APIs** over hand-rolled implementations.
- ViewModels expose immutable `StateFlow`; never leak `MutableStateFlow` or hold `Context`/`View`/`Activity`.
- Run IO (network, DB, disk) off the main thread (`Dispatchers.IO`), launched from `viewModelScope` —
  never `GlobalScope`.
- **Localization:** all user-facing text goes through `stringResource` / `strings.xml`. Adding a new
  string means adding the `values/strings.xml` key; the localized `values-*` files are translated separately.
- **Accessibility is a first-class concern** (this is an audiobook app with many low-vision users):
  every interactive / icon-only control needs a meaningful `contentDescription` (or `semantics {}`),
  sourced from `stringResource`, **not** a hardcoded English literal. Decorative-only icons use
  `contentDescription = null` deliberately.
- Media3 `ExoPlayer` / `MediaSession` must be released on the appropriate lifecycle; the playback
  service must be started/stopped correctly to avoid leaks and stuck foreground notifications.
- **The app's own `MediaController` sees the current entry, never the playlist**: `playerCommandsFor` withholds
  `COMMAND_GET_TIMELINE` from it, since media3 can leave it on a playlist that isn't the session's
  (ANDROID-BOOKPLAYER-Q, `docs/crash-repro.md`). `PlaybackManager.player` answers one item at index 0: read chapters and
  files from `currentPlayable`, and seek by whole-book position. Other controllers (Android Auto) keep the playlist.
- **`PlaybackManager`'s load and play state is two values**, as iOS's `ItemLoad` and `PlayIntent`: the `Stage` of the load of the
  book shown, and `playIntent`, who asked to play while the player isn't told yet. A new fact goes into one of them, never
  into a flag beside them. Media3 keeps the rest (buffering, ready, playWhenReady).
- **While a book is looked for (`Stage.Finding`), the player still holds the one before.** `currentItem` is the book shown,
  `currentPlayable` the one in the player. `playIntent` is read when the load ends, and a pause from anywhere forgets it.
  Every play and pause of the session goes through `PlaybackManager.onSessionPlayWhenReady` (`BookTimelinePlayer`), and the
  app's own through `play`/`pause`: never call them on `player` directly. Tests: `Load*Test`, `LaunchLoadTest`
  (`BookLoadRig`), each class in a sandbox of its own.
- **A play first asks the server where the book was last played** (`PlaybackManager.newerPlay`, iOS's play-time check): every
  play the user asks for, from any surface, and autoplay into the next book. It waits 2 s at most, moves only to a strictly
  newer play, and writes nothing: the play that follows saves the place. A load nobody waits for doesn't ask.
- **Only a play dates a book.** The server keeps the place with the newest play date, so `PlaybackManager.updateProgress`
  saves a book that isn't playing only as it pauses, ends or is sought. `isNewerPlay` is the one rule for whether another
  device's play is newer: by date, never by how far it got.
- New repository / `logic` behavior should come with a unit test.
- **A path or file name in a query is compared as text, never with `LIKE`** (`IN_PATH`, `HAS_FILE_NAME` in `LibraryDao`):
  `_` and `%` in a name are wildcards there, and deleting "My_Books" deleted the files of "My Books".
- **A folder's or volume's name has one rule, `ContainerName`**, for every dialog that makes one. The name is also its
  directory's: no slash, 255 bytes, and free among the items at that path (volumes and books too: two volumes at one
  path share their books, and deleting one deleted both). Any other character goes, as on iOS. The field keeps what is
  typed; `ContainerName.of` makes the name from it.
- **A volume (BOUND) keeps its own position, progress and finished flag**, saved on its row, as on iOS; playing it
  leaves its files as they were. A roll-up (`LibraryContentsSync.recomputeFolder`) takes only its length from them, and
  the file count when it has no author. Rolled up like a folder, a new phone put it back to 0, and the next play sent
  that to every device. So whatever makes a volume sets where it starts and sends it (`combineToVolume`,
  `convertFoldersToVolumes`), and whatever marks progress acts on the volume's row (`getPlayableItems`);
  `getDescendantBooks` is for files (offload).
- **No library listing deletes before this device's first sync** (iOS `syncLibraryContents`, phone only).
  A listing removes the local items it lacks, and a device can hold items the server never got (imported
  while signed out or lapsed). So `FirstSyncCoordinator` runs on a root refresh, and right after a sign-in,
  once the sync lane is empty (parked tasks count):
  - the `MissingItemsPass` sends every uuid to `POST /v1/library/status`;
  - it registers the `unknown` items like an import, parents first, after matching them by path
    (`/v1/library/uuids`, batched by count and body size);
  - for PRO, it queues `upload_file` for the `unsynced` books with a file here;
  - it lists the root without deleting, and only then marks the first sync done (`SyncStateStore`, a
    backup-excluded DataStore file).
  - Until then folder levels don't fetch, and a queued deleting fetch doesn't delete
    (`FetchContentsProcessor.canDeleteListings`). Every `createFetchContentsTask` call states `canDelete`.
  - Sign-out ends its session (`signOut`): a pass still running can't queue into, or mark, the next
    account's library. The watch only mirrors the cloud and has none of this.
  - The same pass runs again weekly, and right after the account gains PRO (`noteProAccess` owes one:
    it uploads the files LITE never sent), after a root refresh, once the sync lane is empty.
  - The engine reports the sync lane emptying (`onSyncLaneDrained`): a first sync waiting for it, or a
    due pass, starts then.
  - The old path-based catch-up (`sync_identifiers`, `GET /v1/library/keys`) is retired; leftover tasks
    are dropped by `SyncTaskRetirement`.
- **A listing removes only items the server has confirmed** (`LibraryItemEntity.serverKnown`): one it never had
  (imported while signed out, restored from the cloud-deleted screen, or imported while the listing was on its
  way) isn't missing from it, just not there yet. The flag is set by a listing's upsert, a registration the server
  took (`MetadataUploadProcessor`), the missing-items pass's `/status` answer (it also unflags what `/status`
  calls unknown) and `/uuids` matches; phone sign-out clears it. The watch ignores it
  (`FetchContentsProcessor(keepsUnconfirmed = false)`): it never creates items, so every row came from a listing.
- **Tier changes come from RevenueCat readings, not the stored tier** (iOS `updateSyncEnabled`).
  `SubscriptionManager` hands each reading to `AccountTierSync`, which classifies it against the last one
  (`TierTransitions`) and applies it in order: it stores the tier (`AccountRepository.updateTier`, one column,
  so a sign-out meanwhile isn't undone), then:
  - a lapse mid-session (PRO/LITE → FREE/PLUS) ends the first sync's session and **wipes** the server lanes
    (`SyncQueueReset.wipeForLapse`: the sync, upload and preferences lanes plus artwork uploads);
  - a lapse in the first reading (launch: RevenueCat's cache; or right after a sign-in) happened while the app
    was closed: the queue is **held** for the return, and only the first-sync flag resets. RevenueCat's cache
    still reads an expired entitlement as active for 3 days after its fetch, so most expiries while closed
    arrive as the launch fetch's lapse and wipe, as on iOS;
  - PRO → LITE drops the file uploads, parked ones too (`dropUploads`); LITE in a first reading does too, and so
    does a return as LITE (from a lapse held at launch);
  - a return wakes the engine for the held work.
  - Each wipe first stops the lanes' workers (`TaskConcurrencyManager.cancelLanes`, via `SyncEngine.current`):
    deleting a task doesn't stop the worker running it. Sign-out does the same for every lane
    (`SyncQueueReset.clearAll`), on the phone and the watch.
  - A sign-in or sign-out starts a new epoch: RevenueCat answers to calls made before it are dropped.
  - Deleting the account doesn't stop a store from charging, so the dialog before it warns whoever has a subscription that
    renews (`SubscriptionManager.renews`) and still lets them delete, as on iOS (decided 2026-12-31).
  - The engine and the first sync wait for this launch's reading
    (`SubscriptionManager.awaitTierReady`), so they never act on last session's tier.
- **One sync engine per process** (`SyncRuntime` in `:core`, iOS's model). It's built at every process start, off
  the main thread (building the network clients sets up TLS: ANDROID-BOOKPLAYER-2E), and runs for the life of the
  process. It's never fatal: a failure building it, or in its own work once running (start-up steps, queue watcher,
  scans; not a task's failure), is reported once per process (`onFailed` → Sentry), the engine retires, and the next
  app open builds a new one (not every new task: a failure that happens every time would loop).
  Never build a `TaskConcurrencyManager` anywhere else: its start resets the tasks a killed process left RUNNING,
  so a second engine would run them twice, and `SyncEngine.current` (lapse and sign-out wipes) would only stop one.
  - An engine runs once: started, then stopped for good (a start after a stop does nothing). No worker starts before
    its start-up steps (the reset, lane moves, retirement) have run: every worker start waits on them. A write that
    fails on a full disk is recorded and the step runs again once space is back, so the engine never silently
    stops; space coming back also rescans the lanes a full disk held.
  - The dataSync service (`SyncKeepAliveService`: the phone's `TaskConcurrencyServiceHost`, the watch's
    `WearSyncServiceHost`) only keeps the process alive, and only for a transfer in
    the background (`SyncKeepAlivePolicy`): an `upload` or `file` lane working (not waiting out a backoff), the app
    off screen, and playback not in the foreground (`PlaybackForeground`: media3's `startInForegroundRequired`, so it
    covers the paused window). Anything else (the sync lane, media-server progress pushes) never starts it, so
    background listening doesn't spend the 6 h/day dataSync budget. It holds no engine, so a refused, timed-out or
    stopped service leaves the engine running (ANDROID-BOOKPLAYER-2F was the service reading an engine a refused
    promotion never built). It stops itself once nothing has needed it for a minute. Its notification has its own id
    (`SyncServiceNotification.ID`, the watch's sync service too): media3's playback notification is 1001, and with one
    id they were one notification, so the service stopping removed a paused book's notification. On Android 13+ the
    notice needs the notification permission: the phone asks once, the first time a transfer runs with the app on
    screen (`NotificationPermissionPrompt`); without it the service runs with its notice hidden.
  - Android allows that start from the background only at a few moments, so `SyncKeepAlive` starts it as the app
    leaves the screen, and as playback leaves the foreground: `PlaybackForeground.onLeaving` runs before media3
    demotes, while the app still holds a foreground service. A refused start, or a service Android ends when its
    budget runs out (`SyncKeepAliveService.onUnavailable`), hands its transfers to drains until the app is next
    opened (which resets the budget).
  - **Sync drains** (`SyncDrain`, `SyncDrainWorker`: WorkManager) take everything else once nothing keeps the process
    alive (no app on screen, no playback in the foreground, no service): the sync lane, media-server pushes, lanes
    waiting out a backoff (the in-process wait stops while the device sleeps), book uploads held for Wi-Fi, and
    transfers the service can't carry. `SyncKeepAlive` schedules them (`SyncDrainScheduler`) from the stored queue
    (`TaskConcurrencyManager.nextDrain`, by the lanes' own pick rules, plus the tasks this engine's workers run now;
    what the process knew of its lanes dies with it): two unique works, one on any network, one that waits for an
    unmetered network for held uploads, each due now or at the earliest retry. A drain has the lanes pick again by the
    wall clock (`rescan`: a live process's waits stop while the device sleeps), runs the engine until no lane works or
    is due, then the next is scheduled; Android ends a job after 10 minutes and WorkManager runs it again (downloads
    resume, uploads continue from S3's parts). Never while something else keeps the process alive, and the service
    isn't started while one runs: Android 16 counts a job started while the app is visible, or running beside a
    foreground service, against the app's job quota.
  - WorkManager starts on demand (each Application is its `Configuration.Provider`; each manifest removes its
    start-up initializer, which wrote its database at every process start and was the first thing to die on a full
    disk). Its database failing to open is reported (`setInitializationExceptionHandler`), and nothing schedules a
    drain while storage is critical. Its consumer rules keep the worker's name, which it stores across app updates;
    `scripts/audit-mapping.sh` pins it in both apps.
  - What the old start/stop cycle covered is explicit: the runtime's `SyncNetworkWatch` rescans on network
    changes and cuts backoffs short on a new validated network; the engine rescans on storage recovery; the
    cellular-upload setting calls `requestWorkerScan()`. It follows the app's default network (`SyncNetworkCallback`)
    and, on Android 12+, the physical one (`PhysicalNetworkCallback`): behind an always-on VPN the default network is
    the VPN, which never changes when the connection under it drops and comes back. Android 9-11 have no public way to
    follow that one, so there a VPN still hides it.
  - The watch runs the same runtime (`WearApp`, `WearSyncEngine`: the watch's processors), but builds its engine only
    when there's sync (`WearSyncPolicy`): a PRO account (any other plays the phone's library), with the app on screen
    or tasks queued; a drain starts it itself. Tiles and complications start the watch's process often. Its keep-alive
    carries downloads (the watch uploads nothing). `:wear` has no Sentry: runtime and WorkManager failures are logged.
- **Downloads resume where they stopped** (`DownloadResume`; iOS needs none, its background URLSession keeps
  going). A download writes `Downloading/<task row id>.part`, and before the first byte saves the server's validator
  in its task's payload (`saveDownloadValidator`, as an upload keeps its `MultipartUploadState`): the strong ETag
  (S3), else the Last-Modified date (Jellyfin sends no ETag; Audiobookshelf's is weak, which `If-Range` can't use).
  A retry asks for the rest `If-Range` it; S3 honors that, though its docs don't say so. Only a 206 from the part's
  end with the same validator is joined to the part: anything else starts over from byte 0, so the worst case is a
  second download, never a book joined from two files. The part stays for a dropped connection, a stopped run or
  no room yet; any other way out deletes it. A task removed without running (a cancel while it waits, a sign-out)
  leaves its part, so `DownloadParts.sweep` drops the parts no task owns on every download run, at every engine
  start, after a cancel and after a sign-out. A cloud link is
  signed again on every attempt (`BookUrlRefresh`): a retry can come long after the queued one expired.
- **Synced preferences follow iOS's `PreferencesSyncService`**: the library's sort rules, layout and display toggles
  (`PreferenceFamily`), as key → JSON object on `/v1/user/preferences`. The account's media servers too (below,
  *The account's devices share*…).
  - Every local change is recorded with its time (`PreferenceChanges`, iOS's `userPreferences.dirty`), whatever the
    tier. An upload the server took clears the change it carried, not a later one.
  - A conflict goes to the newer change: a pull replaces a local change only when the entry's `updated_at` is later,
    and then drops its queued upload. Each pull ends by uploading the changes the server still lacks (made while
    FREE, or wiped by a lapse).
  - Sign-out freezes each rule-sorted level's visible order into its ranks (iOS `freezeAutomaticSortsBeforeWipe`),
    then clears the values and the changes.
  - A deleted entry reaches no other device: a pull applies what's there, and a missing one could as well be not sent
    yet. A family whose entries can go away sends that as a value (`{"removed": true}`).
  - The engine waits for the account's token (`NetworkClient.awaitTokenLoaded`) before its first request: the
    target sets it from Room after launch, and a request without it gets 400 "the user is invalid".
- **Covers ride the sync lane** (iOS): `upload_artwork` queues behind its item's registration, so the server
  never gets a cover for an item it doesn't hold yet (`item_not_found`). The engine moves an older build's
  file-lane covers there at start. Only book files wait for Wi-Fi (`UploadDataPolicy`): a cover held in the
  sync lane would hold back every listing.
- **Transfer from Computer** (iOS `TransferViewModel`/`TransferView`): the library menu opens `TransferSheet`
  (the import sheet's shell, `ImportConfirmationSheet`, which `ImportSheet` uses too, as iOS shares
  `ImportConfirmationView`). Each opening is one `TransferSession` with its own `:browserdrop` server, kept across a
  configuration change by one `TransferViewModel` (fixed key), which lets the ended one go. The server pauses when the app goes to the background (`ProcessLifecycleOwner`) and resumes on the
  same port. Done calls `ImportManager.importReceived`: the session's folder imports without the import sheet
  (folders become folder items, archives expand; as on iOS, a book already here imports as a copy, `name-1`,
  and an offloaded one gets its file back), then the placement prompt. Imports run one at a time
  (`importLock`). The server's calls run in a scope that outlives the ViewModel, so Done/Cancel still close its
  sockets. It serves only connections on an address the sheet shows (or loopback), never cellular or a global
  IPv6 address. Staging is moved aside in `Application.onCreate` and deleted in the background. The page's text is `transfer_*web*` strings (iOS keys; `%d` → `{count}`).
- **Media-server connection flow** (Jellyfin / AudiobookShelf; mirrors iOS, so check the iOS `develop`
  branch before changing behavior): one `ConnectionFlowSheet` (own `NavHost`) serves both Add Server and
  re-auth. Address → Connect **probes** the server (`ExternalService.probe` → `ServerCapabilities`) →
  `ConnectionRouting.decide` picks the method screen (password + Quick Connect / SSO) or the password
  screen, or blocks (SSO-only over http = `InsecureTransport`; SSO-only with no capable browser =
  `SsoUnavailableOnDevice`). Every sign-in path persists through `ExternalServerSaver` (upsert keyed on
  canonical URL + `userId`, falling back to username). Connection errors are `ConnectionError`s with
  `:core`-owned strings; never surface a server's HTML/JSON body verbatim.
  - **SSO is a hard requirement on Chrome's Auth Tab** (`CustomTabsClient.isAuthTabSupported`, any
    Custom Tabs provider that declares it — Chrome 137+ today). No fallback: without a capable
    provider the SSO button is not offered. **Never register the `audiobookshelf://` scheme in the
    manifest** — the Auth Tab returns the callback as an activity result, so nothing else on the
    device (the official ABS app included) can claim it.
  - The OIDC hop order matters: the app fetches `/auth/openid` itself (redirects off, keeping
    `connect.sid`), only the IdP URL goes to the browser, and the exchange runs on the same client.
    Never log the authorization code, the PKCE verifier, or a token. Device testing recipe:
    `docs/media-servers-testing.md`.
  - **A Jellyfin server's addresses share one sign-in** (iOS too). Jellyfin ends a user's sign-in when they sign in again
    from the same device, so a password at a second address would end the first one's, and a token works at every address.
    So Connect looks for this phone's sign-ins to the same server (`stableId`) and asks the new address whose each token is
    (`SharedSignInCapable`, `Users/Me`), since a copied server has the same id. The new address's own headers go along,
    never the other one's.
    - When the person is known (a saved row to sign in to again, one of the account's servers), theirs is saved right away,
      without a password, and nobody else's is offered. At a typed address the method screen offers `Continue as …` first.
    - A password sign-in is never written into the other rows: it was tried, and breaks a copied server's. A row takes
      another's token only once its own was refused with a 401 and the other one worked (`MediaServerSessions`), and goes on
      without asking. If that one is refused too, the session is over and the row keeps its own: away from home the 401 can
      be another device's. Never after a 403: that's not about the token.
    - Removing an address ends the session only when no other saved server has its token (`SyncedMediaServers.drop`).
    - A missing `stableId` (a row signed in to before 1.1.3) is filled in as the library opens.
    - AudiobookShelf keeps a session per row: its refresh token works once.
  - **A Jellyfin book plays from whichever of its server's addresses answers.** Its rows are the first saved one with its
    server's id, then that server's others signed in to as the same user (`ExternalServiceUtils.otherAddresses`), never
    another user's: the book would be saved on their account.
    - With one row nothing is asked. With more, a lookup asks them all at once which server they are
      (`MediaServerStreams.answering`: `System/Info/Public`, without the token, since on another network 192.168.1.10 is
      somebody else's device), once per lookup and not per book. The first with the right id is used, with its row's headers
      and token. When none answers it's the first row's URL, so what fails, falls back and is said is what one row's would.
    - A progress push goes only to an address that answered with the id, in turn until one takes it, and stays queued when
      none does: another device there can say 200 to anything.
    - A queued download asks again on every attempt, so one queued at home goes on outside.
    - A book that's playing stays on its address. Play after its stream failed loads it again, which looks the address up
      (`JellyfinAddressesTest`).
  - **A saved server's token comes from `MediaServerSessions` only, as the request is sent** (iOS
    `AudiobookShelfSessions`). An ABS sign-in is a session since 2.26.0, and nothing else from 3.0.0 (which removed the
    legacy token that never expired): an access token of an hour (`token`) and a refresh token of 30 days, single use
    (`refreshToken`), both in the server's row. Jellyfin and an older ABS have no refresh token, and their token goes out
    as it is. On 2.26.0 to 2.x, which answer both kinds, the session's is kept: it goes on when the server moves to 3.0.0.
    - Nothing carries a token or ready-made headers ahead of time. Requests carry the saved server's id:
      `sessions.send(id) { server -> … }`, or an OkHttp request tagged `SavedServer(id)` on a client built with
      `authorizeSavedServers()` (downloads, covers, the image loader). A stream's URL names its server
      (`serverFor`; with two users signed in to at one Jellyfin address, the one its books are looked up for), asked each
      time the player opens a request (`MediaServerDataSource`); a cloud link goes out bare.
    - `send` renews a token with under 5 minutes left first, one refresh per server at a time, in a scope of its own (the
      server has already replaced the pair when a caller gives up). A request answered 401 gets another token and is sent
      once more, once.
    - Only a 401 from the refresh, or a refused token with no session (nor, for Jellyfin, another address's token to try),
      is `SessionExpiredException`: ask to sign in. A refresh that couldn't be done is an `IOException`: the session is
      kept, a lookup counts as unreachable, a push or a download retries.
    - Edit a saved server with `ExternalServerRepository.updateServer(id) { … }`, never by saving back a copy read
      earlier: its token may have been renewed since. Only a sign-in replaces the row.
    - `/auth/refresh` and `/logout` keep and send no cookies: ABS also sets the refresh token as one, per host, and
      `/logout` ends the cookie's session before the header's.
    - Sessions nothing used for a day are renewed when the app is opened (`renewUnused`), or a server that's only saved
      would ask for the password after 30 days (7 before 2.31.0).
    - A book whose session is over plays its cloud copy if that really loads: the cloud signs a URL even for a streamed
      book it has no file of. If the book fails, the alert's Sign In opens that server's sign-in, which checks the saved
      address by itself and lands on the password, then plays the book (`PlaybackManager.expiredStream`). Library
      browsing's Sign In does the same.
    - A server that's away is asked again until the loaded audio runs out (50 s to a few minutes); a refusal is final
      (`StreamRetryPolicy`). The player never reloads a book by itself: Play on a book that failed does, as on iOS.
  - **The account's devices share where their servers are, never their sign-ins** (`SyncedMediaServers`, a contract shared
    with iOS): one synced preference per address and username, `media_server:<hash>` → `{"type", "name", "named", "url",
    "username", "stableId", "headers"}`, on the preferences store on purpose, since our server never talks to a media server.
    - **Each address is a server of its own on the list** (decided 2026-12-30), also when two lead to the same one: at home
      and outside, or before and after a move. Adding one lists it on every device, removing it takes it off every device,
      and neither says anything of the other address, so no order of the two leaves a device behind. Keying the entries by
      the server's or the user's id was tried and dropped: adding the new address then undid the removal of the old one. The
      key is the SHA-256 (hex), all lowercase, of `<type>|<canonical address>|<username, trimmed>`, pinned by a test on each
      platform.
    - `stableId` is Jellyfin's id of the server, which its books carry (`serverToConnect`). It's no part of the key.
    - Never a password, a token or a custom header's value, which is often a proxy's password: only its name goes, and
      the sign-in asks for the value on each device. An address with a password inside isn't shared at all, and a removal's
      mark says nothing about it.
    - Media Servers lists the ones not signed in to here with Sign In, which opens the re-auth flow with an unsaved
      server (id 0). A row shows its address only when another one reads the same, as a Jellyfin server's two addresses
      do, and so does the question before a removal. It says the server's books stop playing only when no other row of the
      same server and user is left (`ExternalServerViewModel.removalMessage`).
    - **Removing a server removes it from every device**, sign-in included (Log out is the same): its entry becomes
      `{"removed": true}`, and after each pull a device signs out of the servers whose entry says so (`afterPull`: a pull
      stores its entries one by one, so nothing acts on them before it's done). Without a subscription, only that row goes.
      So it does when the address is here twice: a server set up again knows its users by new ids, so signing in again leaves
      the old sign-in beside the new one.
    - Only a removal takes an address off the list. A sign-in that moves a row to another address (typed over the old one
      after its session expired) adds that one, and the old one stays listed with Sign In: another device may still use it.
    - **A server renamed on one device is renamed on all.** A rename marks the entry (`"named": true`), and a row takes a
      marked name after a pull and as it's signed in to (`takeName`). An unmarked one is Jellyfin's own, in Docker often a
      string of letters and digits: it mustn't replace a name given on this phone before the list existed (1.2.0 to 1.5.0).
      AudiobookShelf tells no name, so its host stands in for one, and any other was given (`SyncedMediaServer.nameGiven`).
      The row's name is the only one screens read, so they all say the same. Each address has its own name.
    - Nothing else pulled changes a row of `external_servers`: a pulled address would get its token.
    - Only a sign-in or a rename writes an entry. A sign-in keeps the name the entry has, unless that's only its host. The
      servers saved before this
      existed go up once per install, after a pull too, so an older device that updates doesn't bring back a removed one, and
      the servers an account leaves on the phone don't go to the next one's. One signed in to while signed out of BookPlayer
      does: that's who signs in to BookPlayer there next, and their latest word on it.
  - **A book of no saved address is asked for on every AudiobookShelf server signed in to here**
    (`ExternalServiceUtils.candidates`, a contract shared with iOS, decided 2026-12-29 over keeping a history of addresses):
    its server moved, or it was added at another of its addresses. Its item id is random (a UUID in the server's database),
    so only the server that has it answers, and asking any other is harmless. Nothing is stored: the link keeps the address
    it was added from, which other devices and older versions may still need, and the next play asks again.
    - Playing and downloading ask with the request that finds the file (`MediaServerStreams.lookUp`): all at once, and the
      first with files is the book's server. Nobody has it: an expired session is said first, then a server that didn't
      answer, since either may be the book's, and only then which server to connect (`Lookup.serverMissing`).
    - A progress push goes to each in turn until one takes it, and is dropped when none does. A cover is only looked for at
      the book's address: that runs in the sync lane, once per book without one.
    - A server saved here at two addresses (one user id) is asked at both, so a book added at home plays away from it.
    - **Never Jellyfin:** it makes item ids from the files' paths, so two servers can share one. Its books carry its
      server's id.
  - **A streamed book whose server isn't on this phone** asks for it
    (`ExternalServiceUtils.missingServerPrompt`), only when connecting one would play it. A signed cloud URL is no
    reason not to ask: every PRO book has one, and a `stream` book no file behind it. Connect opens the sign-in with
    what the account knows of that server (`serverToConnect`: at the book's address, or else its only AudiobookShelf server,
    which has most likely moved), or else at the address the book carries as its hostId (every ABS book, and
    Jellyfin books added where the server hadn't reported its id), then plays the book.
  - **Virtual (stream) import never guesses a file extension.** List responses carry no audio-file
    metadata, so `ExternalLibraryViewModel.prepareStreamImport` hydrates the selection through
    `ExternalService.getStreamImportInfo` (Jellyfin `Items?Ids=…&Fields=MediaSources,Path`, ABS
    `POST api/items/batch/get`), names each item `<title>.<ext>` (`VirtualImportManager.importFileName`;
    iOS #1586 is aligning to the same name by dropping its `<providerId>-` prefix) and skips items without
    one (`import_no_audio_files_alert` / the skipped count on the import sheet). An ABS item made of
    several audio files imports as a **volume**: a BOUND item named after the title, holding the
    media-server link, with one book per file named by its flattened path inside the item's folder
    (`VirtualImportManager.volumeChildFileNames`: `Disc 1/01.mp3` → `Disc 1 - 01.mp3`; a name two paths
    flatten to gets `-2` on the later one, and lookups rebuild the names the same way to match them).
    Like any import (iOS parity), a stream import lands in the folder being browsed (`basePath`) and joins
    the post-import placement prompt (`ImportCompletion`). Items already in the library stay put and
    aren't prompted. The prompt's "Library" moves a batch imported inside a folder to the root
    (`LibraryViewModel.moveImportToLibrary`), for every import.
  - **A move never lands on a taken name.** `LibraryRepository.moveItems` leaves an item where it is
    when another library item or a file on disk already has its name at the destination, and returns
    it. Two items at one path would mix their books, or a book would point at another book's file. A
    streamed item has no file, so the library is checked too.
    - The library screen says how many items weren't moved (`itemsNotMoved`), and the server gets no
      move task for them.
    - `shallowDeleteFolder` ("Delete folder only") moves the folder's children up into its **parent**,
      the root for a top-level folder, as iOS does and as the server's `folder_in_out` does
      (`moveFilesUp`). Moving them to the root would leave the library out of step with the server.
    - It's refused outright when a child's name is taken in that parent (iOS parity,
      `NameTakenException`). Nothing is moved or deleted, and no task is sent. Moved anyway, the child
      would replace the other book's audio; left behind, it would be deleted with the folder.
  - **A media-server download lands like a stream import.** The browse-screen Download saves the item's
    file, or, for ABS, a zip of the item's folder with no root folder (`ImportManager.expandArchives` →
    `stageMediaServerDownload`). Only its audio files count, so a `cover.jpg` doesn't make a second item.
    - One audio file is the item's book and carries the link (`synced`).
    - Several are staged as one directory named after the download, carrying the item's tags, so
      `importDirectory` creates a **volume** with the link. Its books are flattened, named like a
      streamed volume's (`volumeChildFileNames`).
    - Inside that directory the books are never matched to an offloaded book by name: generic track
      names would fill another item's book. A second download of the same item is a second volume
      (`Title-1`, `ImportArchiveUtils.uniqueDirectory`). The name must also be free in the library: a
      streamed volume of that title has no folder on disk, and the paths would collide.
    - Zips the user imports keep their folders, and an untagged folder stays a FOLDER.
  - **Hardcover connects by signing in (OAuth), one account at a time** (iOS `HardcoverOAuth` /
    `HardcoverService`; spec: the "Hardcover OAuth & Progress Sync" doc). Authorization code + PKCE with a
    public client (`HardcoverOAuth`, client id injected from `BuildConfig.HARDCOVER_CLIENT_ID`; empty hides
    the button), its browser leg in the Auth Tab like media-server SSO, where the `bookplayer://hardcover/callback`
    redirect comes back as an activity result. Unlike SSO there's a fallback, since iOS has no API key either: with
    no Auth Tab, a regular browser opens the page and comes back through the manifest's `bookplayer://` link
    (`HardcoverBrowserSignIn`, process-wide; `MainActivity` hands it over, and a copy the browser opened in its own
    task closes). The attempt is saved sealed for 10 minutes (`HardcoverAccount.beginBrowserSignIn`), so it
    survives the process; a return that isn't its `state` is ignored silently, and it's used once. Its own return
    after the 10 minutes fails the sign-in (the screen says so) rather than leaving it waiting. Coming back to
    Settings without a return ends the wait. With no browser at all, the page says why there's no button.
    API keys are legacy, as on iOS: one saved by an earlier version keeps working but isn't shown, and none
    can be entered. A sign-in replaces it; OAuth wins when both exist (`HardcoverAccount.credential`).
    Settings shows a sign-in screen until signed in; then the account, its settings (applied as they change)
    and Log out. The Auth Tab signs in privately (ephemeral, iOS): with the browser's own session, Hardcover's
    site stays logged in after Log out and another account can't be picked (Hardcover has no `prompt`).
    - The token set is one Keystore-encrypted DataStore value (`hardcover_session`). `HardcoverOAuthSession`
      refreshes one at a time (refresh tokens rotate; a spent one revokes the sign-in), never retries a
      refresh, stores the new pair before using it, and only `invalid_grant` ends the sign-in. After any other
      failure, a refusal too (`invalid_client`, a bare 4xx, an unreadable answer), no refresh is sent for 10 s, as on
      iOS: an unexpired token is used meanwhile, and an expired token's callers get that failure. A 401 on an
      OAuth call refreshes once and retries once (`HardcoverService.execute`). Never log a code or token.
    - A sign-in missing a scope added since (refreshes keep the first grant) skips what needs it: progress (needs
      `read:library`) isn't sent to a 403. As on iOS, there's no Sign In Again prompt until a scope is added.
    - New links carry the account's Hardcover user id (`me`) as `hostId`; one account per item stays the rule.
    - A Currently Reading book's percentage goes on Hardcover's read in progress, through the `hardcover` lane like
      the media servers' progress goes through theirs (iOS's `hardcover` lane): `SyncingLibraryRepository.pushProgress`
      queues one `hardcover_update_progress` task per linked book holding the latest percentage, whenever its whole
      percentage changes (`HardcoverProgressChanges`, iOS's: about 20 requests an hour on a 10-hour book).
      - Currently Reading goes first, in the same run (iOS `syncProgress`): past the reading threshold, a link that
        doesn't say `currently_reading` yet is set so on Hardcover, which starts the read. The link says
        `currently_reading` only once Hardcover took it, so a status change that failed is sent again by the book's
        next run. 1.4's `reading` was set before the send, so a link still saying it gets Currently Reading once more.
        Read on finishing is its own status task (`RoomLibraryRepository`), as is Want to Read on a manual link.
      - Measured against the read's own edition only: one without a length gets nothing (iOS; the edition on a read
        is the user's), only forward and short of the end (`HardcoverReadProgress`).
      - Offline, timeouts, 429 and 5xx retry with the engine's backoff, capped at 5 minutes in this lane (iOS
        `hardcoverRetryDelay`); anything else is dropped. Status tasks retry the same failures.
      Log out drops the queued progress and what was sent, so the next account gets each book's again.
      Hardcover failures never touch playback.
    - A book added to the user's Hardcover library (a status change, auto-add to Want to Read) goes in as its
      audiobook edition when they don't have it yet (`HardcoverLibraryEntry`, iOS `insertUserBook`): the default
      one with a duration, else the most read one. Hardcover would pick the print one, and listening would count as
      its pages. A book they have keeps its edition; a failed lookup lets Hardcover pick.
  - **Hardcover auto-match runs once per import** (iOS parity: `HardcoverService.processAutoMatch`).
    - `ImportManager` queues one `JOB_HARDCOVER_AUTO_MATCH` task covering every item the import created
      at the top level: books, folders, volumes and streamed items. A task queued in the older
      one-item format (`itemUuid`) still runs.
    - `HardcoverProcessor` takes each item's top search hit, then skips every item whose hit another
      item of the batch also got (`uniqueHits`): most likely the parts of one book. The guard stays
      within the batch. The others get the link, which LITE/PRO accounts upload right away.
    - An item already linked is skipped, so an interrupted batch can run again.
    - Hardcover's cover is used only for an item with none of its own. It's set on the item as
      currently stored, not on the copy read before the search.
  - **Stream URLs are looked up at play/download time** (`MediaServerStreams`, behind
    `LibraryRepository.externalStreamUrl(s)For`). Jellyfin serves an item from one URL
    (`ExternalServiceUtils.downloadUrlFor`), at the address that answers when it's saved at several. ABS
    serves raw audio only per file: its item download is a
    zip for any book in a folder, and a file's id is its inode, which changes when the file is replaced.
    So playback and downloads ask `GET api/items/{id}?expanded=1` for the tracks
    (`ExternalService.getStreamFiles`) and play `api/items/{id}/file/{ino}` relative to the saved server
    URL, with no token in the URL (auth rides the headers). A volume's books find their file through the
    volume's link (by name, else position), one lookup per volume. A copy of a URL (a download task's
    payload, a sub-book's saved `remoteURL`) can go stale, so a download whose ABS URL 404s is looked up
    once more in the same run. A download whose server answered without a file for it (the item is gone,
    or several files imported as one book) is dropped, not retried: the file queue is serial, and a lookup
    reports that apart from a failed one (`MediaServerStreams.Lookup.noFile`). Only a server that didn't answer
    (`Lookup.unreachable`) leaves a download to retry; one that answered with an error, rejected the token or
    isn't saved drops it, as the download's own error answer would. Don't resolve URLs speculatively: each ABS lookup is a request. A lookup
    gives up after 5 s (`MediaServerStreams.LOOKUP_TIMEOUT_MS`), so an unreachable home server falls
    through to the cloud copy instead of waiting out the HTTP timeouts; a background download's lookup
    (`DownloadFileProcessor`) waits 30 s, since nobody is waiting on it. A server that times out, can't be
    reached or rejects the token is skipped for the rest of that lookup, so a folder of single books
    waits once, not once per book.
  - **A streamed book's file reaches the cloud only through a download** (iOS parity). Its registration
    never asks for the file (`MediaServerStreams.isStreamed`: its own link, or its streamed volume's), and
    once `DownloadFileProcessor` has verified and moved the file into place, the phone queues the upload
    from the sync lane (`queue_file_upload`, which checks PRO and the file). The watch uploads nothing.
    1.2's stream-to-cloud pipe (`upload_stream_file`, server route `external_set`) is gone: the engine
    turns queued pipe tasks into that step and drops their confirmations (`SyncTaskRetirement`, at engine start,
    which is every process start: left in the sync lane, a retired task would hold back every refresh).

## Git

- Branch model (mirrors the iOS repo): **`main` is what's live on the Play Store**; **`develop` is
  the staging branch for the next release** — feature/fix PRs target `develop`, and a release is a
  PR from `develop` into `main` (then tag + bundles from `main`).
- **Merging into `main` records a Sentry production deploy** for the current `versionName+versionCode`
  (`.github/workflows/sentry-deploy.yml`). The signal is only reliable because of the standing rule:
  merge the release PR **after** the store has published the build, never before.
- **Crash fixes carry a Sentry trailer.** When a commit fixes a crash tracked in Sentry, put
  `Fixes ANDROID-BOOKPLAYER-<id>` on its own line in the **commit body** (the short id is in the
  Sentry issue URL; one id per line, or comma-separated after a single `Fixes`). `release.yml`
  attaches each release's commits in Sentry, and Sentry's GitHub integration then marks the issue
  *resolved in the release that actually ships the commit* — not the next one. The commits are every
  one after the previous version tag, sent as one list by `scripts/sentry-commits/sentry_release_commits.py`
  (the same file as the iOS repo's `ci_scripts/`; change both). Don't hand Sentry a ref range instead
  (`sentry-cli releases set-commits --auto`, `--commit A..B`): it keeps only the newest 100 commits, and
  `--local` files them under a repository named "origin" that isn't linked to GitHub. Consequences:
  - Put it in the fix commit itself, not only the PR description: PRs land as merge commits, so
    the PR body never reaches git history.
  - Never plain-"Resolve" an issue in the Sentry UI on this project — `1.0.0+14` stragglers reopen
    it within hours. A fix that shipped without a trailer is backfilled with the REST call
    `PUT /api/0/organizations/tortuga-power/issues/<id>/` and
    `{"status":"resolved","statusDetails":{"inRelease":"com.tortugapower.audiobookplayer@X.Y.Z+code"}}`.
  - The weekly crash-triage routine (Linear team `BKPLY`, label `Sentry`) reads these resolutions to
    separate a regression from an old-build straggler; a missing trailer makes a fixed crash look
    open forever.
