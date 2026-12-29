package com.tortugapower.audiobookplayer.logic

import androidx.test.core.app.ApplicationProvider
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.database.entities.SyncTaskEntity
import com.tortugapower.audiobookplayer.database.entities.SyncTaskStatus
import com.tortugapower.audiobookplayer.network.NetworkConstants
import com.tortugapower.audiobookplayer.repository.LibraryRepository
import com.tortugapower.audiobookplayer.repository.SyncTaskRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Covers [OfflineDownloadManager]'s enqueue/cancel/remove orchestration — the subtle cooperative-cancel
 * flag handling — against fake repositories (Robolectric supplies a real `filesDir` for the disk checks).
 */
@RunWith(RobolectricTestRunner::class)
class OfflineDownloadOrchestrationTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val uuid = "book-uuid"
    private val relativePath = "folder/book.m4b"

    private fun book() = LibraryItemEntity(
        uuid = uuid, title = "A Book", relativePath = relativePath, remoteURL = "https://x/f.m4b", type = ItemType.BOOK,
    )

    @Before fun setup() {
        SyncStatusManager.clearCancel(uuid)
        // Point the network layer at an unreachable URL so freshUrlFor's getRemoteFileURL fails fast and
        // falls back to the stored item — this suite covers enqueue/cancel orchestration, not the URL fetch.
        NetworkConstants.configure(baseUrl = "http://localhost:1/", googleClientId = "")
    }
    @After fun cleanup() {
        SyncStatusManager.clearCancel(uuid)
        OfflineDownloadManager.processedFile(context, relativePath).delete()
    }

    @Test fun `startDownload enqueues a not-local file and clears a stale cancel flag`() = runBlocking {
        SyncStatusManager.requestCancel(uuid) // stale flag from a prior cancel
        val syncRepo = FakeSyncTaskRepository()
        OfflineDownloadManager.startDownload(context, FakeLibraryRepository(), syncRepo, book())

        assertEquals(1, syncRepo.saved.size)
        assertEquals(uuid, syncRepo.saved.first().taskID)
        assertFalse("stale cancel flag must be cleared before enqueuing", SyncStatusManager.isCancelRequested(uuid))
    }

    @Test fun `startDownload skips an already-local file`() = runBlocking {
        OfflineDownloadManager.processedFile(context, relativePath).apply { parentFile?.mkdirs(); writeText("x") }
        val syncRepo = FakeSyncTaskRepository()
        OfflineDownloadManager.startDownload(context, FakeLibraryRepository(), syncRepo, book())
        assertTrue("already-local file must not be re-enqueued", syncRepo.saved.isEmpty())
    }

    @Test fun `startDownload skips a file already queued (dedup)`() = runBlocking {
        val syncRepo = FakeSyncTaskRepository(pending = downloadTask(SyncTaskStatus.PENDING))
        OfflineDownloadManager.startDownload(context, FakeLibraryRepository(), syncRepo, book())
        assertTrue("a queued file must not be enqueued twice", syncRepo.saved.isEmpty())
    }

    // The URL lookup takes network time between the dedup snapshot and the enqueue: a second tap meanwhile
    // must still see the first tap's task.
    @Test fun `a second tap during the first one's lookup doesn't queue the file twice`() = runBlocking {
        val syncRepo = FakeSyncTaskRepository()
        val repo = FakeLibraryRepository(lookupDelayMs = 200)

        listOf(
            launch { OfflineDownloadManager.startDownload(context, repo, syncRepo, book()) },
            launch { OfflineDownloadManager.startDownload(context, repo, syncRepo, book()) },
        ).joinAll()

        assertEquals(1, syncRepo.saved.size)
    }

    @Test fun `a slow lookup for one book doesn't hold up a tap on another`() = runBlocking {
        val syncRepo = FakeSyncTaskRepository()
        val repo = FakeLibraryRepository(lookupDelayMs = 500, slowUuids = setOf(uuid))
        val other = LibraryItemEntity(uuid = "other-uuid", title = "B", relativePath = "folder/other.m4b", type = ItemType.BOOK)

        val slow = launch { OfflineDownloadManager.startDownload(context, repo, syncRepo, book()) }
        kotlinx.coroutines.yield()
        OfflineDownloadManager.startDownload(context, repo, syncRepo, other)

        // The other book was queued while the slow lookup was still waiting.
        assertEquals(listOf("other-uuid"), syncRepo.saved.map { it.taskID })
        slow.join()
        assertEquals(listOf("other-uuid", uuid), syncRepo.saved.map { it.taskID })
    }

    @Test fun `cancelDownload deletes a PENDING task and requests cancel (covers the pending-to-running race)`() = runBlocking {
        val pending = downloadTask(SyncTaskStatus.PENDING)
        val syncRepo = FakeSyncTaskRepository(pending = pending)
        OfflineDownloadManager.cancelDownload(context, FakeLibraryRepository(), syncRepo, book())

        assertEquals(listOf(pending), syncRepo.deleted)
        // requestCancel is always set — if the task just flipped to RUNNING, its read loop still aborts.
        // A harmless leftover flag on a truly-pending file is cleared by the next startDownload.
        assertTrue(SyncStatusManager.isCancelRequested(uuid))
    }

    /** A download waiting out a retry kept its part for the next attempt, which won't come now */
    @Test fun `cancelDownload drops the part a pending download kept`() = runBlocking {
        val pending = downloadTask(SyncTaskStatus.PENDING)
        val part = DownloadParts.file(context, pending.id).apply { parentFile?.mkdirs(); writeText("partial") }

        OfflineDownloadManager.cancelDownload(context, FakeLibraryRepository(), FakeSyncTaskRepository(pending = pending), book())

        assertFalse(part.exists())
    }

    /** A running download drops its own part when it stops for the cancel: the run that's writing it is left alone */
    @Test fun `cancelDownload leaves a running download's part to it`() = runBlocking {
        val running = downloadTask(SyncTaskStatus.RUNNING)
        val part = DownloadParts.file(context, running.id).apply { parentFile?.mkdirs(); writeText("partial") }
        DownloadParts.writing += running.id
        try {
            OfflineDownloadManager.cancelDownload(context, FakeLibraryRepository(), FakeSyncTaskRepository(pending = null), book())

            assertTrue(part.exists())
        } finally {
            DownloadParts.writing -= running.id
        }
    }

    @Test fun `cancelDownload requests cooperative cancel for a running download`() = runBlocking {
        val syncRepo = FakeSyncTaskRepository(pending = null) // PENDING-only lookup → null means it's running
        OfflineDownloadManager.cancelDownload(context, FakeLibraryRepository(), syncRepo, book())

        assertTrue(syncRepo.deleted.isEmpty())
        assertTrue("running download must be cooperatively cancelled", SyncStatusManager.isCancelRequested(uuid))
    }

    // Whole-item progress aggregation (moved here from the Wear tests when the helper was hoisted to :core).

    @Test fun `bound download progress aggregates across files (0 to 50 to 100)`() {
        // 2-file bound book: first file half-done → 25%; first done + second half → 75%; both done → 100%.
        assertEquals(0.25f, OfflineDownloadManager.downloadProgressFraction(downloadedUnits = 0, totalUnits = 2, inProgressSum = 0.5), 0.0001f)
        assertEquals(0.75f, OfflineDownloadManager.downloadProgressFraction(downloadedUnits = 1, totalUnits = 2, inProgressSum = 0.5), 0.0001f)
        assertEquals(1.0f, OfflineDownloadManager.downloadProgressFraction(downloadedUnits = 2, totalUnits = 2, inProgressSum = 0.0), 0.0001f)
    }

    @Test fun `single-file download progress is its own fraction`() {
        assertEquals(0.3f, OfflineDownloadManager.downloadProgressFraction(downloadedUnits = 0, totalUnits = 1, inProgressSum = 0.3), 0.0001f)
    }

    @Test fun `download progress is zero for zero units`() {
        assertEquals(0f, OfflineDownloadManager.downloadProgressFraction(downloadedUnits = 0, totalUnits = 0, inProgressSum = 0.0), 0.0001f)
    }

    @Test fun `a partially-written file with an active task does not count as downloaded`() {
        // The processor streams into the final path, so the file "exists" from the first byte — counting it
        // would add a whole unit AND its live fraction (a 2-file bound's ring would fill once per file).
        assertFalse(OfflineDownloadManager.unitDownloaded(fileExists = true, taskActive = true))
        assertTrue(OfflineDownloadManager.unitDownloaded(fileExists = true, taskActive = false))
        assertFalse(OfflineDownloadManager.unitDownloaded(fileExists = false, taskActive = false))
        assertFalse(OfflineDownloadManager.unitDownloaded(fileExists = false, taskActive = true))
    }

    private fun downloadTask(status: SyncTaskStatus) = SyncTaskEntity(
        id = "row-$uuid", taskID = uuid, queueKey = SyncTaskFactory.QUEUE_FILE,
        jobType = SyncTaskFactory.JOB_DOWNLOAD_FILE, position = 0, payload = "{}", status = status,
    )
}

