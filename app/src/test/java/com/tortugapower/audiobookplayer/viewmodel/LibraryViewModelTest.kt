package com.tortugapower.audiobookplayer.viewmodel

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.entities.BookmarkEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.database.entities.SyncTaskEntity
import com.tortugapower.audiobookplayer.database.entities.SyncTaskStatus
import com.tortugapower.audiobookplayer.logic.FirstSyncGate
import com.tortugapower.audiobookplayer.logic.FirstSyncResult
import com.tortugapower.audiobookplayer.logic.SyncTaskFactory
import com.tortugapower.audiobookplayer.repository.LibraryRepository
import com.tortugapower.audiobookplayer.repository.SyncTaskRepository
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Covers the cold-start gate: `isReady` stays false until the first local root-library query emits, so the
 * UI holds the launch-style loading screen instead of flashing the empty library. Mirrors the Wear-side
 * [com.tortugapower.audiobookplayer.wear.presentation.WearRootViewModel] gating tests.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LibraryViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    // getRootItems() is driven by an injected flow so a test can withhold the first emission (gate stays
    // not-ready) then release it; the rest are unused stubs.
    private class FakeLibraryRepository(
        private val rootItems: Flow<List<LibraryItemEntity>> = emptyFlow(),
    ) : LibraryRepository {
        // Reactive per-path children (drives downloadUnitsFlow for BOUND rows in tests).
        val itemsInPath = MutableStateFlow<List<LibraryItemEntity>>(emptyList())
        override fun getRootItems(): Flow<List<LibraryItemEntity>> = rootItems
        override fun getItemsInPath(path: String): Flow<List<LibraryItemEntity>> = itemsInPath
        override fun getFoldersInPath(path: String?): Flow<List<LibraryItemEntity>> = emptyFlow()
        override fun searchBooks(query: String): Flow<List<LibraryItemEntity>> = emptyFlow()
        override fun searchAllBooks(query: String): Flow<List<LibraryItemEntity>> = emptyFlow()
        override suspend fun isCloudSyncActive(): Boolean = false
        override fun getBookmarksForBook(bookUuid: String): Flow<List<BookmarkEntity>> = emptyFlow()
        override fun getChaptersForBook(bookUuid: String): Flow<List<com.tortugapower.audiobookplayer.database.entities.ChapterEntity>> = emptyFlow()
        override suspend fun insertChapters(chapters: List<com.tortugapower.audiobookplayer.database.entities.ChapterEntity>) {}
        override suspend fun replaceChaptersForBook(bookUuid: String, chapters: List<com.tortugapower.audiobookplayer.database.entities.ChapterEntity>) {}
        override fun getExternalResourcesForBook(itemUuid: String): Flow<List<ExternalResourceEntity>> = emptyFlow()
        override suspend fun getItemsInPathSync(path: String): List<LibraryItemEntity> = emptyList()
        // The stored rows, read back as fresh copies the way Room reads them
        val stored = mutableMapOf<String, LibraryItemEntity>()
        var onItemSaved: (LibraryItemEntity) -> Unit = {}
        // Yields after reading, as a database read does, so two changes can interleave
        var yieldOnRead = false
        override suspend fun getItemById(uuid: String): LibraryItemEntity? {
            val row = stored[uuid]?.copy()
            if (yieldOnRead) kotlinx.coroutines.yield()
            return row
        }
        override suspend fun getItemByPath(path: String): LibraryItemEntity? = null
        override suspend fun saveItem(item: LibraryItemEntity) {}
        override suspend fun updateItem(item: LibraryItemEntity) { onItemSaved(item) }
        override suspend fun setFoldersLastPlayDate(paths: List<String>, lastPlayDate: Long?) {}
        // Recorded so setFinishedStatus tests can assert the exact (uuid, time, finished) writes.
        val progressUpdates = mutableListOf<Triple<String, Double, Boolean>>()
        var descendantBooks: List<LibraryItemEntity> = emptyList()
        override suspend fun updateItemProgress(uuid: String, currentTime: Double, isFinished: Boolean) {
            progressUpdates += Triple(uuid, currentTime, isFinished)
        }
        override suspend fun getDescendantBooks(item: LibraryItemEntity): List<LibraryItemEntity> =
            if (item.type == ItemType.BOOK) listOf(item) else descendantBooks
        override suspend fun getPlayableItems(item: LibraryItemEntity): List<LibraryItemEntity> =
            if (item.type == ItemType.FOLDER) descendantBooks else listOf(item)
        // Mark as finished's writes, (uuid, time, finished, progress)
        val finishedWrites = mutableListOf<List<Any>>()
        override suspend fun updateItemFinished(item: LibraryItemEntity) {
            finishedWrites += listOf(item.uuid, item.currentTime, item.isFinished, item.percentCompleted)
        }
        override suspend fun deleteItemWithFile(context: android.content.Context, item: LibraryItemEntity) {}
        override suspend fun deleteItemsWithFiles(context: android.content.Context, items: List<LibraryItemEntity>) {}
        val moves = mutableListOf<Pair<List<String>, String?>>()
        // Items whose uuid is here aren't moved, as if their name were taken at the destination.
        val takenAtDestination = mutableSetOf<String>()
        override suspend fun moveItems(context: android.content.Context, items: List<LibraryItemEntity>, targetFolderPath: String?): List<LibraryItemEntity> {
            moves += items.map { it.uuid } to targetFolderPath
            return items.filter { it.uuid in takenAtDestination }
        }
        var combined: List<LibraryItemEntity> = emptyList()
        override suspend fun combineToVolume(context: android.content.Context, items: List<LibraryItemEntity>, volumeName: String) {
            combined = items
        }
        override suspend fun convertVolumesToFolders(items: List<LibraryItemEntity>) {}
        override suspend fun convertFoldersToVolumes(context: android.content.Context, items: List<LibraryItemEntity>) {}
        override suspend fun reorderItems(items: List<LibraryItemEntity>) {}
        override suspend fun updateArtworkSync(item: LibraryItemEntity) {}
        override suspend fun getBookmarkAtTime(bookUuid: String, time: Double): BookmarkEntity? = null
        override suspend fun addBookmark(bookmark: BookmarkEntity): Long? = 0L
        override suspend fun updateBookmark(bookmark: BookmarkEntity) {}
        override suspend fun deleteBookmark(bookmark: BookmarkEntity) {}
        override suspend fun syncBookmarksFromCloud(item: LibraryItemEntity): Boolean = false
        override suspend fun updateItemSpeed(uuid: String, speed: Double) {}
        override suspend fun getAdjacentItem(currentItemUuid: String, next: Boolean): LibraryItemEntity? = null
        override suspend fun resolveStreamingUrl(item: LibraryItemEntity): LibraryItemEntity = item
        override suspend fun externalStreamUrlFor(item: LibraryItemEntity): String? = null
        var refuseShallowDelete = false
        override suspend fun shallowDeleteFolder(context: android.content.Context, folder: LibraryItemEntity) {
            if (refuseShallowDelete) throw com.tortugapower.audiobookplayer.repository.NameTakenException(2)
        }
        override suspend fun resolveStreamingUrls(items: List<LibraryItemEntity>): List<LibraryItemEntity> = items
        override suspend fun getExternalResource(itemUuid: String, provider: String): ExternalResourceEntity? = null
        override suspend fun saveExternalResource(externalResource: ExternalResourceEntity) {}
        override suspend fun deleteExternalResource(itemUuid: String, provider: String) {}
    }

    // Stateful enough to exercise refresh(): saveTask/deleteTask mutate a reactive list, and the queue/
    // pending queries read from it (SyncTaskFactory.enqueue → saveTask; refresh awaits getAllTasks()).
    private class FakeSyncTaskRepository : SyncTaskRepository {
        val tasks = MutableStateFlow<List<SyncTaskEntity>>(emptyList())
        override fun getAllTasks(): Flow<List<SyncTaskEntity>> = tasks
        override suspend fun getPendingTasks(): List<SyncTaskEntity> = tasks.value
        override suspend fun getTasksByStatus(status: SyncTaskStatus): List<SyncTaskEntity> = tasks.value.filter { it.status == status }
        override suspend fun getTasksInQueueByStatus(queueKey: String, status: SyncTaskStatus): List<SyncTaskEntity> =
            tasks.value.filter { it.queueKey == queueKey && it.status == status }
        override suspend fun getActiveQueueKeys(): List<String> = tasks.value.map { it.queueKey }.distinct()
        override suspend fun saveTask(task: SyncTaskEntity) { tasks.update { it + task } }
        override suspend fun updateTask(task: SyncTaskEntity) { tasks.update { list -> list.map { if (it.id == task.id) task else it } } }
        override suspend fun deleteTask(task: SyncTaskEntity) { tasks.update { list -> list.filterNot { it.id == task.id } } }
        override suspend fun clearCompletedTasks() {}
        override suspend fun resetRunningTasks() {}
        override suspend fun deleteAllTasks() { tasks.value = emptyList() }
        override suspend fun getTaskById(id: String): SyncTaskEntity? = tasks.value.find { it.id == id }
        override suspend fun countActiveTasks(): Int = tasks.value.count { it.status == SyncTaskStatus.PENDING || it.status == SyncTaskStatus.RUNNING }
        override suspend fun countActiveTasksInQueue(queueKey: String): Int =
            tasks.value.count { it.queueKey == queueKey && (it.status == SyncTaskStatus.PENDING || it.status == SyncTaskStatus.RUNNING) }
        override suspend fun countQueuedTasksInQueue(queueKey: String): Int =
            tasks.value.count { it.queueKey == queueKey && (it.status == SyncTaskStatus.PENDING || it.status == SyncTaskStatus.RUNNING || it.pauseScope != null) }
        override suspend fun countPausedTasksInQueue(queueKey: String): Int =
            tasks.value.count { it.queueKey == queueKey && it.pauseScope != null }
        override suspend fun hasAccountPause(): Boolean = tasks.value.any { it.pauseScope == "ACCOUNT" }
        override suspend fun countActiveTasksByType(jobType: String): Int =
            tasks.value.count { it.jobType == jobType && (it.status == SyncTaskStatus.PENDING || it.status == SyncTaskStatus.RUNNING) }
        override suspend fun getPendingTaskByTypeAndTaskId(jobType: String, taskId: String): SyncTaskEntity? =
            tasks.value.find { it.jobType == jobType && it.taskID == taskId }
        override suspend fun migrateTaskUuid(oldUuid: String, newUuid: String) {}
    }

    /** Done by default: the screens behave as before the first sync existed */
    private class FakeFirstSync(var done: Boolean = true) : FirstSyncGate {
        var requested = 0
        var ran = 0
        override suspend fun hasRunFirstSync(): Boolean = done
        override fun request() { requested++ }
        override suspend fun run(): FirstSyncResult {
            ran++
            return FirstSyncResult.Done
        }
        var passesScheduled = 0
        override fun schedulePassIfNeeded() { passesScheduled++ }
    }

    private fun modelWith(
        rootItems: Flow<List<LibraryItemEntity>> = emptyFlow(),
        syncRepo: SyncTaskRepository = FakeSyncTaskRepository(),
        libraryRepo: FakeLibraryRepository = FakeLibraryRepository(rootItems),
        firstSync: FirstSyncGate = FakeFirstSync(),
    ) = LibraryViewModel(
        ApplicationProvider.getApplicationContext(),
        libraryRepo,
        syncRepo,
        firstSync,
        // Row-state derivation on the test dispatcher so runTest controls it.
        ioDispatcher = dispatcher,
    )

    // ---- Until this device's first sync has run, no listing may delete ----

    @Test fun refresh_atTheRootBeforeTheFirstSync_runsItInsteadOfAFetch() = runTest(dispatcher) {
        val syncRepo = FakeSyncTaskRepository()
        val firstSync = FakeFirstSync(done = false)
        val model = modelWith(syncRepo = syncRepo, firstSync = firstSync)

        model.refresh(syncEnabled = true)
        advanceUntilIdle()

        assertEquals(1, firstSync.ran)
        assertTrue(syncRepo.tasks.value.isEmpty())
        assertFalse(model.isRefreshing.value)
    }

    @Test fun refresh_inAFolderBeforeTheFirstSync_waitsForIt() = runTest(dispatcher) {
        val syncRepo = FakeSyncTaskRepository()
        val firstSync = FakeFirstSync(done = false)
        val model = modelWith(syncRepo = syncRepo, firstSync = firstSync)
        model.navigateTo("Shelf")

        model.refresh(syncEnabled = true)
        advanceUntilIdle()

        assertEquals(0, firstSync.ran)
        assertTrue(syncRepo.tasks.value.isEmpty())
    }

    /** A first sync that fails isn't asked again on every visit to the root: the root's listing throttle covers it */
    @Test fun fetchVisibleLevel_beforeTheFirstSync_startsItAtTheRootOnce_andSkipsFolders() = runTest(dispatcher) {
        val syncRepo = FakeSyncTaskRepository()
        val firstSync = FakeFirstSync(done = false)
        val model = modelWith(syncRepo = syncRepo, firstSync = firstSync)

        model.fetchVisibleLevel(null, syncEnabled = true)
        model.fetchVisibleLevel("Shelf", syncEnabled = true)
        model.fetchVisibleLevel(null, syncEnabled = true)

        assertEquals(1, firstSync.requested)
        assertTrue(syncRepo.tasks.value.isEmpty())
    }

    @Test fun fetchVisibleLevel_afterTheFirstSync_queuesADeletingListing() = runTest(dispatcher) {
        val syncRepo = FakeSyncTaskRepository()
        val model = modelWith(syncRepo = syncRepo)

        model.fetchVisibleLevel("Shelf after first sync", syncEnabled = true)

        val fetch = syncRepo.tasks.value.single { it.jobType == SyncTaskFactory.JOB_FETCH_CONTENTS }
        assertTrue(fetch.payload.contains("\"canDelete\":true"))
    }

    @Test fun isReady_falseUntilRootLibraryEmits_thenTrue() = runTest(dispatcher) {
        val root = MutableSharedFlow<List<LibraryItemEntity>>(replay = 1)
        val model = modelWith(root)

        // Keep the WhileSubscribed-free (Eagerly) flow warm and let the eager collection start.
        backgroundScope.launch { model.isReady.collect {} }
        advanceUntilIdle()
        // Room hasn't emitted its first root query yet → gate closed.
        assertFalse(model.isReady.value)

        root.emit(emptyList())
        advanceUntilIdle()
        // First (even empty) emission means the local data is in hand → gate opens.
        assertTrue(model.isReady.value)
    }

    // Pull-to-refresh when sync is unavailable (FREE/PLUS) is a silent no-op, mirroring iOS's
    // `guard syncService.isActive`: no fetch enqueued, indicator clears.
    @Test fun refresh_syncDisabled_isNoOp() = runTest(dispatcher) {
        val syncRepo = FakeSyncTaskRepository()
        val model = modelWith(syncRepo = syncRepo)

        model.refresh(syncEnabled = false)
        advanceUntilIdle()

        assertTrue(syncRepo.tasks.value.isEmpty())
        assertFalse(model.isRefreshing.value)
    }

    // Happy path: a manual refresh force-enqueues a fetch-contents task and keeps the indicator up until
    // that task drains from the queue (tasks are deleted on completion).
    // runCurrent (not advanceUntilIdle) so the refresh()'s withTimeoutOrNull safety timeout isn't fast-forwarded.
    @Test fun refresh_enqueuesFetchThenClearsWhenTaskCompletes() = runTest(dispatcher) {
        val syncRepo = FakeSyncTaskRepository()
        val model = modelWith(syncRepo = syncRepo)

        model.refresh(syncEnabled = true)
        runCurrent()

        val fetch = syncRepo.tasks.value.singleOrNull { it.jobType == SyncTaskFactory.JOB_FETCH_CONTENTS }
        assertNotNull(fetch)
        assertTrue(model.isRefreshing.value)

        syncRepo.deleteTask(fetch!!)
        runCurrent()
        assertFalse(model.isRefreshing.value)
    }

    // iOS parity: don't refresh while sync-queue jobs are scheduled — signal busy and skip the fetch.
    @Test fun refresh_syncQueueBusy_signalsBusyAndSkipsFetch() = runTest(dispatcher) {
        val syncRepo = FakeSyncTaskRepository()
        syncRepo.saveTask(
            SyncTaskEntity(
                id = "t1", taskID = "root", queueKey = SyncTaskFactory.QUEUE_SYNC,
                jobType = "update", position = 0, payload = "{}",
            ),
        )
        val model = modelWith(syncRepo = syncRepo)

        val busy = mutableListOf<Boolean>()
        // UNDISPATCHED so the collector subscribes synchronously before refresh emits (SharedFlow, no replay).
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            model.syncTasksBusy.collect { busy += it }
        }

        model.refresh(syncEnabled = true)
        runCurrent()

        assertEquals("busy, not paused", listOf(false), busy)
        assertTrue(syncRepo.tasks.value.none { it.jobType == SyncTaskFactory.JOB_FETCH_CONTENTS })
        assertFalse(model.isRefreshing.value)
    }

    /** A parked sync task blocks the refresh too, and the note says sync is paused (iOS) */
    @Test fun refresh_withAParkedSyncTask_signalsPausedAndSkipsFetch() = runTest(dispatcher) {
        val syncRepo = FakeSyncTaskRepository()
        syncRepo.saveTask(
            SyncTaskEntity(
                id = "t1", taskID = "book", queueKey = SyncTaskFactory.QUEUE_SYNC, jobType = "move",
                position = 0, payload = "{}", status = SyncTaskStatus.FAILED, pauseScope = "LANE", errorCode = "item_not_found",
            ),
        )
        val model = modelWith(syncRepo = syncRepo)

        val busy = mutableListOf<Boolean>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            model.syncTasksBusy.collect { busy += it }
        }

        model.refresh(syncEnabled = true)
        runCurrent()

        assertEquals(listOf(true), busy)
        assertTrue(syncRepo.tasks.value.none { it.jobType == SyncTaskFactory.JOB_FETCH_CONTENTS })
    }

    /** An account pause in another lane holds the sync lane too: the refresh says paused, queues nothing */
    @Test fun refresh_underAnAccountPauseInAnotherLane_signalsPaused() = runTest(dispatcher) {
        val syncRepo = FakeSyncTaskRepository()
        syncRepo.saveTask(
            SyncTaskEntity(
                id = "pref", taskID = "library_sort:root", queueKey = SyncTaskFactory.QUEUE_PREFERENCES,
                jobType = SyncTaskFactory.JOB_UPLOAD_PREFERENCE, position = 0, payload = "{}",
                status = SyncTaskStatus.FAILED, pauseScope = "ACCOUNT", errorCode = "not_subscribed",
            ),
        )
        val model = modelWith(syncRepo = syncRepo)

        val busy = mutableListOf<Boolean>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            model.syncTasksBusy.collect { busy += it }
        }

        model.refresh(syncEnabled = true)
        runCurrent()

        assertEquals(listOf(true), busy)
        assertTrue(syncRepo.tasks.value.none { it.jobType == SyncTaskFactory.JOB_FETCH_CONTENTS })
        assertFalse(model.isRefreshing.value)
    }

    // Row download state end to end: only queued/running download tasks flip isDownloading — other job
    // types are ignored — and the state flips back the moment the task is deleted (completion/cancel),
    // at which point disk truth decides isLocal (partial-file rule: a file that exists while its task is
    // active is in-flight, not local).
    @Test fun itemDownloadStateFlow_tracksTaskQueueAndDiskTruth() = runTest(dispatcher) {
        val syncRepo = FakeSyncTaskRepository()
        val model = modelWith(syncRepo = syncRepo)
        val book = LibraryItemEntity(
            uuid = "book-1", title = "b", relativePath = "b.mp3", type = ItemType.BOOK, orderRank = 0,
        )
        // The file is on disk from the start: while its task is active it must NOT count as local.
        val processed = java.io.File(
            java.io.File(ApplicationProvider.getApplicationContext<Application>().filesDir, "Processed"),
            "b.mp3",
        ).apply { parentFile!!.mkdirs(); writeText("audio") }

        val states = mutableListOf<com.tortugapower.audiobookplayer.logic.ItemDownloadState>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            model.itemDownloadStateFlow(book).collect { states += it }
        }
        runCurrent()

        val download = SyncTaskEntity(
            id = "t1", taskID = "book-1", queueKey = SyncTaskFactory.QUEUE_FILE,
            jobType = SyncTaskFactory.JOB_DOWNLOAD_FILE, position = 0, payload = "{}",
        )
        syncRepo.saveTask(download)
        // An unrelated job type on the same uuid must not read as downloading.
        syncRepo.saveTask(
            SyncTaskEntity(
                id = "t2", taskID = "book-1", queueKey = SyncTaskFactory.QUEUE_SYNC,
                jobType = "update", position = 0, payload = "{}",
            ),
        )
        runCurrent()
        with(states.last()) {
            assertTrue(isDownloading)
            assertFalse(isLocal) // file exists but its task is active → in-flight, not local
            assertEquals(0, downloadedUnits)
            assertEquals(listOf("book-1"), inFlightUuids)
        }

        syncRepo.deleteTask(download)
        runCurrent()
        with(states.last()) {
            assertFalse(isDownloading) // the leftover "update" task is not a download task
            assertTrue(isLocal) // task gone + file on disk → downloaded
            assertEquals(1, downloadedUnits)
            assertTrue(inFlightUuids.isEmpty())
        }

        processed.delete()
    }

    // A BOUND row can compose before fetch_contents inserts its sub-books (fresh sign-in). The units flow
    // must re-emit when they land — a one-shot query would leave the row permanently blind to its download.
    @Test fun downloadUnitsFlow_boundReactsWhenChildrenArrive() = runTest(dispatcher) {
        val libraryRepo = FakeLibraryRepository()
        val model = modelWith(libraryRepo = libraryRepo)
        val bound = LibraryItemEntity(
            uuid = "bound-1", title = "002", relativePath = "002", type = ItemType.BOUND, orderRank = 0,
        )

        val emissions = mutableListOf<List<LibraryItemEntity>>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            model.downloadUnitsFlow(bound).collect { emissions += it }
        }
        runCurrent()
        assertTrue(emissions.last().isEmpty()) // composed before the children were fetched

        libraryRepo.itemsInPath.value = listOf(
            LibraryItemEntity(uuid = "b1", title = "002", relativePath = "002/002.mp3", type = ItemType.BOOK, orderRank = 0),
            LibraryItemEntity(uuid = "f1", title = "sub", relativePath = "002/sub", type = ItemType.FOLDER, orderRank = 1),
        )
        runCurrent()
        // Re-emits once the rows land; only the BOOK files count as download units.
        assertEquals(listOf("b1"), emissions.last().map { it.uuid })
    }

    // ---- An edit saves a changed row, never the library list's own item ----

    /** [repository] serving [items] at the root, re-read as fresh rows after every save, the way Room re-queries */
    private fun servingRoot(repository: FakeLibraryRepository, root: MutableStateFlow<List<LibraryItemEntity>>, vararg items: LibraryItemEntity) {
        items.forEach { repository.stored[it.uuid] = it }
        root.value = repository.stored.values.map { it.copy() }
        repository.onItemSaved = { saved ->
            repository.stored[saved.uuid] = saved.copy()
            root.value = repository.stored.values.map { it.copy() }
        }
    }

    private fun book(author: String? = "Old", artworkURL: String? = null) = LibraryItemEntity(
        uuid = "b1", title = "Book", author = author, relativePath = "Book.mp3", type = ItemType.BOOK, artworkURL = artworkURL,
    )

    // Changed in place, the list would already hold the edit, so the library's next emission would be dropped as
    // equal and the card would never redraw
    @Test fun updateItemDetails_theListGetsTheEditedRow_andItsOwnItemIsLeftAsItWas() = runTest(dispatcher) {
        val root = MutableStateFlow<List<LibraryItemEntity>>(emptyList())
        val libraryRepo = FakeLibraryRepository(root)
        servingRoot(libraryRepo, root, book())
        val model = modelWith(libraryRepo = libraryRepo)
        val items = model.getItemsForPath(null)
        advanceUntilIdle()
        val shown = items.value.single()

        model.updateItemDetails(shown, "Book", "New")
        advanceUntilIdle()

        assertEquals("New", items.value.single().author)
        assertEquals("Old", shown.author)
    }

    @Test fun deleteArtwork_theListGetsTheChangedRow_andItsOwnItemIsLeftAsItWas() = runTest(dispatcher) {
        val root = MutableStateFlow<List<LibraryItemEntity>>(emptyList())
        val libraryRepo = FakeLibraryRepository(root)
        servingRoot(libraryRepo, root, book(artworkURL = "/Artworks/cover.jpg"))
        val model = modelWith(libraryRepo = libraryRepo)
        val items = model.getItemsForPath(null)
        advanceUntilIdle()
        val shown = items.value.single()

        model.deleteArtwork(shown)
        advanceUntilIdle()

        assertEquals(null, items.value.single().artworkURL)
        assertEquals("/Artworks/cover.jpg", shown.artworkURL)
    }

    // The sheet's item still holds the artwork it opened with; the one set since is only on the stored row, and
    // it's that file a removal must delete
    @Test fun deleteArtwork_deletesTheStoredArtworksFile() = runTest(dispatcher) {
        val root = MutableStateFlow<List<LibraryItemEntity>>(emptyList())
        val libraryRepo = FakeLibraryRepository(root)
        val setSince = java.io.File.createTempFile("artwork", ".jpg")
        servingRoot(libraryRepo, root, book(artworkURL = setSince.absolutePath))
        val model = modelWith(libraryRepo = libraryRepo)

        model.deleteArtwork(book(artworkURL = null))
        advanceUntilIdle()

        assertFalse(setSince.exists())
        assertEquals(null, libraryRepo.stored.getValue("b1").artworkURL)
    }

    // A new image: the stored row's artwork (set since the sheet opened) is the old file deleted, the row gets the new
    // image, and the list's own item is left as it was
    @Test fun updateArtwork_replacesTheStoredArtwork_andItsOwnItemIsLeftAsItWas() = runTest(dispatcher) {
        val root = MutableStateFlow<List<LibraryItemEntity>>(emptyList())
        val libraryRepo = FakeLibraryRepository(root)
        val setSince = java.io.File.createTempFile("artwork", ".jpg")
        servingRoot(libraryRepo, root, book(artworkURL = setSince.absolutePath))
        val model = modelWith(libraryRepo = libraryRepo)
        val shown = book(artworkURL = null)

        model.updateArtwork(ApplicationProvider.getApplicationContext(), shown, pickedImage())
        advanceUntilIdle()

        val newArtwork = libraryRepo.stored.getValue("b1").artworkURL
        assertFalse(setSince.exists())
        assertTrue(newArtwork != null && newArtwork != setSince.absolutePath && java.io.File(newArtwork).exists())
        assertEquals(null, shown.artworkURL)
    }

    /** A picked image: a real 8x8 PNG, for the artwork changes that decode and save one */
    private fun pickedImage(): android.net.Uri = android.net.Uri.fromFile(
        java.io.File.createTempFile("picked", ".png").apply {
            outputStream().use {
                android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    )

    // A removal tapped while a picked image is still saving waits for it: the new image is the file it deletes, and
    // none is left behind
    @Test fun aRemovalDuringAPick_waitsForIt_andLeavesNoFileBehind() = runTest(dispatcher) {
        val root = MutableStateFlow<List<LibraryItemEntity>>(emptyList())
        val libraryRepo = FakeLibraryRepository(root).apply { yieldOnRead = true }
        servingRoot(libraryRepo, root, book(artworkURL = null))
        val model = modelWith(libraryRepo = libraryRepo)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val artworkDir = java.io.File(context.filesDir, "Artworks")
        val before = artworkDir.listFiles()?.toSet() ?: emptySet()

        model.updateArtwork(context, book(artworkURL = null), pickedImage())
        model.deleteArtwork(book(artworkURL = null))
        advanceUntilIdle()

        assertEquals(null, libraryRepo.stored.getValue("b1").artworkURL)
        assertEquals(emptySet<java.io.File>(), (artworkDir.listFiles()?.toSet() ?: emptySet()) - before)
    }

    // Mark-as-finished (iOS parity, LibraryService.markAsFinished): finishing keeps each book's
    // listening position — isFinished alone drives the 100% display — and fans out over every
    // book and volume inside a folder.
    @Test
    fun setFinishedStatus_finish_keepsPositionForEveryDescendant() = runTest(dispatcher) {
        val libraryRepo = FakeLibraryRepository()
        val model = modelWith(libraryRepo = libraryRepo)
        val folder = LibraryItemEntity(uuid = "f1", title = "F", relativePath = "F", type = ItemType.FOLDER, orderRank = 0)
        libraryRepo.descendantBooks = listOf(
            LibraryItemEntity(uuid = "b1", title = "b1", relativePath = "F/1.mp3", type = ItemType.BOOK, orderRank = 0, duration = 3600.0, currentTime = 1800.0),
            LibraryItemEntity(uuid = "b2", title = "b2", relativePath = "F/2.mp3", type = ItemType.BOOK, orderRank = 1, duration = 3600.0, currentTime = 0.0),
        )

        model.setFinishedStatus(listOf(folder), isFinished = true)
        advanceUntilIdle()

        // Through the player's Mark as finished (iOS has one markAsFinished): no progress save
        assertEquals(
            // The position's share, as iOS stores a finished book's (its 100% shows from the flag)
            listOf(listOf("b1", 1800.0, true, 0.5), listOf("b2", 0.0, true, 0.0)),
            libraryRepo.finishedWrites,
        )
        assertTrue(libraryRepo.progressUpdates.isEmpty())
    }

    // A volume is marked on its own row, where its position is saved: marking its files instead lost the position.
    @Test
    fun setFinishedStatus_aVolume_isMarkedItself_andKeepsItsPosition() = runTest(dispatcher) {
        val libraryRepo = FakeLibraryRepository()
        val model = modelWith(libraryRepo = libraryRepo)
        val volume = LibraryItemEntity(
            uuid = "v1", title = "V", relativePath = "V", type = ItemType.BOUND, orderRank = 0, duration = 36_000.0, currentTime = 18_000.0
        )
        libraryRepo.descendantBooks = listOf(
            LibraryItemEntity(uuid = "b1", title = "b1", relativePath = "V/1.mp3", type = ItemType.BOOK, orderRank = 0, duration = 18_000.0),
        )

        model.setFinishedStatus(listOf(volume), isFinished = true)
        model.setFinishedStatus(listOf(volume), isFinished = false)
        advanceUntilIdle()

        assertEquals(
            listOf(listOf("v1", 18_000.0, true, 0.5), listOf("v1", 18_000.0, false, 0.5)),
            libraryRepo.finishedWrites,
        )
    }

    // The volume starts where its books were left, and the list's copies can be from before the player's last save.
    @Test
    fun combineToVolume_usesTheStoredPositions_inTheListsOrder() = runTest(dispatcher) {
        val libraryRepo = FakeLibraryRepository()
        val model = modelWith(libraryRepo = libraryRepo)
        val listed = listOf("b2", "b1").map {
            LibraryItemEntity(uuid = it, title = it, relativePath = "$it.mp3", type = ItemType.BOOK, orderRank = 0, currentTime = 10.0)
        }
        listed.forEach { libraryRepo.stored[it.uuid] = it.copy(currentTime = 20.0) }

        model.combineToVolume(ApplicationProvider.getApplicationContext<android.content.Context>(), listed, "Volume")
        advanceUntilIdle()

        assertEquals(listOf("b2" to 20.0, "b1" to 20.0), libraryRepo.combined.map { it.uuid to it.currentTime })
    }

    // Un-finishing rewinds to 0 ONLY when the book actually sits at the end; a mid-book position survives.
    @Test
    fun setFinishedStatus_unfinish_rewindsOnlyBooksAtTheEnd() = runTest(dispatcher) {
        val libraryRepo = FakeLibraryRepository()
        val model = modelWith(libraryRepo = libraryRepo)
        val folder = LibraryItemEntity(uuid = "f1", title = "F", relativePath = "F", type = ItemType.FOLDER, orderRank = 0)
        libraryRepo.descendantBooks = listOf(
            LibraryItemEntity(uuid = "b1", title = "b1", relativePath = "F/1.mp3", type = ItemType.BOOK, orderRank = 0, duration = 3600.0, currentTime = 3599.4), // at the end (ceil match)
            LibraryItemEntity(uuid = "b2", title = "b2", relativePath = "F/2.mp3", type = ItemType.BOOK, orderRank = 1, duration = 3600.0, currentTime = 1800.0),
        )

        model.setFinishedStatus(listOf(folder), isFinished = false)
        advanceUntilIdle()

        assertEquals(
            listOf(listOf("b1", 0.0, false, 0.0), listOf("b2", 1800.0, false, 0.5)),
            libraryRepo.finishedWrites,
        )
    }

    // iOS parity: imported inside a folder, the prompt's "Library" moves the batch to the root.
    @Test fun moveImportToLibrary_insideAFolder_movesTheBatchToTheRoot() = runTest(dispatcher) {
        val libraryRepo = FakeLibraryRepository()
        val model = modelWith(libraryRepo = libraryRepo)
        val items = listOf(LibraryItemEntity(uuid = "b1", title = "B", relativePath = "Shelf/B.m4b", type = ItemType.BOOK))

        model.moveImportToLibrary(ApplicationProvider.getApplicationContext(), com.tortugapower.audiobookplayer.logic.ImportCompletion(items, "B", basePath = "Shelf"))
        advanceUntilIdle()

        assertEquals(listOf(listOf("b1") to null), libraryRepo.moves)
    }

    @Test fun moveImportToLibrary_atTheRoot_movesNothing() = runTest(dispatcher) {
        val libraryRepo = FakeLibraryRepository()
        val model = modelWith(libraryRepo = libraryRepo)
        val items = listOf(LibraryItemEntity(uuid = "b1", title = "B", relativePath = "B.m4b", type = ItemType.BOOK))

        model.moveImportToLibrary(ApplicationProvider.getApplicationContext(), com.tortugapower.audiobookplayer.logic.ImportCompletion(items, "B", basePath = null))
        advanceUntilIdle()

        assertTrue(libraryRepo.moves.isEmpty())
    }

    // A move that left items where they were says how many, so the UI can tell the user.
    @Test fun moveSelectedItems_reportsTheItemsLeftWhereTheyWere() = runTest(dispatcher) {
        val libraryRepo = FakeLibraryRepository().apply { takenAtDestination += "b2" }
        val model = modelWith(libraryRepo = libraryRepo)
        val items = listOf(
            LibraryItemEntity(uuid = "b1", title = "A", relativePath = "Shelf/A.m4b", type = ItemType.BOOK),
            LibraryItemEntity(uuid = "b2", title = "B", relativePath = "Shelf/B.m4b", type = ItemType.BOOK),
        )

        model.moveSelectedItems(ApplicationProvider.getApplicationContext(), items, null)
        advanceUntilIdle()
        assertEquals(1, model.itemsNotMoved.value)

        model.clearItemsNotMoved()
        model.moveSelectedItems(ApplicationProvider.getApplicationContext(), items.take(1), null)
        advanceUntilIdle()
        assertEquals(null, model.itemsNotMoved.value)
    }

    // A refused folder-only delete says how many of its items clash, so the UI can tell the user.
    @Test fun shallowDeleteFolder_refused_reportsTheClashingItems() = runTest(dispatcher) {
        val libraryRepo = FakeLibraryRepository().apply { refuseShallowDelete = true }
        val model = modelWith(libraryRepo = libraryRepo)

        model.shallowDeleteFolder(ApplicationProvider.getApplicationContext(), LibraryItemEntity(uuid = "f", title = "Series", relativePath = "Series", type = ItemType.FOLDER))
        // The delete runs on Dispatchers.IO: wait for it.
        val deadline = System.currentTimeMillis() + 5_000
        while (model.folderNotDeleted.value == null && System.currentTimeMillis() < deadline) Thread.sleep(10)

        assertEquals(2, model.folderNotDeleted.value)
    }
}
