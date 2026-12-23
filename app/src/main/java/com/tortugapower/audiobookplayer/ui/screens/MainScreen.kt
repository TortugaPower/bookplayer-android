package com.tortugapower.audiobookplayer.ui.screens

import android.app.Application
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.tortugapower.audiobookplayer.R
import com.tortugapower.audiobookplayer.database.AppDatabase
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.repeatOnLifecycle
import com.tortugapower.audiobookplayer.logic.PlaybackManager
import com.tortugapower.audiobookplayer.logic.StorageMonitor
import com.tortugapower.audiobookplayer.logic.SyncStatusManager
import com.tortugapower.audiobookplayer.logic.DownloadFailureSummary
import com.tortugapower.audiobookplayer.ui.components.StorageFullBanner
import com.tortugapower.audiobookplayer.ui.components.StorageFullDialog
import com.tortugapower.audiobookplayer.ui.components.openStorageSettings
import com.tortugapower.audiobookplayer.logic.PlaybackSettingsManager
import com.tortugapower.audiobookplayer.logic.ReviewPromptManager
import com.tortugapower.audiobookplayer.ui.components.findActivity
import com.tortugapower.audiobookplayer.repository.RoomAccountRepository
import com.tortugapower.audiobookplayer.repository.RoomLibraryRepository
import com.tortugapower.audiobookplayer.repository.RoomSyncTaskRepository
import com.tortugapower.audiobookplayer.repository.SyncingLibraryRepository
import com.tortugapower.audiobookplayer.repository.ExternalServerRepository
import androidx.compose.ui.unit.dp
import com.tortugapower.audiobookplayer.ui.components.CustomBottomNavigation
import com.tortugapower.audiobookplayer.ui.components.LocalMiniPlayerInset
import com.tortugapower.audiobookplayer.ui.components.MiniPlayer
import com.tortugapower.audiobookplayer.ui.components.MiniPlayerBarHeight
import com.tortugapower.audiobookplayer.ui.components.Screen
import com.tortugapower.audiobookplayer.ui.screens.account.AccountDetailsScreen
import com.tortugapower.audiobookplayer.ui.screens.appicons.AppIconsScreen
import com.tortugapower.audiobookplayer.ui.screens.library.ImportCompletionDialog
import com.tortugapower.audiobookplayer.ui.screens.library.ImportSheet
import com.tortugapower.audiobookplayer.ui.screens.library.LibraryScreen
import com.tortugapower.audiobookplayer.ui.screens.library.TransferSheet
import androidx.compose.runtime.saveable.rememberSaveable
import com.tortugapower.audiobookplayer.ui.screens.player.PlayerScreen
import com.tortugapower.audiobookplayer.ui.screens.profile.ProfileScreen
import com.tortugapower.audiobookplayer.ui.screens.profile.StatisticsScreen
import com.tortugapower.audiobookplayer.ui.screens.profile.ListeningHistoryScreen
import com.tortugapower.audiobookplayer.ui.screens.settings.SettingsScreen
import com.tortugapower.audiobookplayer.ui.screens.settings.MediaServersFlow
import com.tortugapower.audiobookplayer.ui.screens.settings.HardcoverSettingsScreen
import com.tortugapower.audiobookplayer.ui.screens.settings.StorageManagementScreen
import com.tortugapower.audiobookplayer.ui.screens.settings.StorageCloudDeletedScreen
import com.tortugapower.audiobookplayer.ui.screens.settings.PlayerControlsSettingsScreen
import com.tortugapower.audiobookplayer.ui.screens.settings.AutoplaySettingsScreen
import com.tortugapower.audiobookplayer.ui.screens.settings.AutolockSettingsScreen
import com.tortugapower.audiobookplayer.repository.ExternalLibraryRepository
import com.tortugapower.audiobookplayer.ui.screens.synctasks.QueuedTasksScreen
import com.tortugapower.audiobookplayer.ui.screens.themes.ThemesScreen
import com.tortugapower.audiobookplayer.ui.screens.tipjar.TipJarScreen
import com.tortugapower.audiobookplayer.viewmodel.*