/** Records saved/deleted tasks; returns a preset PENDING task for the download-type lookup. */
private class FakeSyncTaskRepository(private val pending: SyncTaskEntity? = null) : SyncTaskRepository {
    val saved = mutableListOf<SyncTaskEntity>()
    val deleted = mutableListOf<SyncTaskEntity>()
    override suspend fun saveTask(task: SyncTaskEntity) { saved += task }
    override suspend fun deleteTask(task: SyncTaskEntity) { deleted += task }
    override suspend fun getPendingTaskByTypeAndTaskId(jobType: String, taskId: String): SyncTaskEntity? = pending
    override suspend fun taskRowIds(jobType: String): Set<String> =
        (listOfNotNull(pending) + saved - deleted.toSet()).filter { it.jobType == jobType }.mapTo(mutableSetOf()) { it.id }
    override fun getAllTasks(): Flow<List<SyncTaskEntity>> = flowOf(listOfNotNull(pending) + saved)
    override suspend fun getPendingTasks(): List<SyncTaskEntity> = error("unused")
    override suspend fun getTasksByStatus(status: SyncTaskStatus): List<SyncTaskEntity> = error("unused")
    override suspend fun getTasksInQueueByStatus(queueKey: String, status: SyncTaskStatus): List<SyncTaskEntity> = error("unused")
    override suspend fun getActiveQueueKeys(): List<String> = error("unused")
    override suspend fun updateTask(task: SyncTaskEntity) = error("unused")
    override suspend fun clearCompletedTasks() = error("unused")
    override suspend fun resetRunningTasks() = error("unused")
    override suspend fun deleteAllTasks() = error("unused")
    override suspend fun getTaskById(id: String): SyncTaskEntity? = error("unused")
    override suspend fun countActiveTasks(): Int = error("unused")
    override suspend fun countActiveTasksInQueue(queueKey: String): Int = error("unused")
    override suspend fun countActiveTasksByType(jobType: String): Int = error("unused")
    override suspend fun migrateTaskUuid(oldUuid: String, newUuid: String) = error("unused")
}

