package com.tortugapower.audiobookplayer.repository

import android.content.Context
import com.tortugapower.audiobookplayer.database.entities.AccountTier
import com.tortugapower.audiobookplayer.database.entities.BookmarkEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.logic.BookmarkSync
import com.tortugapower.audiobookplayer.logic.HardcoverAccount
import com.tortugapower.audiobookplayer.logic.HardcoverProgressChanges
import com.tortugapower.audiobookplayer.logic.HardcoverProgressSync
import com.tortugapower.audiobookplayer.logic.ItemUpdateFields
import com.tortugapower.audiobookplayer.logic.SyncTaskFactory
import com.tortugapower.audiobookplayer.network.HardcoverReadProgress
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

class SyncingLibraryRepository(
    private val delegate: LibraryRepository,
    private val syncTaskRepository: SyncTaskRepository,
    private val accountRepository: AccountRepository,
    // The bookmark-pull server call, injectable so the merge and its guards are testable offline.
    private val bookmarkFetcher: BookmarkSync.Fetcher = BookmarkSync.networkFetcher,
    /** Read only for a book linked to Hardcover: a disconnected account's links queue nothing. */
    private val hardcoverConnected: suspend () -> Boolean = { HardcoverAccount.isConnected() },
    /** Which Hardcover percentages are new (a whole percentage changed): only those are queued. */
    private val hardcoverChanges: HardcoverProgressChanges = HardcoverProgressSync.changes,
) : LibraryRepository by delegate {

    private suspend fun isSubscribed(): Boolean {
        val account = accountRepository.getAccount()
        return account != null && (account.tier == AccountTier.PRO || account.tier == AccountTier.LITE)
    }

    override suspend fun isCloudSyncActive(): Boolean = isSubscribed()

    private suspend fun isPro(): Boolean {
        val account = accountRepository.getAccount()
        return account != null && account.tier == AccountTier.PRO
    }

    override suspend fun saveItem(item: LibraryItemEntity) {
        delegate.saveItem(item)
        if (isSubscribed()) {
            SyncTaskFactory.createUploadMetadataTask(syncTaskRepository, item)
        }
    }

    // updateItem and updateItemArtwork save here only (the delegate's): iOS sends no item update for an artwork, whose
    // image goes up through its own upload task. The changes that sync have their own methods, each sending its fields.

    override suspend fun updateItemDetails(item: LibraryItemEntity) {
        delegate.updateItemDetails(item)
        if (isSubscribed()) {
            SyncTaskFactory.createUpdateTask(syncTaskRepository, item, ItemUpdateFields.details(item))
        }
    }

    // To our server with its folders' rolled-up progress (iOS markAsCompleted), not to media servers: iOS's reach
    // them only from playback saves
    override suspend fun updateItemFinished(item: LibraryItemEntity) {
        delegate.updateItemFinished(item)
        if (isSubscribed()) {
            val stored = delegate.getItemById(item.uuid) ?: return
            pushToServer(stored, ItemUpdateFields.finished(stored), rollUpPlayDate = false)
        }
    }

    override suspend fun updateArtworkSync(item: LibraryItemEntity) {
        if (isPro()) {
            SyncTaskFactory.createUploadArtworkTask(syncTaskRepository, item)
        }
    }

    /**
     * A rank rewrite. Only ever invoked while a location is in — or transitioning to — custom order
     * (manual drag, reverse, or freezing the visible order on switch-to-custom), so the moved ranks
     * always sync as item updates. Automatic sort never rewrites ranks; its order is derived
     * at view time, so there is no rank churn to sync. Only the items whose rank changed go up, with
     * only their rank (iOS `freezeVisibleOrder`).
     */
    override suspend fun reorderItems(items: List<LibraryItemEntity>) {
        // Read before the delegate, which sets each item's new rank on it.
        val ranksBefore = items.map { it.orderRank }
        delegate.reorderItems(items)
        if (!isSubscribed()) return
        items.forEachIndexed { index, item ->
            if (item.orderRank != ranksBefore[index]) {
                SyncTaskFactory.createUpdateTask(syncTaskRepository, item, ItemUpdateFields.rank(item))
            }
        }
    }

    override suspend fun updateItemProgress(uuid: String, currentTime: Double, isFinished: Boolean) {
        delegate.updateItemProgress(uuid, currentTime, isFinished)
        pushProgress(uuid, currentTime, mediaServerFinished = isFinished) { ItemUpdateFields.progress(it) }
    }

    override suspend fun savePlaybackProgress(uuid: String, currentTime: Double, reachedEnd: Boolean, playedAt: Long) {
        delegate.savePlaybackProgress(uuid, currentTime, reachedEnd, playedAt)
        pushProgress(uuid, currentTime, mediaServerFinished = reachedEnd) { ItemUpdateFields.playback(it, reachedEnd) }
    }

    /**
     * A linked book's percentage for its read on Hardcover (iOS `queueProgress`), in the Hardcover lane. Its run sets
     * the book Currently Reading first once it's past the reading threshold (HardcoverProgressSync). A finished book's
     * status is Read instead, and a move back to the start or to the end sends nothing and drops the stale percentage
     * waiting.
     */
    private suspend fun queueHardcoverProgress(item: LibraryItemEntity, resource: ExternalResourceEntity) {
        if (resource.syncStatus == "read" || item.isFinished || !hardcoverConnected()) return
        val percent = item.percentCompleted * 100
        if (HardcoverReadProgress.isInRange(percent)) {
            if (hardcoverChanges.isNew(item.uuid, percent)) {
                SyncTaskFactory.createHardcoverProgressTask(syncTaskRepository, item.uuid, percent)
            }
        } else {
            hardcoverChanges.forget(item.uuid)
            SyncTaskFactory.dropHardcoverProgressTask(syncTaskRepository, item.uuid)
        }
    }

    /**
     * Sends a saved progress: its [fields] to our server, with its folders' roll-ups, and to the book's media servers
     * the position and its percentage, 100% once this save finished it ([mediaServerFinished]), not from the stored
     * flag: a finished book played on stays finished here, but Jellyfin and ABS get where it is.
     */
    private suspend fun pushProgress(
        uuid: String,
        currentTime: Double,
        mediaServerFinished: Boolean,
        fields: (LibraryItemEntity) -> Map<String, Any?>,
    ) {
        // The book's media servers and Hardcover, each in its own lane
        try {
            val externalResources = delegate.getExternalResourcesForBook(uuid).first()
            val item = delegate.getItemById(uuid)
            if (item != null) {
                externalResources.forEach { resource ->
                    if (resource.providerName == HARDCOVER) {
                        queueHardcoverProgress(item, resource)
                    } else {
                        SyncTaskFactory.createExternalUpdateTask(
                            syncTaskRepository,
                            libraryItemUuid = uuid,
                            providerName = resource.providerName,
                            providerId = resource.providerId,
                            hostId = resource.hostId,
                            currentTime = currentTime,
                            percentCompleted = when {
                                mediaServerFinished -> 1.0
                                item.duration > 0 -> (currentTime / item.duration).coerceIn(0.0, 1.0)
                                else -> 0.0
                            },
                            // Stamped by the delegate's save just above.
                            lastPlayDate = item.lastPlayDate
                        )
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("SyncingLibraryRepository", "Error queuing external resource progress update", e)
        }

        if (isSubscribed()) {
            val item = delegate.getItemById(uuid)
            if (item != null) pushToServer(item, fields(item), rollUpPlayDate = true)
        }
    }

    /**
     * Sends [item]'s [fields] to our server, and each folder above it its rolled-up progress, with the book's play date
     * when [rollUpPlayDate]: a save that played it. A finish leaves when it was played as it is (iOS markAsCompleted
     * updates the folders' progress only), and the book's date could be older than the folder's.
     */
    private suspend fun pushToServer(item: LibraryItemEntity, fields: Map<String, Any?>, rollUpPlayDate: Boolean) {
        SyncTaskFactory.createUpdateTask(syncTaskRepository, item, fields)

        // Sync parent folders as their aggregate progress changed. Roll the leaf's lastPlayDate up
        // to each ancestor (matches iOS, which stamps the folder's lastPlayDate on play) so folders
        // sort by recency both locally and on the server. Stamped here in one write for all of them.
        val ancestors = generateSequence(item.relativePath) { path -> path.substringBeforeLast('/', "").ifEmpty { null } }
            .drop(1)
            .toList()
        if (rollUpPlayDate) delegate.setFoldersLastPlayDate(ancestors, item.lastPlayDate)
        ancestors.forEach { path ->
            val parent = delegate.getItemByPath(path) ?: return@forEach
            val fields = if (rollUpPlayDate) {
                ItemUpdateFields.folderProgress(parent.copy(lastPlayDate = item.lastPlayDate))
            } else {
                ItemUpdateFields.folderPercent(parent)
            }
            SyncTaskFactory.createUpdateTask(syncTaskRepository, parent, fields)
        }
    }

    /** The immediate parent-folder paths of [items] (empty-string root is excluded). */
    private fun parentPathsOf(items: List<LibraryItemEntity>): Set<String> =
        items.mapNotNull { item ->
            item.relativePath?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }
        }.toSet()

    /**
     * Push each surviving parent folder's recomputed metadata (details "N Files"/duration/progress) to the
     * server — iOS parity (rebuildFolderDetails → metadata publisher → scheduleMetadataUpdate). The server
     * stores a folder's `details` as a client-written string and does NOT recompute it when its children
     * change (move/delete), so without this push the next fetch_contents overwrites the local count with
     * the stale server one ("1 File" → "0 Files"). Call AFTER the delegate operation so the folder rows
     * carry the recomputed values; QUEUE_SYNC is serial, so the operation's own tasks (enqueued first)
     * land on the server before these updates. A parent deleted in the same batch resolves to null → skipped.
     */
    private suspend fun pushParentFolderMetadata(parentPaths: Set<String>) {
        parentPaths.forEach { parentPath ->
            delegate.getItemByPath(parentPath)?.let { folder ->
                SyncTaskFactory.createUpdateTask(syncTaskRepository, folder, ItemUpdateFields.folderDetails(folder))
            }
        }
    }

    override suspend fun deleteItemWithFile(context: Context, item: LibraryItemEntity) {
        deleteItemsWithFiles(context, listOf(item))
    }

    override suspend fun deleteItemsWithFiles(context: Context, items: List<LibraryItemEntity>) {
        val subscribed = isSubscribed()
        if (subscribed) {
            items.forEach { item ->
                SyncTaskFactory.createDeleteTask(syncTaskRepository, item)
            }
        }
        val parents = parentPathsOf(items)
        delegate.deleteItemsWithFiles(context, items)
        if (subscribed) {
            // Deleting from a folder drops its count — same staleness as a move (see the helper's doc).
            pushParentFolderMetadata(parents)
        }
    }

    override suspend fun shallowDeleteFolder(context: Context, folder: LibraryItemEntity) {
        val parents = parentPathsOf(listOf(folder))
        delegate.shallowDeleteFolder(context, folder)
        if (isSubscribed()) {
            // ONE task: the server performs the move-children-to-parent + folder removal atomically
            // (folder_in_out), exactly like iOS's shallowDelete job — no per-child move tasks.
            SyncTaskFactory.createShallowDeleteTask(syncTaskRepository, folder)
            pushParentFolderMetadata(parents)
        }
    }

    override suspend fun moveItems(context: Context, items: List<LibraryItemEntity>, targetFolderPath: String?): List<LibraryItemEntity> {
        // Capture the source parents BEFORE the delegate mutates each item's relativePath in place.
        val sourceParents = parentPathsOf(items)
        val notMoved = delegate.moveItems(context, items, targetFolderPath)
        if (isSubscribed()) {
            val destinationFolder = targetFolderPath?.let { delegate.getItemByPath(it) }
            val destinationUuid = destinationFolder?.uuid ?: ""
            val notMovedUuids = notMoved.map { it.uuid }.toSet()
            items.filterNot { it.uuid in notMovedUuids }.forEach { item ->
                SyncTaskFactory.createMoveTask(syncTaskRepository, item, item.uuid, destinationUuid)
            }
            // Both sides change counts: the destination grew, the source parents shrank. The destination
            // row was fetched above AFTER the delegate's recompute, so reuse it instead of a second lookup;
            // it's subtracted from the source set so a move within the same parent pushes only once.
            destinationFolder?.let {
                SyncTaskFactory.createUpdateTask(syncTaskRepository, it, ItemUpdateFields.folderDetails(it))
            }
            pushParentFolderMetadata(sourceParents - setOfNotNull(targetFolderPath))
        }
        return notMoved
    }

    // The conversions' updates come from the converted rows: the delegate changes the stored rows, not [items].
    override suspend fun convertVolumesToFolders(items: List<LibraryItemEntity>) {
        delegate.convertVolumesToFolders(items)
        if (isSubscribed()) {
            items.mapNotNull { delegate.getItemById(it.uuid) }.forEach { item ->
                // Its new type; the play date the delegate cleared, as an explicit 0 (iOS updateFolder); and its count,
                // which the server has worded for a volume ("2 Chapters").
                SyncTaskFactory.createUpdateTask(
                    syncTaskRepository, item,
                    ItemUpdateFields.type(item) + ItemUpdateFields.clearedLastPlayDate() + ItemUpdateFields.folderDetails(item)
                )
            }
        }
    }

    override suspend fun convertFoldersToVolumes(context: Context, items: List<LibraryItemEntity>) {
        // A failed validation (BoundConversionException) propagates to the caller — no tasks enqueued.
        delegate.convertFoldersToVolumes(context, items)
        if (isSubscribed()) {
            items.mapNotNull { delegate.getItemById(it.uuid) }.forEach { item ->
                // Its new type; where it starts, as the server never gets a folder's position; and its count, which
                // the server has worded for a folder ("2 Files").
                SyncTaskFactory.createUpdateTask(
                    syncTaskRepository, item,
                    ItemUpdateFields.type(item) + ItemUpdateFields.finished(item) + ItemUpdateFields.folderDetails(item)
                )
                // The delegate cleared each book's lastPlayDate — push those too (iOS parity:
                // updateFolder(.bound) sends a lastPlayDate: 0 metadata update per child).
                item.relativePath?.let { path ->
                    delegate.getItemsInPathSync(path).forEach { child ->
                        SyncTaskFactory.createUpdateTask(syncTaskRepository, child, ItemUpdateFields.clearedLastPlayDate())
                    }
                }
            }
        }
    }

    override suspend fun combineToVolume(context: Context, items: List<LibraryItemEntity>, volumeName: String) {
        val oldPaths = items.associate { it.uuid to it.relativePath }
        delegate.combineToVolume(context, items, volumeName)
        
        if (isSubscribed()) {
            val firstItem = items.firstOrNull() ?: return
            val volumePath = firstItem.relativePath?.substringBeforeLast('/', "") ?: ""
            
            val volumeItem = delegate.getItemByPath(volumePath)
            if (volumeItem != null) {
                SyncTaskFactory.createUploadMetadataTask(syncTaskRepository, volumeItem)
                
                items.forEach { item ->
                    val oldPath = oldPaths[item.uuid] ?: ""
                    val newPath = item.relativePath ?: ""
                    if (oldPath != newPath) {
                        SyncTaskFactory.createMoveTask(syncTaskRepository, item, item.uuid, volumeItem.uuid)
                    }
                }
            }
        }
    }

    // Bookmark changes run under the cloud merge's lock (BookmarkSync.withMergeLock)
    override suspend fun addBookmark(bookmark: BookmarkEntity): Long? = BookmarkSync.withMergeLock {
        // Null means the book is gone and nothing was written: there is nothing to sync.
        val id = delegate.addBookmark(bookmark) ?: return@withMergeLock null
        if (isSubscribed()) {
            val item = delegate.getItemById(bookmark.bookUuid)
            item?.relativePath?.let { path ->
                SyncTaskFactory.createSetBookmarkTask(syncTaskRepository, bookmark.copy(id = id), item.title, path)
            }
        }
        id
    }

    override suspend fun updateBookmark(bookmark: BookmarkEntity) = BookmarkSync.withMergeLock {
        delegate.updateBookmark(bookmark)
        if (isSubscribed()) {
            val item = delegate.getItemById(bookmark.bookUuid)
            item?.relativePath?.let { path ->
                SyncTaskFactory.createSetBookmarkTask(syncTaskRepository, bookmark, item.title, path)
            }
        }
    }

    override suspend fun syncBookmarksFromCloud(item: LibraryItemEntity): Boolean {
        if (!isSubscribed()) return false
        // Merge through the plain delegate so server rows don't get echoed back as set_bookmark tasks.
        return BookmarkSync.pull(delegate, syncTaskRepository, item, bookmarkFetcher)
    }

    override suspend fun updateItemSpeed(uuid: String, speed: Double) {
        delegate.updateItemSpeed(uuid, speed)
        if (!isSubscribed()) return
        // The delegate set it on the item and its folder: both go up, with their speed
        val item = delegate.getItemById(uuid) ?: return
        SyncTaskFactory.createUpdateTask(syncTaskRepository, item, ItemUpdateFields.speed(item))
        val parentPath = item.relativePath?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() }
        parentPath?.let { delegate.getItemByPath(it) }?.let {
            SyncTaskFactory.createUpdateTask(syncTaskRepository, it, ItemUpdateFields.speed(it))
        }
    }

    override suspend fun deleteBookmark(bookmark: BookmarkEntity) = BookmarkSync.withMergeLock {
        if (isSubscribed()) {
            val item = delegate.getItemById(bookmark.bookUuid)
            item?.relativePath?.let { path ->
                SyncTaskFactory.createDeleteBookmarkTask(syncTaskRepository, bookmark, item?.title ?: "Unknown", path)
            }
        }
        delegate.deleteBookmark(bookmark)
    }

    override suspend fun saveExternalResource(externalResource: com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity) {
        val existing = delegate.getExternalResource(externalResource.libraryItemUuid, externalResource.providerName)
        if (existing != null) {
            if (existing.providerId == externalResource.providerId) {
                return
            }
            delegate.deleteExternalResource(externalResource.libraryItemUuid, externalResource.providerName)
            if (isSubscribed()) {
                SyncTaskFactory.createDeleteExternalResourceTask(syncTaskRepository, existing)
            }
        }
        delegate.saveExternalResource(externalResource)
        if (isSubscribed()) {
            SyncTaskFactory.createUploadExternalResourceTask(syncTaskRepository, externalResource)
        }
    }

    override suspend fun deleteExternalResource(itemUuid: String, provider: String) {
        val existing = delegate.getExternalResource(itemUuid, provider)
        if (existing != null) {
            delegate.deleteExternalResource(itemUuid, provider)
            if (isSubscribed()) {
                SyncTaskFactory.createDeleteExternalResourceTask(syncTaskRepository, existing)
            }
        }
    }

    private companion object {
        const val HARDCOVER = "hardcover"
    }
}