/**
 * A download dropped for good (DownloadFileProcessor) interrupts wherever the user is, as iOS's alert does: a
 * dialog is its own window, over the player and the media-server sheet alike. Failures that come in while it's
 * open join it, and OK clears what it showed. Reads the failures itself, so a new one recomposes only this.
 */
@Composable
private fun DownloadFailureAlert() {
    val downloadFailures by SyncStatusManager.downloadFailures.collectAsStateWithLifecycle()
    if (downloadFailures.isEmpty()) return
    val summary = remember(downloadFailures) { DownloadFailureSummary.of(downloadFailures) }
    val incomplete = summary.incompleteTitles.firstOrNull()?.let { first ->
        val more = summary.incompleteTitles.size - 1
        if (more == 0) stringResource(id = R.string.download_incomplete_error, first)
        else pluralStringResource(R.plurals.download_incomplete_error_several, more, first, more)
    }
    val lines = summary.expiredServers.map { stringResource(id = R.string.media_servers_error_session_expired, it) } +
        listOfNotNull(incomplete)
    val shown = downloadFailures
    val dismiss = { SyncStatusManager.dismissDownloadFailures(shown) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(id = R.string.common_error)) },
        text = { Text(lines.joinToString("\n\n")) },
        confirmButton = {
            TextButton(onClick = dismiss) {
                Text(stringResource(id = R.string.common_ok))
            }
        }
    )
}