/** Identity resolveStreamingUrl (BOOK downloadUnits never touches the other methods). */
private class FakeLibraryRepository(private val lookupDelayMs: Long = 0, private val slowUuids: Set<String>? = null) : LibraryRepository {
    override suspend fun resolveStreamingUrl(item: LibraryItemEntity): LibraryItemEntity = item
    override suspend fun externalStreamUrlFor(item: LibraryItemEntity): String? = null
    override suspend fun externalStreamUrlsFor(items: List<LibraryItemEntity>, onLookup: ((MediaServerStreams.Lookup) -> Unit)?): Map<String, String> {
        if (slowUuids == null || items.any { it.uuid in slowUuids }) kotlinx.coroutines.delay(lookupDelayMs)
        return emptyMap()
    }
    override suspend fun shallowDeleteFolder(context: android.content.Context, folder: LibraryItemEntity) = error("unused")
    override suspend fun getItemsInPathSync(path: String): List<LibraryItemEntity> = emptyList()
    override fun getRootItems() = error("unused")
    override fun getItemsInPath(path: String) = error("unused")
    override suspend fun getItemById(uuid: String): LibraryItemEntity? = error("unused")
    override suspend fun getItemByPath(path: String): LibraryItemEntity? = error("unused")
    override fun getFoldersInPath(path: String?) = error("unused")
    override fun searchBooks(query: String) = error("unused")
    override fun searchAllBooks(query: String) = error("unused")
    override suspend fun isCloudSyncActive(): Boolean = error("unused")
    override suspend fun saveItem(item: LibraryItemEntity) = error("unused")
    override suspend fun updateItem(item: LibraryItemEntity) = error("unused")
    override suspend fun setFoldersLastPlayDate(paths: List<String>, lastPlayDate: Long?) = error("unused")
    override suspend fun updateItemProgress(uuid: String, currentTime: Double, isFinished: Boolean) = error("unused")
    override suspend fun deleteItemWithFile(context: android.content.Context, item: LibraryItemEntity) = error("unused")
    override suspend fun deleteItemsWithFiles(context: android.content.Context, items: List<LibraryItemEntity>) = error("unused")
    override suspend fun moveItems(context: android.content.Context, items: List<LibraryItemEntity>, targetFolderPath: String?) = error("unused")
    override suspend fun combineToVolume(context: android.content.Context, items: List<LibraryItemEntity>, volumeName: String) = error("unused")
    override suspend fun convertVolumesToFolders(items: List<LibraryItemEntity>) = error("unused")
    override suspend fun convertFoldersToVolumes(context: android.content.Context, items: List<LibraryItemEntity>) = error("unused")
    override suspend fun reorderItems(items: List<LibraryItemEntity>) = error("unused")
    override suspend fun updateArtworkSync(item: LibraryItemEntity) = error("unused")
    override fun getBookmarksForBook(bookUuid: String) = error("unused")
    override suspend fun getBookmarkAtTime(bookUuid: String, time: Double): com.tortugapower.audiobookplayer.database.entities.BookmarkEntity? = error("unused")
    override suspend fun addBookmark(bookmark: com.tortugapower.audiobookplayer.database.entities.BookmarkEntity): Long? = error("unused")
    override suspend fun updateBookmark(bookmark: com.tortugapower.audiobookplayer.database.entities.BookmarkEntity) = error("unused")
    override suspend fun deleteBookmark(bookmark: com.tortugapower.audiobookplayer.database.entities.BookmarkEntity) = error("unused")
    override suspend fun syncBookmarksFromCloud(item: LibraryItemEntity): Boolean = error("unused")
    override suspend fun updateItemSpeed(uuid: String, speed: Double) = error("unused")
    override fun getChaptersForBook(bookUuid: String) = error("unused")
    override suspend fun insertChapters(chapters: List<com.tortugapower.audiobookplayer.database.entities.ChapterEntity>) = error("unused")
    override suspend fun replaceChaptersForBook(bookUuid: String, chapters: List<com.tortugapower.audiobookplayer.database.entities.ChapterEntity>) = error("unused")
    override suspend fun getAdjacentItem(currentItemUuid: String, next: Boolean): LibraryItemEntity? = error("unused")
    override suspend fun getExternalResource(itemUuid: String, provider: String): com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity? = error("unused")
    override fun getExternalResourcesForBook(itemUuid: String) = error("unused")
    override suspend fun saveExternalResource(externalResource: com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity) = error("unused")
    override suspend fun deleteExternalResource(itemUuid: String, provider: String) = error("unused")
    override suspend fun resolveStreamingUrls(items: List<LibraryItemEntity>): List<LibraryItemEntity> = error("unused")
    override suspend fun getDescendantBooks(item: LibraryItemEntity): List<LibraryItemEntity> = error("unused")
    override suspend fun getPlayableItems(item: LibraryItemEntity): List<LibraryItemEntity> = error("unused")
}
