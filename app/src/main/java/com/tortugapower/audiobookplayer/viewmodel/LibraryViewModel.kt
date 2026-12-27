package com.tortugapower.audiobookplayer.viewmodel

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.BookPlayerApplication
import com.tortugapower.audiobookplayer.logic.OfflineDownloadManager
import com.tortugapower.audiobookplayer.logic.SyncStatusManager
import com.tortugapower.audiobookplayer.logic.SyncTaskFactory
import com.tortugapower.audiobookplayer.logic.sort.EffectiveSort
import com.tortugapower.audiobookplayer.logic.sort.SortType
import com.tortugapower.audiobookplayer.repository.LibraryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import android.util.Log
import kotlinx.coroutines.withTimeoutOrNull

class LibraryViewModel(
    application: Application,
    private val repository: com.tortugapower.audiobookplayer.repository.LibraryRepository,
    private val syncTaskRepository: com.tortugapower.audiobookplayer.repository.SyncTaskRepository,
    private val firstSync: com.tortugapower.audiobookplayer.logic.FirstSyncGate,
    // Injectable so unit tests can run the row-state derivation on the test dispatcher.
    private val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO
) : AndroidViewModel(application) {
    private val appContext: Context get() = getApplication<Application>()

    private val _currentPath = MutableStateFlow<String?>(null)
    val currentPath: StateFlow<String?> = _currentPath.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchResults = MutableStateFlow<List<LibraryItemEntity>>(emptyList())
    val searchResults: StateFlow<List<LibraryItemEntity>> = _searchResults.asStateFlow()

    private var searchJob: kotlinx.coroutines.Job? = null

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
        
        searchJob?.cancel()
        if (query.isEmpty()) {
            _searchResults.value = emptyList()
            return
        }

        searchJob = viewModelScope.launch {
            // Stable debounce implementation
            kotlinx.coroutines.delay(300)
            repository.searchAllBooks(query).collect {
                _searchResults.value = it
            }
        }
    }

    private val _isRefreshing = MutableStateFlow(false)
    /** True while a pull-to-refresh fetch is in flight — drives the list's refresh indicator. */
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _syncTasksBusy = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)
    /**
     * Emits when a refresh is declined because sync jobs are already queued (UI shows a transient note):
     * true when one of them is parked, so the queue won't drain until the user resolves it.
     */
    val syncTasksBusy: SharedFlow<Boolean> = _syncTasksBusy.asSharedFlow()

    /**
     * Manual library refresh (pull-to-refresh), mirroring iOS `ItemListViewModel.refreshListState`:
     * re-fetch the current folder's contents from the server and reconcile into the local DB. The list is
     * a reactive Room flow, so rows repaint on their own once the fetch lands.
     *
     * - [syncEnabled] is the caller's tier gate (PRO/LITE). When false we no-op silently, like iOS's
     *   `guard syncService.isActive`.
     * - If the sync queue already has scheduled jobs, parked ones included, we decline and signal
     *   [syncTasksBusy] instead of fetching, matching iOS's "sync tasks in progress" / "sync is paused"
     *   guard: the listing would undo local changes the server never got. File transfers (a separate
     *   queue) do NOT block a refresh — Android keeps them off the sync queue on purpose.
     * - Otherwise we force past the 60 s per-path throttle (a manual pull should always try) and wait for the
     *   fetch task to drain, bounded by [REFRESH_TIMEOUT_MS] so a wedged task can't hang the indicator.
     */
    fun refresh(syncEnabled: Boolean) {
        viewModelScope.launch {
            _isRefreshing.value = true
            try {
                if (!syncEnabled) return@launch

                // An account pause in any lane holds the sync lane too: a fetch queued now would never start
                val accountHeld = syncTaskRepository.hasAccountPause()
                if (accountHeld || syncTaskRepository.countQueuedTasksInQueue(SyncTaskFactory.QUEUE_SYNC) > 0) {
                    _syncTasksBusy.tryEmit(
                        accountHeld || syncTaskRepository.countPausedTasksInQueue(SyncTaskFactory.QUEUE_SYNC) > 0
                    )
                    return@launch
                }

                val path = _currentPath.value
                if (!firstSync.hasRunFirstSync()) {
                    // Until this device's first sync has run, the root runs it instead and a folder waits
                    // (iOS): a listing that deletes would drop items the server never got
                    if (path == null) withTimeoutOrNull(REFRESH_TIMEOUT_MS) { firstSync.run() }
                    return@launch
                }
                val enqueued = SyncTaskFactory.createFetchContentsTask(syncTaskRepository, path, force = true, canDelete = true)
                if (enqueued) {
                    withTimeoutOrNull(REFRESH_TIMEOUT_MS) { awaitFetchContentsDone(path ?: "root") }
                }
                if (path == null) firstSync.schedulePassIfNeeded()
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    /**
     * The throttled contents fetch for the level on screen (60 s per level; skipped while sync jobs are
     * queued, see createFetchContentsTask). Until this device's first sync has run, the root runs it instead
     * and folder levels wait.
     */
    suspend fun fetchVisibleLevel(path: String?, syncEnabled: Boolean) {
        if (!syncEnabled) return
        val pathKey = path ?: "root"
        if (!SyncStatusManager.canFetchContents(pathKey)) return
        if (!firstSync.hasRunFirstSync()) {
            if (path == null) {
                // Throttled like a listing: one that fails (the server down, offline) isn't asked again on every
                // visit to the root
                SyncStatusManager.markPathAsFetched(pathKey)
                firstSync.request()
            }
            return
        }
        if (SyncTaskFactory.createFetchContentsTask(syncTaskRepository, path, canDelete = true)) {
            SyncStatusManager.markPathAsFetched(pathKey)
        }
        // After a root refresh (iOS): a missing-items pass that's due runs once the sync lane is empty
        if (path == null) firstSync.schedulePassIfNeeded()
    }

    /** Suspends until no `fetch_contents` task for [taskKey] remains in the queue (deleted on completion). */
    private suspend fun awaitFetchContentsDone(taskKey: String) {
        syncTaskRepository.getAllTasks()
            .first { tasks ->
                tasks.none { it.jobType == SyncTaskFactory.JOB_FETCH_CONTENTS && it.taskID == taskKey }
            }
    }

    // One shared task-queue observation for every library row: each row's state flow combines against
    // this StateFlow instead of opening its own DB observer.
    private val downloadTasks: StateFlow<List<com.tortugapower.audiobookplayer.database.entities.SyncTaskEntity>> =
        syncTaskRepository.getAllTasks()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * Aggregate download state for one library row — the same `:core` derivation Wear uses
     * ([OfflineDownloadManager.itemDownloadState]), computed off the main thread so the row composable
     * only collects state and never touches the disk. Task-based (not byte-progress-based): a row reads
     * "downloading" from the moment of the tap and flips back the moment its tasks are deleted
     * (completion, cancel, or terminal failure). The live ring fraction is derived in the UI from
     * [com.tortugapower.audiobookplayer.logic.ItemDownloadState.inFlightUuids] +
     * SyncStatusManager.taskProgress — pure math, no disk.
     */
    fun itemDownloadStateFlow(item: LibraryItemEntity): Flow<com.tortugapower.audiobookplayer.logic.ItemDownloadState> =
        combine(downloadUnitsFlow(item), downloadTasks) { units, tasks ->
            OfflineDownloadManager.itemDownloadState(appContext, item, units, tasks)
        }.flowOn(ioDispatcher)

    /**
     * The BOOK files behind [item] (itself for a BOOK; its children for a BOUND), as a reactive Room flow.
     * Reactive on purpose: right after sign-in a BOUND row can compose before `fetch_contents` has inserted
     * its sub-books — a one-shot query would come back empty and leave the row blind to its own download
     * (no ring, stale cloud icon) forever. A flow re-emits when the rows land.
     */
    fun downloadUnitsFlow(item: LibraryItemEntity): Flow<List<LibraryItemEntity>> = when (item.type) {
        ItemType.BOOK -> flowOf(listOf(item))
        ItemType.BOUND -> item.relativePath?.let { path ->
            repository.getItemsInPath(path).map { children -> children.filter { it.type == ItemType.BOOK } }
        } ?: flowOf(emptyList())
        else -> flowOf(emptyList())
    }

    /**
     * Download [item] for offline via the shared `:core` orchestration (same path as Wear): fans a BOUND
     * book out into its BOOK files, skips already-local/queued files and refreshes expiring presigned URLs.
     * The sync engine picks the queued tasks up.
     */
    fun startDownload(item: LibraryItemEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            OfflineDownloadManager.startDownload(appContext, repository, syncTaskRepository, item)
        }
    }

    /** Cancel an in-flight download (iOS parity: the options dialog's "Cancel download"). */
    fun cancelDownload(item: LibraryItemEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            OfflineDownloadManager.cancelDownload(appContext, repository, syncTaskRepository, item)
        }
    }

    /**
     * iOS parity ("Jump to start", `handleResetPlaybackPosition`): reset every selected item's
     * progress WITHOUT starting playback; if one of them is currently loaded, pause and seek to 0
     * so the player UI reflects the reset immediately.
     */
    fun jumpToStart(items: List<LibraryItemEntity>) {
        viewModelScope.launch {
            items.forEach { repository.updateItemProgress(it.uuid, 0.0, false) }
            val current = com.tortugapower.audiobookplayer.logic.PlaybackManager.currentItem.value
            if (current != null && items.any { it.uuid == current.uuid }) {
                com.tortugapower.audiobookplayer.logic.PlaybackManager.pause()
                com.tortugapower.audiobookplayer.logic.PlaybackManager.seekTo(0L)
            }
        }
    }

    private val itemsCache = mutableMapOf<String?, StateFlow<List<LibraryItemEntity>>>()
    private val foldersCache = mutableMapOf<String?, StateFlow<List<LibraryItemEntity>>>()

    /**
     * Returns a path-specific StateFlow of items.
     * Tied to the path to ensure smooth transitions during folder navigation.
     */
    fun getItemsForPath(path: String?): StateFlow<List<LibraryItemEntity>> {
        return itemsCache.getOrPut(path) {
            val rawFlow = if (path == null) {
                repository.getRootItems()
            } else {
                repository.getItemsInPath(path)
            }
            // Order is a VIEW transform: while the level sorts automatically we order by the rule and
            // IGNORE orderRank (so a background fetch that rewrites ranks can't reorder the list or
            // jump the scroll); a custom level keeps the DAO's orderRank order.
            combine(rawFlow, effectiveSortFlow(path)) { items, sort ->
                when (sort) {
                    is EffectiveSort.Automatic -> sort.sortType.sorted(items)
                    EffectiveSort.Custom -> items
                }
            }
            // The splash gate flips on the COMBINED output — Room alone isn't enough now that the
            // visible list also waits on the DataStore sort read; gating upstream let the splash
            // lift onto the emptyList seed when Room won the cold-start race. Still upstream of
            // stateIn, so an empty first load (== the seed, which stateIn would conflate away for
            // subscribers) does open the gate.
            .onEach { if (path == null) _isReady.value = true }
            .flowOn(ioDispatcher) // locale-aware sort is O(n log n) CPU — keep it off the main thread
            .stateIn(
                scope = viewModelScope,
                // Root stays hot for the app's lifetime: it feeds the splash-hold gate below and the main
                // tab; per-folder flows keep the subscriber-driven lifecycle.
                started = if (path == null) SharingStarted.Eagerly else SharingStarted.WhileSubscribed(5000),
                initialValue = emptyList()
            )
        }
    }

    private val _isReady = MutableStateFlow(false)

    /**
     * True once the first local root-library load is in hand — gates the OS splash
     * (MainActivity's setKeepOnScreenCondition) so the library never flashes its empty state on a cold
     * start. Deliberately fed by the SAME cached StateFlow the library screen collects (see
     * [getItemsForPath]): when the splash lifts, that flow's `.value` already holds the real list, so the
     * first composed frame shows data — a separate repository flow could open the gate before the UI's
     * own flow has populated. Local only — it does NOT wait on network sync.
     */
    val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    init {
        // Materialize the root cache entry at construction (it's Eagerly shared) so the load starts —
        // and the gate can open — while the splash is still up, independent of composition timing.
        getItemsForPath(null)
        // Pull synced sort preferences for each level as it's visited (debounced), starting at root.
        viewModelScope.launch { _currentPath.collect { maybePullPreferences() } }
    }

    /**
     * Returns a path-specific StateFlow of folders.
     */
    fun getFoldersForPath(path: String?): StateFlow<List<LibraryItemEntity>> {
        return foldersCache.getOrPut(path) {
            repository.getFoldersInPath(path).stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = emptyList()
            )
        }
    }

    fun navigateTo(path: String) {
        _currentPath.value = path
    }

    fun navigateBack(): Boolean {
        val current = _currentPath.value ?: return false
        val lastSlash = current.lastIndexOf('/')
        _currentPath.value = if (lastSlash == -1) null else current.substring(0, lastSlash)
        return true
    }

    fun deleteItem(context: android.content.Context, item: LibraryItemEntity) {
        viewModelScope.launch {
            // iOS parity (handleDelete): deleting what's playing stops the player BEFORE the file
            // goes away. Also covers the playing item living inside a deleted folder.
            stopPlaybackIfInside(listOf(item))
            repository.deleteItemWithFile(context, item)
        }
    }

    fun deleteSelectedItems(context: android.content.Context, items: List<LibraryItemEntity>) {
        viewModelScope.launch {
            stopPlaybackIfInside(items)
            repository.deleteItemsWithFiles(context, items)
        }
    }

    fun createFolder(name: String) {
        viewModelScope.launch {
            val path = _currentPath.value
            val relativePath = if (path == null) name else "$path/$name"
            
            // Get current max order rank in target folder
            val db = com.tortugapower.audiobookplayer.database.AppDatabase.getDatabase(appContext)
            val libraryDao = db.libraryDao()
            val currentMaxRank = if (path == null) libraryDao.getMaxRootOrderRank() 
                                else libraryDao.getMaxPathOrderRank(path)

            val newFolder = LibraryItemEntity(
                uuid = java.util.UUID.randomUUID().toString(),
                title = name,
                relativePath = relativePath,
                type = ItemType.FOLDER,
                orderRank = (currentMaxRank ?: -1) + 1
            )
            repository.saveItem(newFolder)
        }
    }

    /**
     * The post-import prompt's "Library": a batch imported inside a folder moves to the library root
     * (iOS parity: ItemListViewModel.importIntoLibrary). At the root there's nothing to move.
     */
    fun moveImportToLibrary(context: android.content.Context, completion: com.tortugapower.audiobookplayer.logic.ImportCompletion) {
        if (completion.basePath != null) moveSelectedItems(context, completion.items, null)
    }

    fun moveSelectedItems(context: android.content.Context, items: List<LibraryItemEntity>, targetPath: String?) {
        viewModelScope.launch {
            reportNotMoved(repository.moveItems(context, items, targetPath))
        }
    }

    private val _itemsNotMoved = MutableStateFlow<Int?>(null)
    /** How many items of the last move stayed put because their name was taken at the destination. */
    val itemsNotMoved: StateFlow<Int?> = _itemsNotMoved.asStateFlow()

    fun clearItemsNotMoved() {
        _itemsNotMoved.value = null
    }

    private fun reportNotMoved(notMoved: List<LibraryItemEntity>) {
        if (notMoved.isNotEmpty()) _itemsNotMoved.value = notMoved.size
    }

    /**
     * Creates a folder under [basePath] (null = root) and moves [items] into it, sequentially in
     * one coroutine so the move can't race the folder insert (iOS parity:
     * ItemListViewModel.createFolder(with:items:) is one sequential operation). Used by the
     * post-import prompt's "New folder" option and the library Move dialog's "New Folder".
     */
    fun createFolderAndMoveItems(
        context: android.content.Context,
        name: String,
        items: List<LibraryItemEntity>,
        basePath: String?
    ) {
        viewModelScope.launch {
            val relativePath = if (basePath == null) name else "$basePath/$name"

            val db = com.tortugapower.audiobookplayer.database.AppDatabase.getDatabase(appContext)
            val libraryDao = db.libraryDao()
            val currentMaxRank = if (basePath == null) libraryDao.getMaxRootOrderRank()
                                 else libraryDao.getMaxPathOrderRank(basePath)

            val newFolder = LibraryItemEntity(
                uuid = java.util.UUID.randomUUID().toString(),
                title = name,
                relativePath = relativePath,
                type = ItemType.FOLDER,
                orderRank = (currentMaxRank ?: -1) + 1
            )
            repository.saveItem(newFolder)
            reportNotMoved(repository.moveItems(context, items, relativePath))
        }
    }

    // ---- Sort (view transform) ---------------------------------------------------------------

    // Nullable so unit tests without the app singleton (plain Application) degrade to unsorted/custom
    // rather than crashing. Present in the real app.
    private val sortManager: com.tortugapower.audiobookplayer.logic.sort.LibrarySortManager?
        get() = runCatching { BookPlayerApplication.instance.librarySortManager }.getOrNull()

    /** Effective sort of a location; [EffectiveSort.Custom] when unresolved or no manager (tests). */
    private fun effectiveSortFlow(path: String?): Flow<EffectiveSort> {
        val manager = sortManager ?: return flowOf(EffectiveSort.Custom)
        return manager.observeEffectiveSort(path)
    }

    /** The current location's effective sort rule (drives the Options sheet's active indicator). */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val effectiveSort: StateFlow<EffectiveSort> = _currentPath
        .flatMapLatest { effectiveSortFlow(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), EffectiveSort.Custom)

    /**
     * Whether the current location can hold a sort preference (false inside bound volumes and
     * not-yet-synced folders, where every sort write is a silent no-op) — the Options sheet
     * disables its sort controls instead of letting taps do nothing.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val sortLocationWritable: StateFlow<Boolean> = _currentPath
        // Not writable until a level resolves: it would otherwise keep the last level's answer meanwhile, and a drag
        // started then on a level whose order can't be saved would snap back.
        .transformLatest { path ->
            emit(false)
            emit(sortManager?.resolveLocation(path)?.isWritable ?: false)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /**
     * Pull synced preferences for the level being visited — debounced and skipped when we have an
     * unsynced preference push queued (mirrors the fetch_contents logic). Only when cloud sync is on.
     */
    private fun maybePullPreferences() {
        viewModelScope.launch(ioDispatcher) {
            if (repository.isCloudSyncActive()) {
                SyncTaskFactory.createFetchPreferencesTask(syncTaskRepository)
            }
        }
    }

    /** User picked a sort rule for the current location. */
    fun sortBy(sortType: SortType) {
        viewModelScope.launch { sortManager?.applySort(_currentPath.value, sortType) }
    }

    /** User explicitly chose "Custom": freeze the visible order into ranks, then flip to manual. */
    fun setCustomSort() {
        // ioDispatcher: setCustom may run the locale-aware collator sort (materializing an automatic
        // level's order) before persisting — keep that off the main thread, like the view transform.
        viewModelScope.launch(ioDispatcher) { sortManager?.setCustom(_currentPath.value) }
    }

    // ---- Library display prefs (Options sheet), synced across devices --------------------------

    // Nullable like sortManager: unit tests without the app singleton read the defaults and set nothing
    private val displayPreferences: com.tortugapower.audiobookplayer.logic.preferences.LibraryDisplayPreferences?
        get() = runCatching { BookPlayerApplication.instance.libraryDisplayPreferences }.getOrNull()

    val showProgressAsPercentage: StateFlow<Boolean> =
        (displayPreferences?.observeShowProgressAsPercentage() ?: flowOf(false))
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val showOriginalFileName: StateFlow<Boolean> =
        (displayPreferences?.observeShowOriginalFileName() ?: flowOf(false))
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setShowProgressAsPercentage(enabled: Boolean) {
        viewModelScope.launch { displayPreferences?.setShowProgressAsPercentage(enabled) }
    }

    fun setShowOriginalFileName(enabled: Boolean) {
        viewModelScope.launch { displayPreferences?.setShowOriginalFileName(enabled) }
    }

    /**
     * List, grid of cards, or grid of covers (Options sheet). Null until the stored choice is read, so the
     * screen never shows the list for a moment at launch before switching to a grid.
     */
    val libraryLayout: StateFlow<com.tortugapower.audiobookplayer.logic.LibraryLayout?> =
        (displayPreferences?.observeLayout() ?: flowOf(com.tortugapower.audiobookplayer.logic.LibraryLayout.LIST))
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun setLibraryLayout(layout: com.tortugapower.audiobookplayer.logic.LibraryLayout) {
        viewModelScope.launch { displayPreferences?.setLayout(layout) }
    }

    /** One-off reverse of the current order; flips the location to a custom (manual) order. */
    fun reverseOrder() {
        // ioDispatcher: reverseOrder computes the current (collator-sorted, when automatic) order
        // before reversing — keep that O(n log n) locale compare off the main thread.
        viewModelScope.launch(ioDispatcher) { sortManager?.reverseOrder(_currentPath.value) }
    }

    /**
     * Manual drag-and-drop reorder ([orderedUuids]: the level in its new order): persist the ranks and flip
     * the location to custom. No-op for a drop that changed nothing, and for a placeholder folder / bound
     * volume (an unresolved location can't be re-ranked). [onSaved] runs once the save is done, or has failed.
     */
    fun reorderItems(orderedUuids: List<String>, onSaved: () -> Unit = {}) {
        val path = _currentPath.value
        viewModelScope.launch {
            try {
                // One save at a time, in drop order; off the main thread, since it sorts the whole level.
                reorderLock.withLock {
                    withContext(ioDispatcher) { sortManager?.setCustomOrder(path, orderedUuids) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The screen goes back to the stored order.
                Log.w("LibraryViewModel", "Couldn't save a reorder", e)
            } finally {
                onSaved()
            }
        }
    }

    private val reorderLock = Mutex()

    fun combineToVolume(context: android.content.Context, items: List<LibraryItemEntity>, volumeName: String) {
        viewModelScope.launch {
            savePlaybackIfInside(items)
            // The stored rows: the list's own copies can be from before that save
            repository.combineToVolume(context, items.mapNotNull { repository.getItemById(it.uuid) }, volumeName)
            stopPlaybackIfInside(items)
        }
    }

    private val _boundConversionError =
        MutableStateFlow<com.tortugapower.audiobookplayer.repository.BoundConversionException.Reason?>(null)
    /** Set when a folder→volume conversion is rejected; the UI shows the iOS-parity error dialog. */
    val boundConversionError: StateFlow<com.tortugapower.audiobookplayer.repository.BoundConversionException.Reason?> =
        _boundConversionError.asStateFlow()

    fun clearBoundConversionError() {
        _boundConversionError.value = null
    }

    /**
     * iOS parity (LibraryOrganizer.convert, createFolder): converting the container that holds the playing
     * item, or the playing volume itself, invalidates the loaded timeline, so stop and unload it. So does
     * combining the playing book into a volume: it would play on as the book it was, and the volume wouldn't move.
     */
    private fun stopPlaybackIfInside(items: List<LibraryItemEntity>) {
        if (isLoadedInside(items)) {
            com.tortugapower.audiobookplayer.logic.PlaybackManager.stopAndUnloadCurrentItem(appContext)
        }
    }

    /** Before a volume is made: it starts where its books were left, the playing one included. */
    private suspend fun savePlaybackIfInside(items: List<LibraryItemEntity>) {
        if (isLoadedInside(items)) {
            com.tortugapower.audiobookplayer.logic.PlaybackManager.saveProgressNow(appContext)
        }
    }

    private fun isLoadedInside(items: List<LibraryItemEntity>): Boolean {
        val current = com.tortugapower.audiobookplayer.logic.PlaybackManager.currentItem.value ?: return false
        return items.any { container ->
            current.uuid == container.uuid ||
                container.relativePath?.let { path -> current.relativePath?.startsWith("$path/") } == true
        }
    }

    fun convertVolumesToFolders(items: List<LibraryItemEntity>) {
        viewModelScope.launch {
            repository.convertVolumesToFolders(items)
            stopPlaybackIfInside(items)
        }
    }

    fun convertFoldersToVolumes(context: android.content.Context, items: List<LibraryItemEntity>) {
        viewModelScope.launch {
            try {
                savePlaybackIfInside(items)
                repository.convertFoldersToVolumes(context, items)
                stopPlaybackIfInside(items)
            } catch (e: com.tortugapower.audiobookplayer.repository.BoundConversionException) {
                _boundConversionError.value = e.reason
            }
        }
    }

    fun updateItemDetails(item: LibraryItemEntity, newTitle: String, newAuthor: String) {
        val titleChanged = item.title != newTitle
        val authorChanged = item.author != newAuthor

        if (titleChanged || authorChanged) {
            viewModelScope.launch {
                // An edited copy: [item] is the library list's own, and changed in place the list would already hold
                // the new title, so the library's next emission would look unchanged and the card wouldn't redraw.
                repository.updateItemDetails(item.copy(title = newTitle, author = newAuthor))
            }
        }
    }

    /** iOS-parity "Delete folder only": contents move up into the folder's parent, folder row goes. */
    fun shallowDeleteFolder(context: android.content.Context, folder: LibraryItemEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.shallowDeleteFolder(context, folder)
            } catch (e: com.tortugapower.audiobookplayer.repository.NameTakenException) {
                _folderNotDeleted.value = e.count
            }
        }
    }

    private val _folderNotDeleted = MutableStateFlow<Int?>(null)
    /** Set when a folder-only delete was refused: how many of its items have names taken in its parent. */
    val folderNotDeleted: StateFlow<Int?> = _folderNotDeleted.asStateFlow()

    fun clearFolderNotDeleted() {
        _folderNotDeleted.value = null
    }

    fun resetItemProgress(uuid: String) {
        viewModelScope.launch {
            repository.updateItemProgress(uuid, 0.0, false)
        }
    }

    fun setFinishedStatus(items: List<LibraryItemEntity>, isFinished: Boolean) {
        viewModelScope.launch {
            items.forEach { item ->
                // A volume is marked on its own row, where its position is saved, as the player's Mark as finished does
                val books = repository.getPlayableItems(item)
                books.forEach { book ->
                    // The loaded book is where the player is, which the stored row can trail by a save's interval
                    val loaded = com.tortugapower.audiobookplayer.logic.PlaybackManager.currentItem.value
                        ?.takeIf { it.uuid == book.uuid }
                    val position = loaded?.let { com.tortugapower.audiobookplayer.logic.PlaybackManager.loadedPositionSeconds() }
                        ?: book.currentTime
                    // Overwriting a mid-book position here would also sync the lost position to the server.
                    val newTime = com.tortugapower.audiobookplayer.logic.FinishedPolicy.positionAfter(
                        isFinished, position, book.duration
                    )
                    val progress = com.tortugapower.audiobookplayer.logic.FinishedPolicy.progressAt(newTime, book.duration)
                    // The player's Mark as finished, as iOS has one markAsFinished for both: its columns and the
                    // finish's effects, on our server only; no play date, nothing to media servers
                    repository.updateItemFinished(book.copy(isFinished = isFinished, currentTime = newTime, percentCompleted = progress))
                    // The loaded book's copy in the player too, as the player's own does: its menu and its next save
                    // read it. Taken back to the start, the player goes there, paused as the player's own leaves it
                    // (an ended book still plays when ready, so the seek alone would start it), or its next play
                    // would finish it again.
                    if (loaded != null) {
                        loaded.isFinished = isFinished
                        loaded.currentTime = newTime
                        loaded.percentCompleted = progress
                        if (newTime != position) {
                            com.tortugapower.audiobookplayer.logic.PlaybackManager.seekTo((newTime * 1000).toLong())
                            com.tortugapower.audiobookplayer.logic.PlaybackManager.pause()
                        }
                    }
                }
            }
        }
    }

    suspend fun getExternalResource(itemUuid: String, provider: String): com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity? {
        return repository.getExternalResource(itemUuid, provider)
    }

    fun getExternalResourcesForBook(itemUuid: String): Flow<List<com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity>> {
        return repository.getExternalResourcesForBook(itemUuid)
    }

    fun saveHardcoverLink(itemUuid: String, bookId: String) {
        viewModelScope.launch {
            val connected = com.tortugapower.audiobookplayer.logic.HardcoverAccount.isConnected(appContext)
            val book = com.tortugapower.audiobookplayer.network.HardcoverService.getBook(bookId)
            // New links record the connected account (iOS parity); best effort, null offline.
            val hostId = if (connected) com.tortugapower.audiobookplayer.logic.HardcoverAccount.fetchConnectedUserId() else null
            val artworkUrl = book?.image?.url

            val entity = com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity(
                providerName = "hardcover",
                providerId = bookId,
                syncStatus = ExternalResourceEntity.STATUS_SYNCED,
                libraryItemUuid = itemUuid,
                hostId = hostId
            )
            repository.saveExternalResource(entity)

            val item = repository.getItemById(itemUuid)
            if (item != null) {
                if (item.artworkURL.isNullOrBlank() && !artworkUrl.isNullOrBlank()) {
                    val artworkDir = java.io.File(appContext.filesDir, "Artworks")
                    val fileName = "${java.util.UUID.randomUUID()}.jpg"
                    val destFile = java.io.File(artworkDir, fileName)
                    val success = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        if (!artworkDir.exists()) artworkDir.mkdirs()
                        com.tortugapower.audiobookplayer.logic.ArtworkManager.downloadAndSaveArtwork(appContext, artworkUrl, destFile)
                    }
                    if (success) {
                        item.artworkURL = destFile.absolutePath
                        repository.updateItemArtwork(item)
                    }
                }
                
                // Upload artwork if present (either existing or downloaded)
                if (!item.artworkURL.isNullOrBlank()) {
                    repository.updateArtworkSync(item)
                }
            }

            // Set book status as 'Want to Read' (status code 1) on Hardcover if preference is enabled
            val autoAdd = com.tortugapower.audiobookplayer.logic.HardcoverSettingsManager.getAutoAddToWantToRead(appContext).first()
            if (autoAdd && connected) {
                com.tortugapower.audiobookplayer.logic.SyncTaskFactory.createHardcoverUpdateStatusTask(
                    syncTaskRepository,
                    itemUuid,
                    1
                )
            }
        }
    }

    fun removeHardcoverLink(itemUuid: String) {
        viewModelScope.launch {
            repository.deleteExternalResource(itemUuid, "hardcover")
        }
    }

    // One artwork change at a time, as when they ran on the main thread: a removal tapped while a picked image is still
    // saving waits for it, and two picks don't both replace the same old artwork (leaving one new file behind)
    private val artworkLock = Mutex()

    fun updateArtwork(context: android.content.Context, item: LibraryItemEntity, imageUri: android.net.Uri?) {
        // ioDispatcher: decoding and writing the picked image, and deleting the old one, are disk work
        viewModelScope.launch(ioDispatcher) { artworkLock.withLock {
            if (imageUri == null) {
                val stored = storedForArtwork(item) ?: return@launch
                // Delete existing artwork
                com.tortugapower.audiobookplayer.logic.ArtworkManager.deleteArtwork(stored.artworkURL)
                stored.artworkURL = null
                repository.updateItemArtwork(stored)
            } else {
                // Process and save new artwork
                val artworkDir = java.io.File(context.filesDir, "Artworks")
                if (!artworkDir.exists()) artworkDir.mkdirs()
                
                val fileName = "${java.util.UUID.randomUUID()}.jpg"
                val destFile = java.io.File(artworkDir, fileName)
                
                // Compress and save
                val success = com.tortugapower.audiobookplayer.logic.ArtworkManager.compressAndSaveImage(context, imageUri, destFile)
                if (success) {
                    // The row as it is once the image is saved: an artwork set on it meanwhile is the file to delete
                    val stored = storedForArtwork(item) ?: run { destFile.delete(); return@launch }
                    // Delete old artwork if exists
                    com.tortugapower.audiobookplayer.logic.ArtworkManager.deleteArtwork(stored.artworkURL)
                    stored.artworkURL = destFile.absolutePath
                    
                    // Enqueue sync task for artwork (validation is inside repository)
                    repository.updateArtworkSync(stored)
                    repository.updateItemArtwork(stored)
                }
            }
        } }
    }

    fun deleteArtwork(item: LibraryItemEntity) {
        viewModelScope.launch(ioDispatcher) { artworkLock.withLock {
            val stored = storedForArtwork(item) ?: return@launch
            com.tortugapower.audiobookplayer.logic.ArtworkManager.deleteArtwork(stored.artworkURL)
            stored.artworkURL = null
            repository.updateItemArtwork(stored)
        } }
    }

    /**
     * The stored row an artwork change works on, not the sheet's [item]: that's the library list's own (changed in
     * place, the card wouldn't redraw), and an artwork set earlier from the same sheet is only on the stored row,
     * whose file the change must delete.
     */
    private suspend fun storedForArtwork(item: LibraryItemEntity): LibraryItemEntity? = repository.getItemById(item.uuid)

    companion object {
        /** Upper bound on how long the pull-to-refresh indicator waits for the fetch task to drain. */
        private const val REFRESH_TIMEOUT_MS = 30_000L
    }
}