@Composable
fun MainScreen() {
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val importViewModel: ImportViewModel = viewModel()

    val context = LocalContext.current
    val database = remember { AppDatabase.getDatabase(context) }
    val baseLibraryRepository = remember { RoomLibraryRepository(context.applicationContext, database.libraryDao()) }
    val syncTaskRepository = remember { RoomSyncTaskRepository(database.syncTaskDao()) }
    val accountRepository = remember { RoomAccountRepository(database.accountDao()) }
    val externalServerRepository = remember { ExternalServerRepository(database.externalServerDao()) }
    val externalLibraryRepository = remember { ExternalLibraryRepository() }
    
    val libraryRepository = remember { 
        SyncingLibraryRepository(baseLibraryRepository, syncTaskRepository, accountRepository)
    }

    val playerViewModel: PlayerViewModel = viewModel(
        factory = PlayerViewModelFactory(context.applicationContext as Application, libraryRepository)
    )

    val showPlayerScreen by PlaybackManager.showPlayerScreen.collectAsStateWithLifecycle()
    val currentPlaybackItem by PlaybackManager.currentItem.collectAsStateWithLifecycle()

    // Storage: a banner while the disk is full (everything paused) or a transfer is waiting for space,
    // and the explanation when playback was refused/stopped because progress can't be saved.
    val storageState by StorageMonitor.state.collectAsStateWithLifecycle()
    val playbackBlockedByStorage by PlaybackManager.playbackBlockedByStorage.collectAsStateWithLifecycle()
    // While storage is short, re-measure every few seconds so freeing space in Settings clears the
    // state on its own (the buttons remain for an immediate re-check).
    LaunchedEffect(storageState.isCritical || storageState.transfersHeld) {
        while (storageState.isCritical || storageState.transfersHeld) {
            kotlinx.coroutines.delay(10_000)
            StorageMonitor.refresh(context)
        }
    }
    if (playbackBlockedByStorage) {
        StorageFullDialog(
            state = storageState,
            onDismiss = { PlaybackManager.dismissStorageBlock() },
            onFreeUpSpace = { openStorageSettings(context) },
        )
    }

    // Post-book-finish review prompt (iOS parity: PlayerViewModel.requestReview fires on .bookEnd
    // and on app-active-with-player-shown). Consume the armed flag only while the player is visible
    // and the app resumed — covers both "book ended while watching" and "ended in the background,
    // ask on the next player visit". The short delay mirrors iOS's 1s debounce so the prompt doesn't
    // land in the middle of the end-of-book transition.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(showPlayerScreen) {
        if (!showPlayerScreen) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            PlaybackSettingsManager.getAskReview(context).collect { armed ->
                if (armed) {
                    kotlinx.coroutines.delay(1_000)
                    context.findActivity()?.let { ReviewPromptManager.maybeAsk(it) }
                }
            }
        }
    }

    // A media server rejected the book's sign-in (its stream lookup, or a 401/403 mid-playback): sign in again right
    // here, in the same sheet as Media Servers' re-auth, then play the book again.
    val externalStreamAuthError by PlaybackManager.externalStreamAuthError.collectAsStateWithLifecycle()
    var expiredServer by remember { mutableStateOf<com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity?>(null) }
    var reauthServer by remember { mutableStateOf<com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity?>(null) }
    // The book that was rejected, taken with its server: only it plays again after the sign-in, not one picked
    // meanwhile (Auto, the watch, a headset)
    var expiredItemUuid by remember { mutableStateOf<String?>(null) }
    var reauthItemUuid by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(externalStreamAuthError) {
        expiredItemUuid = if (externalStreamAuthError) PlaybackManager.currentItem.value?.uuid else null
        expiredServer = if (externalStreamAuthError) PlaybackManager.currentItemServer() else null
    }
    if (externalStreamAuthError) {
        val server = expiredServer
        AlertDialog(
            onDismissRequest = { PlaybackManager.clearExternalStreamAuthError() },
            title = { Text(stringResource(id = R.string.common_error)) },
            text = {
                Text(
                    server?.let { stringResource(id = R.string.media_servers_error_session_expired, it.name) }
                        ?: stringResource(id = R.string.playback_error_session_expired)
                )
            },
            confirmButton = {
                if (server != null) {
                    TextButton(onClick = {
                        PlaybackManager.clearExternalStreamAuthError()
                        reauthItemUuid = expiredItemUuid
                        reauthServer = server
                    }) {
                        Text(stringResource(id = R.string.media_servers_add_server_sign_in_button))
                    }
                } else {
                    TextButton(onClick = { PlaybackManager.clearExternalStreamAuthError() }) {
                        Text(stringResource(id = R.string.common_ok))
                    }
                }
            },
            dismissButton = {
                if (server != null) {
                    TextButton(onClick = { PlaybackManager.clearExternalStreamAuthError() }) {
                        Text(stringResource(id = R.string.common_cancel))
                    }
                }
            },
        )
    }
    reauthServer?.let { server ->
        // Prefilled from the saved row and opened on its password step, as Media Servers' re-auth; the row is saved
        // before onSignedIn
        com.tortugapower.audiobookplayer.ui.screens.settings.connection.ConnectionFlowSheet(
            type = server.type,
            mode = com.tortugapower.audiobookplayer.viewmodel.ConnectionFlowMode.Reauth(server),
            externalServerRepository = externalServerRepository,
            onDismiss = { reauthServer = null },
            onSignedIn = { signedIn ->
                reauthServer = null
                PlaybackManager.serverSignedIn(signedIn)
                PlaybackManager.currentItem.value
                    ?.takeIf { it.uuid == reauthItemUuid }
                    ?.let { PlaybackManager.playItem(context, it) }
            },
        )
    }

    val playbackError by PlaybackManager.playbackError.collectAsStateWithLifecycle()
    playbackError?.let { errorMessage ->
        AlertDialog(
            onDismissRequest = { PlaybackManager.clearPlaybackError() },
            title = { Text(stringResource(id = R.string.common_error)) },
            text = { Text(errorMessage) },
            confirmButton = {
                TextButton(onClick = { PlaybackManager.clearPlaybackError() }) {
                    Text(stringResource(id = R.string.common_ok))
                }
            }
        )
    }

    DownloadFailureAlert()

    val profileViewModel: ProfileViewModel = viewModel(
        factory = ProfileViewModelFactory(
            accountRepository,
            syncTaskRepository,
            database.statisticsDao(),
            database.libraryDao(),
            endSyncSession = { com.tortugapower.audiobookplayer.BookPlayerApplication.instance.firstSync.signOut() },
        )
    )

    val statisticsViewModel: StatisticsViewModel = viewModel(
        factory = StatisticsViewModelFactory(
            database.statisticsDao(),
            database.libraryDao()
        )
    )

    // Same shared wiring as MainActivity's up-front creation (which holds the OS splash) — normally the
    // instance already exists in the activity's ViewModelStore and this factory never runs; the shared
    // `default` constructor guarantees identical wiring if it ever does.
    val libraryViewModel: LibraryViewModel = viewModel(
        factory = LibraryViewModelFactory.default(context.applicationContext as Application)
    )



    var showMediaServersFlow by remember { mutableStateOf(false) }
    // The open Transfer from Computer session, if any: a new key per opening is a new session.
    var transferSessionKey by rememberSaveable { mutableStateOf<String?>(null) }
    var mediaServersInitialType by remember { mutableStateOf<com.tortugapower.audiobookplayer.database.entities.ExternalServiceType?>(null) }

    // A synced-down media-server book whose server isn't configured on THIS device (configs are
    // per-device; only the stable hostId syncs): prompt to connect it, deep-linking into the
    // Media Servers flow. Emitted only from a real play attempt, mutually exclusive with the
    // generic playback error.
    val missingExternalServer by PlaybackManager.missingExternalServer.collectAsStateWithLifecycle()
    missingExternalServer?.let { missing ->
        val providerType = missing.type
        val providerName = when (providerType) {
            com.tortugapower.audiobookplayer.database.entities.ExternalServiceType.JELLYFIN -> "Jellyfin"
            com.tortugapower.audiobookplayer.database.entities.ExternalServiceType.AUDIOBOOKSHELF -> "Audiobookshelf"
        }
        AlertDialog(
            onDismissRequest = { PlaybackManager.clearMissingExternalServer() },
            title = { Text(stringResource(id = R.string.external_server_missing_title)) },
            text = {
                Text(
                    missing.address?.let { stringResource(id = R.string.external_server_missing_message_address, providerName, it) }
                        ?: stringResource(id = R.string.external_server_missing_message, providerName)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    PlaybackManager.clearMissingExternalServer()
                    mediaServersInitialType = providerType
                    showMediaServersFlow = true
                }) {
                    Text(stringResource(id = R.string.external_server_missing_connect))
                }
            },
            dismissButton = {
                TextButton(onClick = { PlaybackManager.clearMissingExternalServer() }) {
                    Text(stringResource(id = R.string.common_cancel))
                }
            }
        )
    }

    // Cold-start readiness (first local library load) is handled by MainActivity holding the OS splash
    // (setKeepOnScreenCondition on libraryViewModel.isReady): the real splash stays up until the library
    // has data, so no in-app loading replica — and no icon-size jump at the hand-off — is needed here.

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            // While the full player is shown over everything, strip the tab UI (incl. the floating
            // mini player) from the TalkBack tree so focus stays within the player. clearAndSetSemantics
            // already clears the whole subtree, so no separate hideFromAccessibility() is needed.
            modifier = if (showPlayerScreen) {
                Modifier.clearAndSetSemantics { }
            } else Modifier,
            containerColor = MaterialTheme.colorScheme.background,
            // Each tab destination owns its own top bar / LargeTopAppBar, so the outer
            // Scaffold hands top-inset duty to the inner Scaffolds.
            contentWindowInsets = WindowInsets.systemBars.only(
                WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom
            ),
            bottomBar = {
                if (currentRoute != "themes" && currentRoute != "tipjar" && currentRoute != "appicons") {
                    // Mini player is no longer docked here — it floats over content (below).
                    CustomBottomNavigation(
                        currentRoute = currentRoute,
                        onTabSelected = { screen ->
                            navController.navigate(screen.route) {
                                popUpTo(navController.graph.startDestinationId) {
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = true
                            }
                        }
                    )
                }
            }
        ) { innerPadding ->
            // The floating mini player is shown over content when a book is loaded (and not on
            // the full-screen themes route). Screens read LocalMiniPlayerInset to reserve bottom
            // space so their scroll content clears the pill while still scrolling behind it.
            val miniPlayerVisible = currentPlaybackItem != null && currentRoute != "themes" && currentRoute != "tipjar" && currentRoute != "appicons"

            // Consume the root insets so the per-screen nested Scaffolds (tab chrome,
            // Account Details) don't re-apply the bottom navigation-bar inset on top of
            // the bottomBar we already reserve here.
            Box(
                modifier = Modifier
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
            ) {
              CompositionLocalProvider(
                  LocalMiniPlayerInset provides if (miniPlayerVisible) MiniPlayerBarHeight else 0.dp
              ) {
                NavHost(
                    navController = navController,
                    startDestination = Screen.Library.route,
                    modifier = Modifier.fillMaxSize(),
                    enterTransition = { EnterTransition.None },
                    exitTransition = { ExitTransition.None },
                    popEnterTransition = { EnterTransition.None },
                    popExitTransition = { ExitTransition.None }
                ) {
                    composable(Screen.Library.route) { 
                        LibraryScreen(
                            viewModel = libraryViewModel,
                            importViewModel = importViewModel,
                            onNavigateToMediaServers = { showMediaServersFlow = true },
                            onNavigateToQueuedTasks = { navController.navigate("queuedTasks") },
                            onTransferFromComputer = { transferSessionKey = java.util.UUID.randomUUID().toString() },
                        ) 
                    }
                    composable(Screen.Profile.route) { 
                        ProfileScreen(
                            viewModel = profileViewModel,
                            onNavigateToAccountDetails = { navController.navigate("accountDetails") },
                            onNavigateToQueuedTasks = { navController.navigate("queuedTasks") },
                            onNavigateToStatistics = { navController.navigate("statistics") },
                            onNavigateToHistory = { navController.navigate("listeningHistory") }
                        ) 
                    }
                    composable("statistics") {
                        StatisticsScreen(
                            viewModel = statisticsViewModel,
                            onBack = { navController.popBackStack() }
                        )
                    }
                    composable("listeningHistory") {
                        ListeningHistoryScreen(
                            viewModel = statisticsViewModel,
                            onBack = { navController.popBackStack() }
                        )
                    }
                    composable("accountDetails") {
                        AccountDetailsScreen(
                            viewModel = profileViewModel,
                            onBack = { navController.popBackStack() }
                        )
                    }
                    composable("queuedTasks") {
                        QueuedTasksScreen(
                            viewModel = profileViewModel,
                            onBack = { navController.popBackStack() },
                        )
                    }
                    
                    composable(
                        route = Screen.Settings.route,
                        exitTransition = {
                            if (targetState.destination.route in setOf("themes", "tipjar", "appicons", "hardcoverSettings", "storageManagement", "storageCloudDeleted", "playerControls", "autoplay", "autolock")) {
                                slideOutOfContainer(
                                    AnimatedContentTransitionScope.SlideDirection.Left,
                                    animationSpec = tween(400)
                                )
                            } else null
                        },
                        popEnterTransition = {
                            if (initialState.destination.route in setOf("themes", "tipjar", "appicons", "hardcoverSettings", "storageManagement", "storageCloudDeleted", "playerControls", "autoplay", "autolock")) {
                                slideIntoContainer(
                                    AnimatedContentTransitionScope.SlideDirection.Right,
                                    animationSpec = tween(400)
                                )
                            } else null
                        }
                    ) { 
                        SettingsScreen(
                            onNavigateToThemes = { navController.navigate("themes") },
                            onNavigateToAppIcons = { navController.navigate("appicons") },
                            onNavigateToTipJar = { navController.navigate("tipjar") },
                            onNavigateToMediaServers = { showMediaServersFlow = true },
                            onNavigateToHardcover = { navController.navigate("hardcoverSettings") },
                            onNavigateToStorageManagement = { navController.navigate("storageManagement") },
                            onNavigateToStorageCloudDeleted = { navController.navigate("storageCloudDeleted") },
                            onNavigateToPlayerControls = { navController.navigate("playerControls") },
                            onNavigateToAutoplay = { navController.navigate("autoplay") },
                            onNavigateToAutolock = { navController.navigate("autolock") }
                        ) 
                    }
                    
                    composable(
                        route = "themes",
                        enterTransition = {
                            slideIntoContainer(
                                AnimatedContentTransitionScope.SlideDirection.Left,
                                animationSpec = tween(400)
                            )
                        },
                        exitTransition = {
                            fadeOut(animationSpec = tween(400))
                        },
                        popEnterTransition = {
                            fadeIn(animationSpec = tween(400))
                        },
                        popExitTransition = {
                            slideOutOfContainer(
                                AnimatedContentTransitionScope.SlideDirection.Right,
                                animationSpec = tween(400)
                            )
                        }
                    ) {
                        ThemesScreen(onBack = { navController.popBackStack() })
                    }

                    composable(
                        route = "tipjar",
                        enterTransition = {
                            slideIntoContainer(
                                AnimatedContentTransitionScope.SlideDirection.Left,
                                animationSpec = tween(400)
                            )
                        },
                        exitTransition = {
                            slideOutOfContainer(
                                AnimatedContentTransitionScope.SlideDirection.Right,
                                animationSpec = tween(400)
                            )
                        },
                        popEnterTransition = {
                            slideIntoContainer(
                                AnimatedContentTransitionScope.SlideDirection.Left,
                                animationSpec = tween(400)
                            )
                        },
                        popExitTransition = {
                            slideOutOfContainer(
                                AnimatedContentTransitionScope.SlideDirection.Right,
                                animationSpec = tween(400)
                            )
                        }
                    ) {
                        TipJarScreen(onBack = { navController.popBackStack() })
                    }

                    composable(
                        route = "appicons",
                        enterTransition = {
                            slideIntoContainer(
                                AnimatedContentTransitionScope.SlideDirection.Left,
                                animationSpec = tween(400)
                            )
                        },
                        exitTransition = {
                            slideOutOfContainer(
                                AnimatedContentTransitionScope.SlideDirection.Right,
                                animationSpec = tween(400)
                            )
                        },
                        popEnterTransition = {
                            slideIntoContainer(
                                AnimatedContentTransitionScope.SlideDirection.Left,
                                animationSpec = tween(400)
                            )
                        },
                        popExitTransition = {
                            slideOutOfContainer(
                                AnimatedContentTransitionScope.SlideDirection.Right,
                                animationSpec = tween(400)
                            )
                        }
                    ) {
                        AppIconsScreen(onBack = { navController.popBackStack() })
                    }

                    composable(
                        route = "hardcoverSettings",
                        enterTransition = {
                            slideIntoContainer(
                                AnimatedContentTransitionScope.SlideDirection.Left,
                                animationSpec = tween(400)
                            )
                        },
                        exitTransition = {
                            fadeOut(animationSpec = tween(400))
                        },
                        popEnterTransition = {
                            fadeIn(animationSpec = tween(400))
                        },
                        popExitTransition = {
                            slideOutOfContainer(
                                AnimatedContentTransitionScope.SlideDirection.Right,
                                animationSpec = tween(400)
                            )
                        }
                    ) {
                        HardcoverSettingsScreen(onBack = { navController.popBackStack() })
                    }

                    composable(
                        route = "playerControls",
                        enterTransition = {
                            slideIntoContainer(
                                AnimatedContentTransitionScope.SlideDirection.Left,
                                animationSpec = tween(400)
                            )
                        },
                        exitTransition = {
                            fadeOut(animationSpec = tween(400))
                        },
                        popEnterTransition = {
                            fadeIn(animationSpec = tween(400))
                        },
                        popExitTransition = {
                            slideOutOfContainer(
                                AnimatedContentTransitionScope.SlideDirection.Right,
                                animationSpec = tween(400)
                            )
                        }
                    ) {
                        PlayerControlsSettingsScreen(onBack = { navController.popBackStack() })
                    }

                    composable(
                        route = "autoplay",
                        enterTransition = {
                            slideIntoContainer(
                                AnimatedContentTransitionScope.SlideDirection.Left,
                                animationSpec = tween(400)
                            )
                        },
                        exitTransition = {
                            fadeOut(animationSpec = tween(400))
                        },
                        popEnterTransition = {
                            fadeIn(animationSpec = tween(400))
                        },
                        popExitTransition = {
                            slideOutOfContainer(
                                AnimatedContentTransitionScope.SlideDirection.Right,
                                animationSpec = tween(400)
                            )
                        }
                    ) {
                        AutoplaySettingsScreen(onBack = { navController.popBackStack() })
                    }

                    composable(
                        route = "autolock",
                        enterTransition = {
                            slideIntoContainer(
                                AnimatedContentTransitionScope.SlideDirection.Left,
                                animationSpec = tween(400)
                            )
                        },
                        exitTransition = {
                            fadeOut(animationSpec = tween(400))
                        },
                        popEnterTransition = {
                            fadeIn(animationSpec = tween(400))
                        },
                        popExitTransition = {
                            slideOutOfContainer(
                                AnimatedContentTransitionScope.SlideDirection.Right,
                                animationSpec = tween(400)
                            )
                        }
                    ) {
                        AutolockSettingsScreen(onBack = { navController.popBackStack() })
                    }

                    composable(
                        route = "storageManagement",
                        enterTransition = {
                            slideIntoContainer(
                                AnimatedContentTransitionScope.SlideDirection.Left,
                                animationSpec = tween(400)
                            )
                        },
                        exitTransition = {
                            fadeOut(animationSpec = tween(400))
                        },
                        popEnterTransition = {
                            fadeIn(animationSpec = tween(400))
                        },
                        popExitTransition = {
                            slideOutOfContainer(
                                AnimatedContentTransitionScope.SlideDirection.Right,
                                animationSpec = tween(400)
                            )
                        }
                    ) {
                        StorageManagementScreen(onBack = { navController.popBackStack() })
                    }

                    composable(
                        route = "storageCloudDeleted",
                        enterTransition = {
                            slideIntoContainer(
                                AnimatedContentTransitionScope.SlideDirection.Left,
                                animationSpec = tween(400)
                            )
                        },
                        exitTransition = {
                            fadeOut(animationSpec = tween(400))
                        },
                        popEnterTransition = {
                            fadeIn(animationSpec = tween(400))
                        },
                        popExitTransition = {
                            slideOutOfContainer(
                                AnimatedContentTransitionScope.SlideDirection.Right,
                                animationSpec = tween(400)
                            )
                        }
                    ) {
                        StorageCloudDeletedScreen(onBack = { navController.popBackStack() })
                    }
                
                }

                if (importViewModel.isImporting) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.5f)),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    }
                }

                val currentLibraryPath by libraryViewModel.currentPath.collectAsStateWithLifecycle()

                if (importViewModel.showImportSheet) {
                    // Imports land in the folder the user is currently browsing (or the root).
                    ImportSheet(importViewModel, targetFolderPath = currentLibraryPath)
                }

                transferSessionKey?.let { key ->
                    TransferSheet(
                        sessionKey = key,
                        targetFolderPath = currentLibraryPath,
                        onClose = { transferSessionKey = null }
                    )
                }

                // Post-import placement prompt (Library / folders / bound book). A transfer's import starts
                // as its sheet closes, so the prompt never comes up over it (iOS waits for the sheet too).
                importViewModel.importCompletion?.takeIf { transferSessionKey == null }?.let { completion ->
                    ImportCompletionDialog(
                        completion = completion,
                        currentFolderPath = currentLibraryPath,
                        libraryViewModel = libraryViewModel,
                        onDismiss = { importViewModel.clearImportCompletion() }
                    )
                }

                if (showMediaServersFlow) {
                    MediaServersFlow(
                        externalServerRepository = externalServerRepository,
                        externalLibraryRepository = externalLibraryRepository,
                        importViewModel = importViewModel,
                        onDismiss = {
                            showMediaServersFlow = false
                            mediaServersInitialType = null
                        },
                        initialAddServerType = mediaServersInitialType,
                    )
                }
              }

// Floating mini player overlay — drawn over content, bottom-aligned (just above
                // the docked bottom nav). Hidden on the full-screen themes route.
                if (miniPlayerVisible) {
                    MiniPlayer(modifier = Modifier.align(Alignment.BottomCenter))
                }
                            if (storageState.isCritical || storageState.transfersHeld) {
                    StorageFullBanner(
                        state = storageState,
                        onFreeUpSpace = { openStorageSettings(context) },
                        onRetry = { StorageMonitor.refresh(context) },
                        modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding(),
                    )
                }
}
        }

        PlayerScreen(viewModel = playerViewModel)
    }
}
