package com.tortugapower.audiobookplayer.repository

import com.tortugapower.audiobookplayer.database.entities.AccountEntity
import com.tortugapower.audiobookplayer.database.entities.AccountTier
import com.tortugapower.audiobookplayer.database.entities.BookmarkEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.database.entities.SyncTaskEntity
import com.tortugapower.audiobookplayer.database.entities.SyncTaskStatus
import com.tortugapower.audiobookplayer.logic.HardcoverProgressChanges
import com.tortugapower.audiobookplayer.logic.SyncTaskFactory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.yield
import com.tortugapower.audiobookplayer.logic.BookmarkSync
import com.tortugapower.audiobookplayer.model.SyncableBookmark
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncingLibraryRepositoryTest {

    private class FakeLibraryRepository : LibraryRepository {
        var savedResource: ExternalResourceEntity? = null
        var deletedUuid: String? = null
        var deletedProvider: String? = null
        var existingResource: ExternalResourceEntity? = null
        // Folder rows the move test looks up by path (the recomputed parents).
        val itemsByPath = mutableMapOf<String, LibraryItemEntity>()

        override fun getRootItems(): Flow<List<LibraryItemEntity>> = emptyFlow()
        override fun getItemsInPath(path: String): Flow<List<LibraryItemEntity>> = emptyFlow()
        override fun getFoldersInPath(path: String?): Flow<List<LibraryItemEntity>> = emptyFlow()
        override fun searchBooks(query: String): Flow<List<LibraryItemEntity>> = emptyFlow()
        override fun searchAllBooks(query: String): Flow<List<LibraryItemEntity>> = emptyFlow()
        override suspend fun isCloudSyncActive(): Boolean = false
        val bookmarks = mutableListOf<BookmarkEntity>()
        val addedBookmarks = mutableListOf<BookmarkEntity>()
        val updatedBookmarks = mutableListOf<BookmarkEntity>()
        var lastSpeed: Pair<String, Double>? = null
        // Hands back the rows read at the call, after a suspension: two merges can then interleave
        var yieldOnBookmarkRead = false
        override fun getBookmarksForBook(bookUuid: String): Flow<List<BookmarkEntity>> {
            val rows = bookmarks.toList()
            return if (yieldOnBookmarkRead) flow { yield(); emit(rows) } else flowOf(rows)
        }
        override fun getChaptersForBook(bookUuid: String): Flow<List<com.tortugapower.audiobookplayer.database.entities.ChapterEntity>> = emptyFlow()
        override suspend fun insertChapters(chapters: List<com.tortugapower.audiobookplayer.database.entities.ChapterEntity>) {}
        override suspend fun replaceChaptersForBook(bookUuid: String, chapters: List<com.tortugapower.audiobookplayer.database.entities.ChapterEntity>) {}
        var externalResources: List<ExternalResourceEntity> = emptyList()
        override fun getExternalResourcesForBook(itemUuid: String): Flow<List<ExternalResourceEntity>> =
            kotlinx.coroutines.flow.flowOf(externalResources)

        override suspend fun getItemsInPathSync(path: String): List<LibraryItemEntity> = emptyList()
        override suspend fun getItemById(uuid: String): LibraryItemEntity? = items[uuid] ?: itemById
        override suspend fun getItemByPath(path: String): LibraryItemEntity? = itemsByPath[path]
        override suspend fun saveItem(item: LibraryItemEntity) {}
        val updatedItems = mutableListOf<String>()
        override suspend fun updateItem(item: LibraryItemEntity) { updatedItems += item.uuid }
        val folderPlayDateWrites = mutableListOf<Pair<List<String>, Long?>>()
        override suspend fun setFoldersLastPlayDate(paths: List<String>, lastPlayDate: Long?) {
            folderPlayDateWrites += paths to lastPlayDate
        }
        val progressWrites = mutableListOf<Boolean>()
        override suspend fun updateItemProgress(uuid: String, currentTime: Double, isFinished: Boolean) { progressWrites += isFinished }
        override suspend fun deleteItemWithFile(context: android.content.Context, item: LibraryItemEntity) {}
        override suspend fun deleteItemsWithFiles(context: android.content.Context, items: List<LibraryItemEntity>) {}
        // Mirrors RoomLibraryRepository: mutates each item's relativePath IN PLACE — the move test pins
        // that SyncingLibraryRepository captures the source parents BEFORE this mutation loses them.
        // Items whose uuid is here stay put, as if their name were taken at the destination.
        val takenAtDestination = mutableSetOf<String>()
        override suspend fun moveItems(context: android.content.Context, items: List<LibraryItemEntity>, targetFolderPath: String?): List<LibraryItemEntity> {
            val (notMoved, moved) = items.partition { it.uuid in takenAtDestination }
            moved.forEach { item ->
                val fileName = item.relativePath?.substringAfterLast('/') ?: return@forEach
                item.relativePath = if (targetFolderPath == null) fileName else "$targetFolderPath/$fileName"
            }
            return notMoved
        }
        override suspend fun combineToVolume(context: android.content.Context, items: List<LibraryItemEntity>, volumeName: String) {}
        // As the Room repository does: the stored row converts, the caller's item is left as it was
        override suspend fun convertVolumesToFolders(items: List<LibraryItemEntity>) {
            items.forEach { item -> this.items[item.uuid]?.let { this.items[item.uuid] = it.copy(type = ItemType.FOLDER, lastPlayDate = null) } }
        }
        override suspend fun convertFoldersToVolumes(context: android.content.Context, items: List<LibraryItemEntity>) {
            items.forEach { item -> this.items[item.uuid]?.let { this.items[item.uuid] = it.copy(type = ItemType.BOUND) } }
        }
        override suspend fun reorderItems(items: List<LibraryItemEntity>) {}
        override suspend fun updateArtworkSync(item: LibraryItemEntity) {}
        override suspend fun getBookmarkAtTime(bookUuid: String, time: Double): BookmarkEntity? = null
        var addBookmarkResult: Long? = 0L          // null = the book is gone, nothing written
        var itemById: LibraryItemEntity? = null
        val items = mutableMapOf<String, LibraryItemEntity>()
        override suspend fun addBookmark(bookmark: BookmarkEntity): Long? {
            addedBookmarks += bookmark
            if (addBookmarkResult != null) bookmarks += bookmark
            return addBookmarkResult
        }
        override suspend fun updateBookmark(bookmark: BookmarkEntity) { updatedBookmarks += bookmark }
        override suspend fun deleteBookmark(bookmark: BookmarkEntity) {}
        override suspend fun syncBookmarksFromCloud(item: LibraryItemEntity): Boolean = false
        override suspend fun updateItemSpeed(uuid: String, speed: Double) {
            lastSpeed = uuid to speed
            itemById?.let { if (it.uuid == uuid) it.speed = speed }
            // As RoomLibraryRepository does: the parent folder takes it too
            items[uuid]?.let { item ->
                item.speed = speed
                itemsByPath[item.relativePath?.substringBeforeLast('/', "")]?.speed = speed
            }
        }
        override suspend fun getAdjacentItem(currentItemUuid: String, next: Boolean): LibraryItemEntity? = null
        override suspend fun resolveStreamingUrl(item: LibraryItemEntity): LibraryItemEntity = item
        override suspend fun externalStreamUrlFor(item: LibraryItemEntity): String? = null
        var refuseShallowDelete = false
        override suspend fun shallowDeleteFolder(context: android.content.Context, folder: LibraryItemEntity) {
            if (refuseShallowDelete) throw NameTakenException(1)
        }
        override suspend fun resolveStreamingUrls(items: List<LibraryItemEntity>): List<LibraryItemEntity> = items
        override suspend fun getDescendantBooks(item: LibraryItemEntity): List<LibraryItemEntity> = emptyList()
        override suspend fun getPlayableItems(item: LibraryItemEntity): List<LibraryItemEntity> = emptyList()

        override suspend fun getExternalResource(itemUuid: String, provider: String): ExternalResourceEntity? {
            return existingResource
        }

        override suspend fun saveExternalResource(externalResource: ExternalResourceEntity) {
            savedResource = externalResource
        }

        override suspend fun deleteExternalResource(itemUuid: String, provider: String) {
            deletedUuid = itemUuid
            deletedProvider = provider
            existingResource = null
        }
    }

    private class FakeSyncTaskRepository : SyncTaskRepository {
        val tasks = mutableListOf<SyncTaskEntity>()

        override fun getAllTasks(): Flow<List<SyncTaskEntity>> = emptyFlow()
        override suspend fun getPendingTasks(): List<SyncTaskEntity> = tasks
        override suspend fun getTasksByStatus(status: SyncTaskStatus): List<SyncTaskEntity> = emptyList()
        override suspend fun getTasksInQueueByStatus(queueKey: String, status: SyncTaskStatus): List<SyncTaskEntity> = emptyList()
        override suspend fun getActiveQueueKeys(): List<String> = emptyList()
        override suspend fun updateTask(task: SyncTaskEntity) {
            val i = tasks.indexOfFirst { it.id == task.id }
            if (i >= 0) tasks[i] = task
        }
        override suspend fun deleteTask(task: SyncTaskEntity) { tasks.removeAll { it.id == task.id } }
        override suspend fun clearCompletedTasks() {}
        override suspend fun resetRunningTasks() {}
        override suspend fun deleteAllTasks() {}
        override suspend fun getTaskById(id: String): SyncTaskEntity? = null
        override suspend fun countActiveTasks(): Int = tasks.size
        var activeInSyncQueue = 0
        override suspend fun countActiveTasksInQueue(queueKey: String): Int =
            if (queueKey == SyncTaskFactory.QUEUE_SYNC) activeInSyncQueue else 0
        var parkedInSyncQueue = 0
        override suspend fun countQueuedTasksInQueue(queueKey: String): Int =
            countActiveTasksInQueue(queueKey) + if (queueKey == SyncTaskFactory.QUEUE_SYNC) parkedInSyncQueue else 0
        var accountPause = false
        override suspend fun hasAccountPause(): Boolean = accountPause
        override suspend fun countActiveTasksByType(jobType: String): Int = 0
        override suspend fun migrateTaskUuid(oldUuid: String, newUuid: String) {}

        override suspend fun saveTask(task: SyncTaskEntity) {
            tasks.add(task)
        }

        override suspend fun getPendingTaskByTypeAndTaskId(jobType: String, taskId: String): SyncTaskEntity? {
            return tasks.find { it.jobType == jobType && it.taskID == taskId }
        }
    }

    private class FakeAccountRepository(var currentTier: AccountTier = AccountTier.FREE) : AccountRepository {
        override fun getAccountFlow(): Flow<AccountEntity?> = emptyFlow()
        override suspend fun getAccount(): AccountEntity? {
            return AccountEntity(id = "user123", email = "test@example.com", apiToken = "token123", tier = currentTier)
        }
        override suspend fun saveAccount(account: AccountEntity) {}
        override suspend fun deleteAccount() {}
    }

    @Test
    fun isCloudSyncActive_trueOnlyForSubscribedTiers() = runBlocking {
        val delegate = FakeLibraryRepository()
        val syncTaskRepository = FakeSyncTaskRepository()
        fun repoFor(tier: AccountTier) =
            SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(tier))

        // Subscribed tiers (cloud sync) gate the on-play offloaded-bound sub-item insert.
        assertTrue(repoFor(AccountTier.PRO).isCloudSyncActive())
        assertTrue(repoFor(AccountTier.LITE).isCloudSyncActive())
        assertFalse(repoFor(AccountTier.FREE).isCloudSyncActive())
        assertFalse(repoFor(AccountTier.PLUS).isCloudSyncActive())
    }

    // An item left where it was (its name taken at the destination) didn't move: the server must not move it.
    @Test
    fun moveItems_anItemThatStaysPut_getsNoMoveTask() = runBlocking {
        val delegate = FakeLibraryRepository().apply { takenAtDestination += "stays" }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))
        val moves = LibraryItemEntity(uuid = "moves", title = "A", relativePath = "Shelf/A.m4b", type = ItemType.BOOK)
        val stays = LibraryItemEntity(uuid = "stays", title = "B", relativePath = "Shelf/B.m4b", type = ItemType.BOOK)

        val notMoved = repository.moveItems(android.content.ContextWrapper(null), listOf(moves, stays), null)

        assertEquals(listOf("stays"), notMoved.map { it.uuid })
        val moveTasks = syncTaskRepository.tasks.filter { it.jobType == SyncTaskFactory.JOB_MOVE }
        assertEquals(1, moveTasks.size)
        assertTrue(moveTasks.single().payload.contains("\"moves\""))
    }

    // A refused folder-only delete changed nothing locally: the server must not do it either.
    @Test
    fun shallowDeleteFolder_refused_sendsNoTask() = runBlocking {
        val delegate = FakeLibraryRepository().apply { refuseShallowDelete = true }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))
        val folder = LibraryItemEntity(uuid = "f", title = "Series", relativePath = "Series", type = ItemType.FOLDER)

        assertTrue(runCatching { repository.shallowDeleteFolder(android.content.ContextWrapper(null), folder) }.exceptionOrNull() is NameTakenException)
        assertTrue(syncTaskRepository.tasks.isEmpty())
    }

    @Test
    fun testDeleteExternalResource_whenSubscribed_createsSyncTask() = runBlocking {
        val delegate = FakeLibraryRepository()
        val syncTaskRepository = FakeSyncTaskRepository()
        val accountRepository = FakeAccountRepository(AccountTier.PRO)

        val existing = ExternalResourceEntity(
            id = 1L,
            providerName = "hardcover",
            providerId = "999",
            syncStatus = "synced",
            libraryItemUuid = "book-uuid-1"
        )
        delegate.existingResource = existing

        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, accountRepository)
        repository.deleteExternalResource("book-uuid-1", "hardcover")

        assertEquals("book-uuid-1", delegate.deletedUuid)
        assertEquals("hardcover", delegate.deletedProvider)
        assertNull(delegate.existingResource)

        // Verify a sync task was created
        assertEquals(1, syncTaskRepository.tasks.size)
        val task = syncTaskRepository.tasks[0]
        assertEquals(SyncTaskFactory.JOB_DELETE_EXTERNAL_RESOURCE, task.jobType)
        assertTrue(task.payload.contains("book-uuid-1"))
        assertTrue(task.payload.contains("hardcover"))
        assertTrue(task.payload.contains("999"))
    }

    @Test
    fun testDeleteExternalResource_whenNotSubscribed_doesNotCreateSyncTask() = runBlocking {
        val delegate = FakeLibraryRepository()
        val syncTaskRepository = FakeSyncTaskRepository()
        val accountRepository = FakeAccountRepository(AccountTier.FREE)

        val existing = ExternalResourceEntity(
            id = 1L,
            providerName = "hardcover",
            providerId = "999",
            syncStatus = "synced",
            libraryItemUuid = "book-uuid-1"
        )
        delegate.existingResource = existing

        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, accountRepository)
        repository.deleteExternalResource("book-uuid-1", "hardcover")

        assertEquals("book-uuid-1", delegate.deletedUuid)
        assertEquals("hardcover", delegate.deletedProvider)
        assertNull(delegate.existingResource)

        // Verify NO sync task was created
        assertEquals(0, syncTaskRepository.tasks.size)
    }

    @Test
    fun testSaveExternalResource_whenChangingResource_whenSubscribed_createsDeleteAndUploadSyncTasks() = runBlocking {
        val delegate = FakeLibraryRepository()
        val syncTaskRepository = FakeSyncTaskRepository()
        val accountRepository = FakeAccountRepository(AccountTier.PRO)

        val existing = ExternalResourceEntity(
            id = 1L,
            providerName = "hardcover",
            providerId = "999",
            syncStatus = "synced",
            libraryItemUuid = "book-uuid-1"
        )
        delegate.existingResource = existing

        val newResource = ExternalResourceEntity(
            id = 0L,
            providerName = "hardcover",
            providerId = "888", // Changed providerId
            syncStatus = "synced",
            libraryItemUuid = "book-uuid-1"
        )

        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, accountRepository)
        repository.saveExternalResource(newResource)

        // Verify the existing resource was deleted first
        assertEquals("book-uuid-1", delegate.deletedUuid)
        assertEquals("hardcover", delegate.deletedProvider)

        // Verify new resource was saved
        assertEquals(newResource, delegate.savedResource)

        // Verify both delete and upload sync tasks were created
        assertEquals(2, syncTaskRepository.tasks.size)
        val deleteTasks = syncTaskRepository.tasks.filter { it.jobType == SyncTaskFactory.JOB_DELETE_EXTERNAL_RESOURCE }
        val uploadTasks = syncTaskRepository.tasks.filter { it.jobType == SyncTaskFactory.JOB_UPLOAD_EXTERNAL_RESOURCE }

        assertEquals(1, deleteTasks.size)
        assertEquals(1, uploadTasks.size)

        assertTrue(deleteTasks[0].payload.contains("999"))
        assertTrue(uploadTasks[0].payload.contains("888"))
    }

    // Moving must also push the recomputed parent-folder metadata (details = "N Files", duration) to the
    // server — iOS parity (rebuildFolderDetails → metadata publisher). The server never recomputes a
    // folder's stored details on a move, so without this push the next fetch_contents overwrites the local
    // count with the stale server one ("1 File" → "0 Files").
    @Test
    fun testMoveItems_pushesRecomputedParentFolderMetadataAfterMove() = runBlocking {
        val delegate = FakeLibraryRepository()
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        // Parent folders as the delegate would hold them AFTER its local recompute (updateParentFolders).
        delegate.itemsByPath["old"] = folder(uuid = "folder-old", path = "old", author = "0 Files")
        delegate.itemsByPath["dest"] = folder(uuid = "folder-dest", path = "dest", author = "1 File")
        val book = LibraryItemEntity(
            uuid = "book-1", title = "book", relativePath = "old/book.mp3",
            type = ItemType.BOOK, orderRank = 0,
        )

        repository.moveItems(android.content.ContextWrapper(null), listOf(book), "dest")

        val moves = syncTaskRepository.tasks.filter { it.jobType == SyncTaskFactory.JOB_MOVE }
        val updates = syncTaskRepository.tasks.filter { it.jobType == SyncTaskFactory.JOB_UPDATE }
        assertEquals(1, moves.size)
        // The MOVE lands first (QUEUE_SYNC is serial FIFO), so the server reparents before the updates.
        assertTrue(syncTaskRepository.tasks.indexOf(moves[0]) < updates.minOf { syncTaskRepository.tasks.indexOf(it) })
        // Both affected parents are pushed: the source folder (count dropped — captured BEFORE the
        // delegate mutates the item's relativePath in place) and the destination (count grew).
        assertEquals(setOf("folder-old", "folder-dest"), updates.map { it.taskID }.toSet())
        // The payload carries the recomputed count and duration, correcting the server's stored string.
        val destUpdate = updates.first { it.taskID == "folder-dest" }
        assertTrue(destUpdate.payload.contains("\"details\":\"1 File\""))
        assertTrue(destUpdate.payload.contains("\"duration\""))
    }

    // Deleting from a folder drops its count — the same server-side staleness as a move, so the delete
    // path must also push the recomputed parent metadata (after the DELETE task, serial queue).
    @Test
    fun testDeleteItems_pushesRecomputedParentFolderMetadata() = runBlocking {
        val delegate = FakeLibraryRepository()
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        delegate.itemsByPath["old"] = folder(uuid = "folder-old", path = "old", author = "0 Files")
        val book = LibraryItemEntity(
            uuid = "book-1", title = "book", relativePath = "old/book.mp3",
            type = ItemType.BOOK, orderRank = 0,
        )

        repository.deleteItemWithFile(android.content.ContextWrapper(null), book)

        val deletes = syncTaskRepository.tasks.filter { it.jobType == SyncTaskFactory.JOB_DELETE }
        val updates = syncTaskRepository.tasks.filter { it.jobType == SyncTaskFactory.JOB_UPDATE }
        assertEquals(1, deletes.size)
        assertEquals(listOf("folder-old"), updates.map { it.taskID })
        // DELETE lands on the server first (QUEUE_SYNC is serial FIFO), then the folder update.
        assertTrue(syncTaskRepository.tasks.indexOf(deletes[0]) < syncTaskRepository.tasks.indexOf(updates[0]))
    }

    // Moving to the library root has no destination folder — only the source parent gets the push.
    @Test
    fun testMoveItems_toRoot_pushesOnlySourceParent() = runBlocking {
        val delegate = FakeLibraryRepository()
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        delegate.itemsByPath["old"] = folder(uuid = "folder-old", path = "old", author = "0 Files")
        val book = LibraryItemEntity(
            uuid = "book-1", title = "book", relativePath = "old/book.mp3",
            type = ItemType.BOOK, orderRank = 0,
        )

        repository.moveItems(android.content.ContextWrapper(null), listOf(book), null)

        val updates = syncTaskRepository.tasks.filter { it.jobType == SyncTaskFactory.JOB_UPDATE }
        assertEquals(listOf("folder-old"), updates.map { it.taskID })
    }

    private fun folder(uuid: String, path: String, author: String) = LibraryItemEntity(
        uuid = uuid, title = path, author = author, relativePath = path,
        type = ItemType.FOLDER, orderRank = 0,
    )

    private fun book(uuid: String, path: String) = LibraryItemEntity(
        uuid = uuid, title = "Dune", author = null, duration = 0.0, currentTime = 0.0,
        percentCompleted = 0.0, relativePath = path, remoteURL = null, artworkURL = null,
        originalFileName = null, orderRank = 0, isFinished = false, lastPlayDate = null,
        parentFolderUuid = null, type = ItemType.BOOK
    )

    @Test
    fun addBookmark_bookGone_writesNothingAndSchedulesNoSync() = runBlocking {
        // ANDROID-BOOKPLAYER-23: the delegate reports the book vanished (null). No sync task may be
        // created for a bookmark that does not exist, and the caller must see null, not an id.
        val delegate = FakeLibraryRepository().apply { addBookmarkResult = null; itemById = book("gone", "gone.m4b") }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        val id = repository.addBookmark(BookmarkEntity(bookUuid = "gone", time = 12.0))

        assertNull(id)
        assertEquals(0, syncTaskRepository.tasks.size)
    }

    @Test
    fun addBookmark_bookExists_whenSubscribed_schedulesSetBookmark() = runBlocking {
        val delegate = FakeLibraryRepository().apply { addBookmarkResult = 7L; itemById = book("b1", "Dune.m4b") }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        val id = repository.addBookmark(BookmarkEntity(bookUuid = "b1", time = 12.0))

        assertEquals(7L, id)
        assertEquals(1, syncTaskRepository.tasks.size)
        assertEquals(SyncTaskFactory.JOB_SET_BOOKMARK, syncTaskRepository.tasks[0].jobType)
    }

    // MARK: - Per-book speed

    private fun speedBook(uuid: String = "book-1", path: String = "book.mp3") =
        LibraryItemEntity(uuid = uuid, title = "Book", relativePath = path, type = ItemType.BOOK)

    @Test
    fun updateItemSpeed_whenNotSubscribed_writesLocallyWithoutATask() = runBlocking {
        val delegate = FakeLibraryRepository().apply { itemById = speedBook() }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.FREE))

        repository.updateItemSpeed("book-1", 1.5)

        assertEquals("book-1" to 1.5, delegate.lastSpeed)
        assertEquals(0, syncTaskRepository.tasks.size)
    }

    @Test
    fun updateItemSpeed_whenSubscribed_queuesAnUpdateCarryingTheSpeed() = runBlocking {
        val delegate = FakeLibraryRepository().apply { itemById = speedBook() }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.LITE))

        repository.updateItemSpeed("book-1", 1.5)

        assertEquals("book-1" to 1.5, delegate.lastSpeed)
        assertEquals(1, syncTaskRepository.tasks.size)
        val task = syncTaskRepository.tasks[0]
        assertEquals(SyncTaskFactory.JOB_UPDATE, task.jobType)
        assertEquals("book-1", task.taskID)
        // The update snapshot is read back from the (now updated) row, so it carries the new speed.
        assertTrue(task.payload.contains("\"speed\":1.5"))
    }

    /** iOS LibraryService.updateBookSpeed: the folder takes the speed too, and both go up with it */
    @Test
    fun updateItemSpeed_whenSubscribed_queuesTheBookAndItsFolderWithTheSpeed() = runBlocking {
        val folder = LibraryItemEntity(uuid = "folder-1", title = "Folder", relativePath = "Folder", type = ItemType.FOLDER)
        val book = speedBook(path = "Folder/book.mp3")
        val delegate = FakeLibraryRepository().apply {
            items += mapOf(book.uuid to book, folder.uuid to folder)
            itemsByPath += mapOf("Folder/book.mp3" to book, "Folder" to folder)
        }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        repository.updateItemSpeed("book-1", 1.5)

        assertEquals(listOf("book-1", "folder-1"), syncTaskRepository.tasks.map { it.taskID })
        syncTaskRepository.tasks.forEach {
            assertEquals(SyncTaskFactory.JOB_UPDATE, it.jobType)
            assertTrue(it.payload.contains("\"speed\":1.5"))
        }
    }

    /** A progress tick must not send this device's speed: it would overwrite a newer one set on iOS */
    @Test
    fun updateItemProgress_whenSubscribed_leavesTheSpeedOut() = runBlocking {
        val delegate = FakeLibraryRepository().apply { itemById = speedBook().apply { speed = 1.5 } }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        repository.updateItemProgress("book-1", 42.0, false)

        assertTrue(syncTaskRepository.tasks.isNotEmpty())
        syncTaskRepository.tasks.forEach { assertFalse(it.payload.contains("\"speed\"")) }
    }

    // MARK: - What an update sends (iOS LibraryService's metadata sends: only what the change touched)

    private fun payloadKeys(task: SyncTaskEntity): Set<String> =
        com.google.gson.Gson().fromJson<Map<String, Any?>>(task.payload, object : com.google.gson.reflect.TypeToken<Map<String, Any?>>() {}.type).keys

    /** An artwork change, the back-filled cover above all: iOS sends no item update for one */
    @Test
    fun updateItem_savesLocallyWithoutATask() = runBlocking {
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(FakeLibraryRepository(), syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        repository.updateItemArtwork(speedBook().apply { artworkURL = "/covers/book-1.jpg" })
        repository.updateItem(speedBook().apply { artworkURL = null })

        assertEquals(0, syncTaskRepository.tasks.size)
    }

    @Test
    fun updateItemDetails_sendsTheTitleAndAuthorOnly() = runBlocking {
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(FakeLibraryRepository(), syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        repository.updateItemDetails(speedBook().apply { title = "Renamed"; author = "Someone"; currentTime = 42.0 })

        assertEquals(setOf("uuid", "relativePath", "title", "details"), payloadKeys(syncTaskRepository.tasks.single()))
    }

    /** A conversion sends the converted row's type and count: the delegate converts the stored row, not the caller's item */
    @Test
    fun convertVolumesToFolders_sendsTheConvertedRowsTypeAndCount() = runBlocking {
        val volume = folder(uuid = "volume-1", path = "Volume", author = "2").copy(type = ItemType.BOUND)
        val delegate = FakeLibraryRepository().apply { items += volume.uuid to volume.copy() }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        repository.convertVolumesToFolders(listOf(volume))

        val payload = com.google.gson.Gson().fromJson<Map<String, Any?>>(
            syncTaskRepository.tasks.single().payload, object : com.google.gson.reflect.TypeToken<Map<String, Any?>>() {}.type
        )
        assertEquals(ItemType.FOLDER.ordinal.toDouble(), (payload["type"] as Number).toDouble(), 0.0)
        assertEquals("2 Files", payload["details"])
        assertEquals(ItemType.BOUND, volume.type)
    }

    /** The server never had the folder's position: without it, the next listing put the new volume back to its start */
    @Test
    fun convertFoldersToVolumes_sendsTheVolumesPositionAndCount() = runBlocking {
        val folder = folder(uuid = "folder-1", path = "Folder", author = "2")
            .copy(currentTime = 1_500.0, percentCompleted = 0.75)
        val delegate = FakeLibraryRepository().apply { items += folder.uuid to folder }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        repository.convertFoldersToVolumes(android.content.ContextWrapper(null), listOf(folder))

        val payload = com.google.gson.Gson().fromJson<Map<String, Any?>>(
            syncTaskRepository.tasks.single().payload, object : com.google.gson.reflect.TypeToken<Map<String, Any?>>() {}.type
        )
        assertEquals(ItemType.BOUND.ordinal.toDouble(), payload["type"])
        assertEquals(1_500.0, payload["currentTime"])
        assertEquals(75.0, payload["percentCompleted"])
        assertEquals(false, payload["isFinished"])
        assertEquals("2 Chapters", payload["details"])
    }

    /** A progress save sends the book's progress, and each folder above it its rolled-up progress and play date */
    @Test
    fun updateItemProgress_sendsProgressOnly_andTheFoldersRollUp() = runBlocking {
        val book = speedBook(path = "Folder/book.mp3").apply { lastPlayDate = 1_700_000_000_000L; orderRank = 2 }
        val folder = folder(uuid = "folder-1", path = "Folder", author = "1")
        val delegate = FakeLibraryRepository().apply {
            items += mapOf(book.uuid to book, folder.uuid to folder)
            itemsByPath += mapOf("Folder/book.mp3" to book, "Folder" to folder)
        }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        repository.updateItemProgress("book-1", 42.0, false)

        val updates = syncTaskRepository.tasks.filter { it.jobType == SyncTaskFactory.JOB_UPDATE }.associateBy { it.taskID }
        assertEquals(
            setOf("uuid", "relativePath", "currentTime", "percentCompleted", "isFinished", "lastPlayDateTimestamp"),
            payloadKeys(updates.getValue("book-1"))
        )
        assertEquals(setOf("uuid", "relativePath", "percentCompleted", "lastPlayDateTimestamp"), payloadKeys(updates.getValue("folder-1")))
    }

    /**
     * A playback save sends no finished flag (iOS `updatePlaybackTime`): sent with every save, it would un-finish a
     * book finished on another device. The save that reached the end sends it, finished.
     */
    @Test
    fun savePlaybackProgress_sendsTheFlagOnlyAtTheEnd() = runBlocking {
        val book = speedBook().apply { lastPlayDate = 1_700_000_000_000L; isFinished = true }
        val delegate = FakeLibraryRepository().apply { items += book.uuid to book }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        repository.savePlaybackProgress("book-1", 42.0, reachedEnd = false)
        assertEquals(
            setOf("uuid", "relativePath", "currentTime", "percentCompleted", "lastPlayDateTimestamp"),
            payloadKeys(syncTaskRepository.tasks.single())
        )

        syncTaskRepository.tasks.clear()
        repository.savePlaybackProgress("book-1", 99.0, reachedEnd = true)
        val payload = com.google.gson.Gson().fromJson<Map<String, Any?>>(
            syncTaskRepository.tasks.single().payload, object : com.google.gson.reflect.TypeToken<Map<String, Any?>>() {}.type
        )
        assertEquals(true, payload["isFinished"])
    }

    /**
     * A media server gets where the book is, not the stored flag (iOS sends media servers no finished flag): a
     * finished book played on would otherwise tell ABS it's at 100% mid-book.
     */
    @Test
    fun savePlaybackProgress_ofAFinishedBook_tellsMediaServersWhereItIs() = runBlocking {
        val book = speedBook().apply { duration = 100.0; isFinished = true; percentCompleted = 1.0 }
        val delegate = FakeLibraryRepository().apply {
            items += book.uuid to book
            externalResources = listOf(
                ExternalResourceEntity(providerName = "jellyfin", providerId = "jf-1", syncStatus = "synced", libraryItemUuid = book.uuid)
            )
        }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        repository.savePlaybackProgress("book-1", 40.0, reachedEnd = false)

        val push = com.google.gson.Gson().fromJson<Map<String, Any?>>(
            syncTaskRepository.tasks.single { it.jobType == SyncTaskFactory.JOB_EXTERNAL_UPDATE }.payload,
            object : com.google.gson.reflect.TypeToken<Map<String, Any?>>() {}.type
        )
        assertFalse("isFinished" in push)
        assertEquals(0.4, (push["percentCompleted"] as Number).toDouble(), 0.0)
    }

    /** A repository without its own playback save keeps a finished book finished, as the save's contract says */
    @Test
    fun savePlaybackProgress_byDefault_keepsAFinishedBookFinished() = runBlocking {
        val book = speedBook().apply { isFinished = true }
        val delegate = FakeLibraryRepository().apply { items += book.uuid to book }
        val repository = SyncingLibraryRepository(delegate, FakeSyncTaskRepository(), FakeAccountRepository(AccountTier.FREE))

        repository.savePlaybackProgress("book-1", 10.0, reachedEnd = false)

        assertEquals(listOf(true), delegate.progressWrites)
    }

    /** Mark as finished sends the book's finish and its folder's rolled-up progress (iOS markAsCompleted), not to media servers */
    @Test
    fun updateItemFinished_sendsTheFinish_andTheFoldersRollUp() = runBlocking {
        val book = speedBook(path = "Folder/book.mp3").apply {
            isFinished = true; percentCompleted = 1.0; currentTime = 40.0; lastPlayDate = 1_700_000_000_000L
        }
        val folder = folder(uuid = "folder-1", path = "Folder", author = "1")
        val delegate = FakeLibraryRepository().apply {
            items += mapOf(book.uuid to book, folder.uuid to folder)
            itemsByPath += mapOf("Folder/book.mp3" to book, "Folder" to folder)
        }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        repository.updateItemFinished(book)

        val updates = syncTaskRepository.tasks.filter { it.jobType == SyncTaskFactory.JOB_UPDATE }.associateBy { it.taskID }
        assertEquals(setOf("uuid", "relativePath", "isFinished", "currentTime", "percentCompleted"), payloadKeys(updates.getValue("book-1")))
        // Its progress only: a finish doesn't change when the folder was played (the book's date could be older)
        assertEquals(setOf("uuid", "relativePath", "percentCompleted"), payloadKeys(updates.getValue("folder-1")))
        assertEquals(null, folder.lastPlayDate)
        assertTrue(syncTaskRepository.tasks.none { it.jobType == SyncTaskFactory.JOB_EXTERNAL_UPDATE })
    }

    /** Every folder above the played book gets its play date in one write, not a whole-row save per folder */
    @Test
    fun updateItemProgress_stampsEveryFolderAbove_inOneWrite() = runBlocking {
        val book = speedBook(path = "A/B/book.mp3").apply { lastPlayDate = 1_700_000_000_000L }
        val outer = folder(uuid = "folder-a", path = "A", author = "1")
        val inner = folder(uuid = "folder-b", path = "A/B", author = "1")
        val delegate = FakeLibraryRepository().apply {
            items += mapOf(book.uuid to book, outer.uuid to outer, inner.uuid to inner)
            itemsByPath += mapOf("A/B/book.mp3" to book, "A" to outer, "A/B" to inner)
        }
        val syncTaskRepository = FakeSyncTaskRepository()
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO))

        repository.updateItemProgress("book-1", 42.0, false)

        assertEquals(listOf(listOf("A/B", "A") to 1_700_000_000_000L), delegate.folderPlayDateWrites)
        assertTrue(delegate.updatedItems.isEmpty())
        assertEquals(setOf("book-1", "folder-a", "folder-b"), syncTaskRepository.tasks.map { it.taskID }.toSet())
    }

    // MARK: - Bookmark pull

    private class RecordingFetcher(private val rows: List<SyncableBookmark>?) : BookmarkSync.Fetcher {
        var calls = 0
        override suspend fun fetch(relativePath: String, uuid: String): List<SyncableBookmark>? { calls++; return rows }
    }

    private fun serverRow(time: Double, note: String? = null) =
        SyncableBookmark(key = "book.mp3", time = time, note = note)

    @Test
    fun syncBookmarksFromCloud_whenNotSubscribed_neverCallsTheServer() = runBlocking {
        val delegate = FakeLibraryRepository().apply { itemById = speedBook() }
        val fetcher = RecordingFetcher(listOf(serverRow(60.0)))
        val repository = SyncingLibraryRepository(delegate, FakeSyncTaskRepository(), FakeAccountRepository(AccountTier.FREE), fetcher)

        assertFalse(repository.syncBookmarksFromCloud(speedBook()))

        assertEquals(0, fetcher.calls)
        assertTrue(delegate.addedBookmarks.isEmpty())
    }

    @Test
    fun syncBookmarksFromCloud_mergesThroughTheDelegateWithoutEchoingSetBookmarkTasks() = runBlocking {
        val delegate = FakeLibraryRepository().apply {
            itemById = speedBook()
            bookmarks += BookmarkEntity(id = 7, bookUuid = "book-1", time = 120.4, note = "old")
        }
        val syncTaskRepository = FakeSyncTaskRepository()
        val fetcher = RecordingFetcher(listOf(serverRow(60.0, "new one"), serverRow(120.0, "server note")))
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO), fetcher)

        assertTrue(repository.syncBookmarksFromCloud(speedBook()))

        assertEquals(1, fetcher.calls)
        // 60 s is new → inserted; 120 s matches the local 120.4 → its note updated, id kept.
        assertEquals(listOf(60.0), delegate.addedBookmarks.map { it.time })
        assertEquals(listOf(7L to "server note"), delegate.updatedBookmarks.map { it.id to it.note })
        // Merged rows went through the PLAIN delegate: nothing was pushed back to the server.
        assertEquals(0, syncTaskRepository.tasks.size)
    }

    @Test
    fun syncBookmarksFromCloud_skipsWhileSyncTasksArePending() = runBlocking {
        val delegate = FakeLibraryRepository().apply { itemById = speedBook() }
        val syncTaskRepository = FakeSyncTaskRepository().apply { activeInSyncQueue = 1 }
        val fetcher = RecordingFetcher(listOf(serverRow(60.0)))
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO), fetcher)

        // A pending set_bookmark would be overwritten by the stale server copy — same guard as iOS.
        assertFalse(repository.syncBookmarksFromCloud(speedBook()))
        assertEquals(0, fetcher.calls)
        assertTrue(delegate.addedBookmarks.isEmpty())
    }

    /** A delete the server refused is parked, not pending: the server still lists the bookmark */
    @Test
    fun syncBookmarksFromCloud_skipsWhileASyncTaskIsParked() = runBlocking {
        val delegate = FakeLibraryRepository().apply { itemById = speedBook() }
        val syncTaskRepository = FakeSyncTaskRepository().apply { parkedInSyncQueue = 1 }
        val fetcher = RecordingFetcher(listOf(serverRow(60.0)))
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO), fetcher)

        assertFalse(repository.syncBookmarksFromCloud(speedBook()))
        assertEquals(0, fetcher.calls)
        assertTrue(delegate.addedBookmarks.isEmpty())
    }

    @Test
    fun syncBookmarksFromCloud_skipsUnderAnAccountPause() = runBlocking {
        val delegate = FakeLibraryRepository().apply { itemById = speedBook() }
        val syncTaskRepository = FakeSyncTaskRepository().apply { accountPause = true }
        val fetcher = RecordingFetcher(listOf(serverRow(60.0)))
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO), fetcher)

        assertFalse(repository.syncBookmarksFromCloud(speedBook()))
        assertEquals(0, fetcher.calls)
    }

    @Test
    fun syncBookmarksFromCloud_dropsTheResponseWhenATaskParkedMidRequest() = runBlocking {
        val delegate = FakeLibraryRepository().apply { itemById = speedBook() }
        val syncTaskRepository = FakeSyncTaskRepository()
        val fetcher = object : BookmarkSync.Fetcher {
            override suspend fun fetch(relativePath: String, uuid: String): List<SyncableBookmark> {
                syncTaskRepository.parkedInSyncQueue = 1
                return listOf(serverRow(60.0))
            }
        }
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO), fetcher)

        assertFalse(repository.syncBookmarksFromCloud(speedBook()))
        assertTrue(delegate.addedBookmarks.isEmpty())
    }

    /** The list reopened while the first request was in flight: both responses land together */
    @Test
    fun syncBookmarksFromCloud_twoPullsAtOnceInsertAServerRowOnce() = runBlocking {
        val delegate = FakeLibraryRepository().apply { itemById = speedBook(); yieldOnBookmarkRead = true }
        val fetcher = RecordingFetcher(listOf(serverRow(60.0)))
        val repository = SyncingLibraryRepository(delegate, FakeSyncTaskRepository(), FakeAccountRepository(AccountTier.PRO), fetcher)

        listOf(
            async { repository.syncBookmarksFromCloud(speedBook()) },
            async { repository.syncBookmarksFromCloud(speedBook()) },
        ).awaitAll()

        assertEquals(2, fetcher.calls)
        assertEquals(listOf(60.0), delegate.addedBookmarks.map { it.time })
    }

    /** The edit waits for the merge, so the older server note can't land over it */
    @Test
    fun aNoteEditedWhileAPullMerges_isNotOverwrittenByTheServerNote() = runBlocking {
        val delegate = FakeLibraryRepository().apply {
            itemById = speedBook()
            bookmarks += BookmarkEntity(id = 7, bookUuid = "book-1", time = 60.0, note = "local")
            yieldOnBookmarkRead = true // the merge suspends after reading the rows, holding the lock
        }
        val fetcher = RecordingFetcher(listOf(serverRow(60.0, "server")))
        val repository = SyncingLibraryRepository(delegate, FakeSyncTaskRepository(), FakeAccountRepository(AccountTier.PRO), fetcher)

        val pull = async { repository.syncBookmarksFromCloud(speedBook()) }
        val edit = async { repository.updateBookmark(BookmarkEntity(id = 7, bookUuid = "book-1", time = 60.0, note = "edited")) }
        listOf(pull, edit).awaitAll()

        assertEquals(listOf("server", "edited"), delegate.updatedBookmarks.map { it.note })
    }

    @Test
    fun syncBookmarksFromCloud_writesNothingWhenTheBookVanishedMidRequest() = runBlocking {
        val delegate = FakeLibraryRepository().apply { itemById = null } // deleted while the request was in flight
        val fetcher = RecordingFetcher(listOf(serverRow(60.0)))
        val repository = SyncingLibraryRepository(delegate, FakeSyncTaskRepository(), FakeAccountRepository(AccountTier.PRO), fetcher)

        assertFalse(repository.syncBookmarksFromCloud(speedBook()))
        assertEquals(1, fetcher.calls)
        assertTrue(delegate.addedBookmarks.isEmpty())
    }

    @Test
    fun syncBookmarksFromCloud_returnsFalseWhenTheServerCallFails() = runBlocking {
        val delegate = FakeLibraryRepository().apply { itemById = speedBook() }
        val repository = SyncingLibraryRepository(delegate, FakeSyncTaskRepository(), FakeAccountRepository(AccountTier.PRO), RecordingFetcher(null))

        assertFalse(repository.syncBookmarksFromCloud(speedBook()))
        assertTrue(delegate.addedBookmarks.isEmpty())
    }

    @Test
    fun syncBookmarksFromCloud_dropsAStaleResponseWhenATaskWasQueuedMidRequest() = runBlocking {
        // The user swipes a bookmark away (or edits a note) while the request is in flight: the local
        // row is gone and a delete_bookmark task is pending by the time the response arrives.
        val delegate = FakeLibraryRepository().apply { itemById = speedBook() }
        val syncTaskRepository = FakeSyncTaskRepository()
        val staleRows = listOf(serverRow(60.0, "deleted meanwhile"))
        val fetcher = object : BookmarkSync.Fetcher {
            override suspend fun fetch(relativePath: String, uuid: String): List<SyncableBookmark> {
                syncTaskRepository.activeInSyncQueue = 1 // the delete_bookmark task lands during the request
                return staleRows
            }
        }
        val repository = SyncingLibraryRepository(delegate, syncTaskRepository, FakeAccountRepository(AccountTier.PRO), fetcher)

        assertFalse(repository.syncBookmarksFromCloud(speedBook()))
        // Merging the stale row would resurrect the deleted bookmark as a local-only copy.
        assertTrue(delegate.addedBookmarks.isEmpty())
        assertTrue(delegate.updatedBookmarks.isEmpty())
    }

    // --- Hardcover progress: the Hardcover lane, next to the media servers' ---

    private fun hardcoverRepository(
        delegate: FakeLibraryRepository,
        tasks: FakeSyncTaskRepository,
        connected: Boolean = true,
        changes: HardcoverProgressChanges = HardcoverProgressChanges(),
    ) = SyncingLibraryRepository(
        delegate, tasks, FakeAccountRepository(AccountTier.FREE),
        hardcoverConnected = { connected },
        hardcoverChanges = changes,
    )

    private fun hardcoverBook(status: String, percent: Double = 0.4, vararg others: ExternalResourceEntity): FakeLibraryRepository {
        val book = speedBook().apply { duration = 100.0; percentCompleted = percent; currentTime = percent * 100 }
        return FakeLibraryRepository().apply {
            items += book.uuid to book
            externalResources = listOf(
                ExternalResourceEntity(providerName = "hardcover", providerId = "999", syncStatus = status, libraryItemUuid = book.uuid)
            ) + others
        }
    }

    private fun percentOf(task: SyncTaskEntity): Double =
        (com.google.gson.Gson().fromJson(task.payload, Map::class.java)["percent"] as Number).toDouble()

    @Test
    fun savePlaybackProgress_ofACurrentlyReadingBook_queuesItsPercentInTheHardcoverLane() = runBlocking {
        val tasks = FakeSyncTaskRepository()
        val jellyfin = ExternalResourceEntity(providerName = "jellyfin", providerId = "jf-1", syncStatus = "synced", libraryItemUuid = "book-1")
        hardcoverRepository(hardcoverBook("reading", 0.4, jellyfin), tasks).savePlaybackProgress("book-1", 40.0, reachedEnd = false)

        val progress = tasks.tasks.single { it.jobType == SyncTaskFactory.JOB_HARDCOVER_UPDATE_PROGRESS }
        assertEquals(SyncTaskFactory.QUEUE_HARDCOVER, progress.queueKey)
        assertEquals("book-1", progress.taskID)
        assertEquals(40.0, percentOf(progress), 1e-9)
        assertNull(progress.nextAttemptAt)
        // The media server still gets its own push, in its own lane.
        assertEquals("jellyfin", tasks.tasks.single { it.jobType == SyncTaskFactory.JOB_EXTERNAL_UPDATE }.queueKey)
    }

    @Test
    fun hardcoverProgress_isOneTaskPerBook_holdingTheLatestPercent() = runBlocking {
        val tasks = FakeSyncTaskRepository()
        val delegate = hardcoverBook("reading", 0.4)
        val repository = hardcoverRepository(delegate, tasks)

        repository.savePlaybackProgress("book-1", 40.0, reachedEnd = false)
        delegate.items["book-1"]!!.percentCompleted = 0.45
        repository.savePlaybackProgress("book-1", 45.0, reachedEnd = false)

        assertEquals(45.0, percentOf(tasks.tasks.single { it.jobType == SyncTaskFactory.JOB_HARDCOVER_UPDATE_PROGRESS }), 1e-9)
    }

    @Test
    fun hardcoverProgress_isQueuedOnlyWhenItsWholePercentageChanges() = runBlocking {
        val tasks = FakeSyncTaskRepository()
        val delegate = hardcoverBook("reading", 0.402)
        val repository = hardcoverRepository(delegate, tasks)

        repository.savePlaybackProgress("book-1", 40.2, reachedEnd = false)
        tasks.tasks.clear()
        delegate.items["book-1"]!!.percentCompleted = 0.409
        repository.savePlaybackProgress("book-1", 40.9, reachedEnd = false)
        assertTrue("same whole percentage", tasks.tasks.none { it.jobType == SyncTaskFactory.JOB_HARDCOVER_UPDATE_PROGRESS })

        delegate.items["book-1"]!!.percentCompleted = 0.41
        repository.savePlaybackProgress("book-1", 41.0, reachedEnd = false)
        assertEquals(41.0, percentOf(tasks.tasks.single { it.jobType == SyncTaskFactory.JOB_HARDCOVER_UPDATE_PROGRESS }), 1e-9)
    }

    /** Its run sets the book Currently Reading first, once past the reading threshold (iOS `queueProgress`) */
    @Test
    fun hardcoverProgress_ofALinkedBookNotCurrentlyReadingYet_isQueuedToo() = runBlocking {
        val tasks = FakeSyncTaskRepository()
        hardcoverRepository(hardcoverBook("synced"), tasks).savePlaybackProgress("book-1", 40.0, reachedEnd = false)

        assertEquals(40.0, percentOf(tasks.tasks.single { it.jobType == SyncTaskFactory.JOB_HARDCOVER_UPDATE_PROGRESS }), 1e-9)
    }

    @Test
    fun hardcoverProgress_needsAnUnfinishedBook_andAConnectedAccount() = runBlocking {
        val tasks = FakeSyncTaskRepository()
        hardcoverRepository(hardcoverBook("read"), tasks).savePlaybackProgress("book-1", 40.0, reachedEnd = false)
        hardcoverRepository(hardcoverBook("reading"), tasks, connected = false).savePlaybackProgress("book-1", 40.0, reachedEnd = false)
        val finished = hardcoverBook("reading", 1.0).apply { items["book-1"]!!.isFinished = true }
        hardcoverRepository(finished, tasks).savePlaybackProgress("book-1", 100.0, reachedEnd = true)

        assertTrue(tasks.tasks.none { it.jobType == SyncTaskFactory.JOB_HARDCOVER_UPDATE_PROGRESS })
    }

    @Test
    fun hardcoverProgress_backToTheStart_dropsTheStalePercentWaiting() = runBlocking {
        val tasks = FakeSyncTaskRepository()
        val delegate = hardcoverBook("reading", 0.4)
        val repository = hardcoverRepository(delegate, tasks)
        repository.savePlaybackProgress("book-1", 40.0, reachedEnd = false)

        delegate.items["book-1"]!!.percentCompleted = 0.0
        repository.updateItemProgress("book-1", 0.0, isFinished = false)

        assertTrue(tasks.tasks.none { it.jobType == SyncTaskFactory.JOB_HARDCOVER_UPDATE_PROGRESS })
    }
}
