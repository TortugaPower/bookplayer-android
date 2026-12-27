package com.tortugapower.audiobookplayer.logic

import android.util.Log
import com.tortugapower.audiobookplayer.database.dao.FolderChildrenSummary
import com.tortugapower.audiobookplayer.database.dao.LibraryDao
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.model.SyncableItem
import com.tortugapower.audiobookplayer.repository.SyncTaskRepository

/**
 * Single source of truth for persisting a server [SyncableItem] into the local library — upsert by
 * uuid (generating/matching one when the server omits it), plus external-resource reconciliation.
 *
 * Shared by [FetchContentsProcessor] (the background contents-sync task) and the playback path
 * (offloaded bound-book contents guard in `PlaybackManager.refreshRemoteUrlsIfNecessary`), so both
 * insert items identically. [syncTaskRepository] is optional: when null (playback path) the
 * path-conflict *task*-uuid migration is skipped — only the local DB uuid migration runs.
 */
object LibraryContentsSync {
    suspend fun upsertItem(
        libraryDao: LibraryDao,
        syncTaskRepository: SyncTaskRepository?,
        remote: SyncableItem,
        generatedUuids: MutableSet<String>,
        skipParentUpdate: Boolean = false
    ): Pair<String, Boolean> {
        var uuid = remote.uuid
        if (uuid.isNullOrEmpty()) {
            // Server doesn't have a UUID yet.
            // 1. Check if we already have this item locally by its path.
            val localByPath = libraryDao.getItemByPath(remote.relativePath)
            if (localByPath != null) {
                // Keep our local UUID, we'll send it to the server in matchUuids task.
                uuid = localByPath.uuid
                generatedUuids.add(uuid!!) // Prevent collisions in this sync session
            } else {
                // Truly new item. Generate a unique local UUID.
                do {
                    uuid = java.util.UUID.randomUUID().toString()
                } while (generatedUuids.contains(uuid))
                generatedUuids.add(uuid!!)
            }
        } else {
            // Server provided a UUID. Check for local mismatch by path.
            val localById = libraryDao.getItemById(uuid!!)
            if (localById == null) {
                val localByPath = libraryDao.getItemByPath(remote.relativePath)
                if (localByPath != null && localByPath.uuid != uuid) {
                    // Conflict found: same path, different UUID. Server wins.
                    Log.d("LibraryContentsSync", "⚔️ Path conflict for '${remote.title}': local=${localByPath.uuid} server=$uuid. Migrating...")
                    if (libraryDao.migrateItemUuid(localByPath.uuid, uuid!!)) {
                        syncTaskRepository?.migrateTaskUuid(localByPath.uuid, uuid!!)
                    }
                }
            }
        }

        val local = libraryDao.getItemById(uuid!!)
        val isNew = local == null

        val type = ItemType.entries.getOrNull(remote.type) ?: ItemType.BOOK

        val entity = LibraryItemEntity(
            uuid = uuid!!,
            title = remote.title,
            author = remote.details,
            duration = remote.duration,
            currentTime = remote.currentTime,
            percentCompleted = normalizedRemotePercent(remote),
            relativePath = remote.relativePath,
            remoteURL = remote.remoteURL,
            // Server artwork wins when it exists (the PRO thumbnail flow rewrites it server-side), but a
            // null from the server must NOT wipe LOCAL artwork the server never knew about — e.g. a
            // stream import's cover downloaded from the media server into Artworks/, or embedded art
            // (metadata uploads deliberately don't send the device-local path). Same principle as the
            // folder-details push: a fetch reflects server knowledge, it doesn't own device-local state.
            artworkURL = remote.artworkURL?.takeIf { it.isNotBlank() } ?: local?.artworkURL,
            originalFileName = remote.originalFileName,
            orderRank = remote.orderRank,
            isFinished = remote.isFinished,
            lastPlayDate = remote.lastPlayDateTimestamp?.let { (it * 1000).toLong() } ?: local?.lastPlayDate,
            parentFolderUuid = local?.parentFolderUuid,
            type = type,
            // The server just listed it
            serverKnown = true,
            // Same rule as artwork/lastPlayDate: a server null must not wipe a speed set on this device.
            speed = remote.speed ?: local?.speed
        )

        if (isNew) {
            libraryDao.insertItem(entity)
        } else {
            libraryDao.updateItem(entity)
        }

        if (!skipParentUpdate) {
            // Recursively update parents to sync their aggregate progress and metadata
            updateParentFolders(libraryDao, entity.relativePath)
        }

        // Sync external resources if provided
        val remoteResources = remote.externalResources
        if (remoteResources != null) {
            val localResources = libraryDao.getExternalResourcesForBookSync(uuid!!)
            val remoteProviders = remoteResources.map { it.providerName }.toSet()
            localResources.forEach { localRes ->
                if (localRes.providerName !in remoteProviders) {
                    libraryDao.deleteExternalResource(uuid!!, localRes.providerName)
                }
            }
            remoteResources.forEach { remoteRes ->
                val localRes = localResources.find { it.providerName == remoteRes.providerName }
                val resourceEntity = ExternalResourceEntity(
                    id = localRes?.id ?: 0L,
                    providerName = remoteRes.providerName,
                    providerId = remoteRes.providerId,
                    syncStatus = remoteRes.syncStatus,
                    lastSyncedAt = remoteRes.lastSyncedAt
                        ?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
                        ?: localRes?.lastSyncedAt,
                    processedFile = remoteRes.processedFile,
                    libraryItemUuid = uuid!!,
                    // A media server's pure-numeric hostId is by construction a legacy device-local
                    // rowid (its stable contract writes GUIDs or canonical URL keys, never bare
                    // integers) — ignored in favor of local knowledge so a fetch can't clobber the
                    // migration's rewritten values. Same local-wins philosophy as the artwork rule
                    // above. A Hardcover link's hostId is the account's Hardcover user id, a number
                    // by design (iOS writes the same), and never was a rowid: it's kept.
                    hostId = remoteRes.hostId
                        ?.takeUnless { remoteRes.providerName != "hardcover" && it.toLongOrNull() != null }
                        ?: localRes?.hostId
                )
                libraryDao.insertExternalResource(resourceEntity)
            }
        }

        return Pair(uuid!!, isNew)
    }

    /**
     * The local 0..1 progress fraction for a fetched item: the server's own, as iOS stores it
     * (`updateInfo`, `Book`/`Folder(syncItem:)`), for books and folders alike. A folder's is its
     * children's average, which both apps send (iOS `calculateFolderProgress`); worked out here from
     * its times, it would be the old position-sum. The server's scale is 0..100. A row an older
     * Android build sent as 0..1 reads near 0 until its next local save sends it again.
     */
    fun normalizedRemotePercent(remote: SyncableItem): Double = (remote.percentCompleted / 100.0).coerceIn(0.0, 1.0)

    /**
     * Recompute a FOLDER/BOUND row's aggregates from its direct children — the ONE implementation
     * shared by the walk-up ([updateParentFolders]), the batch ([updateParentFoldersBatch]), and the
     * move/delete/convert paths in RoomLibraryRepository, so the formats can't drift.
     *
     * Canonical LOCAL format for a container's `author` is the BARE child count ("3"): render
     * surfaces localize it (LibraryScreen / MiniPlayer / widget map numeric authors through plural
     * resources), and the server push formats a display string at the boundary
     * ([serverFolderDetails]) — the server stores client-written display text (iOS writes its
     * locale's "N files" there), never the bare count.
     *
     * A volume plays as one book, so its position, progress and finished flag are its own, saved on its row, and
     * playing it leaves its files as they were (as on iOS): only its length comes from them. Rolled up from its files,
     * a volume went back to 0 when a newly signed-in phone listed them, and the next play sent that to the server. Its
     * author can be one someone typed, so the count only fills in a missing one.
     */
    fun recomputeFolder(folder: LibraryItemEntity, children: FolderChildrenSummary) {
        folder.duration = children.duration
        if (folder.type == ItemType.BOUND) {
            if (folder.author.isNullOrBlank()) folder.author = children.count.toString()
            return
        }
        folder.currentTime = children.currentTime
        folder.author = children.count.toString()
        // iOS calculateFolderProgress: each child counts once, a finished one as all of it (a finished book keeps
        // its position, so the positions alone would show it part-way)
        folder.percentCompleted =
            if (children.count > 0) (children.progressSum / children.count).coerceIn(0.0, 1.0) else 0.0
        folder.isFinished = children.count > 0 && children.finishedCount == children.count
    }

    /**
     * Localized display form of a container's bare-count `author` for EVERY render surface —
     * library rows, mini player, widgets, Android Auto browse, the Wear remote payload, and the
     * watch's own standalone list — so they can't drift. Non-containers and non-numeric legacy
     * values pass through unchanged.
     */
    fun displayDetails(context: android.content.Context, type: ItemType, author: String?): String? {
        if (type != ItemType.FOLDER && type != ItemType.BOUND) return author
        val count = author?.toIntOrNull() ?: return author
        val plural = if (type == ItemType.BOUND) {
            com.tortugapower.audiobookplayer.core.R.plurals.library_bound_chapter_count
        } else {
            com.tortugapower.audiobookplayer.core.R.plurals.library_folder_item_count
        }
        return context.resources.getQuantityString(plural, count, count)
    }

    /**
     * Server-facing `details` for an item at push time: containers translate their bare-count
     * `author` into the display string the server/iOS expect ("N Files" / "N Chapters" — the format
     * Android always pushed); everything else (books, non-numeric legacy values) passes through.
     */
    fun serverFolderDetails(item: LibraryItemEntity): String {
        if (item.type != ItemType.FOLDER && item.type != ItemType.BOUND) return item.author ?: ""
        val count = item.author?.toIntOrNull() ?: return item.author ?: ""
        return if (item.type == ItemType.BOUND) {
            if (count == 1) "1 Chapter" else "$count Chapters"
        } else {
            if (count == 1) "1 File" else "$count Files"
        }
    }

    suspend fun updateParentFolders(libraryDao: LibraryDao, childPath: String?) {
        var path = childPath ?: return
        while (path.contains('/')) {
            path = path.substringBeforeLast('/')
            rollUp(libraryDao, path)
        }
    }

    /**
     * Rolls the folder at [path] up from its children: one aggregate read, and a write of its rolled-up columns only
     * when one changed, so an unchanged folder doesn't make the library's lists read again.
     */
    private suspend fun rollUp(libraryDao: LibraryDao, path: String) {
        val folder = libraryDao.getItemByPath(path) ?: return
        if (folder.type != ItemType.FOLDER && folder.type != ItemType.BOUND) return
        val before = folder.copy()
        recomputeFolder(folder, libraryDao.getFolderChildrenSummary(path))
        if (folder == before) return
        libraryDao.setFolderRollUp(
            folder.uuid, folder.duration, folder.currentTime, folder.author, folder.percentCompleted, folder.isFinished
        )
    }

    suspend fun updateParentFoldersBatch(libraryDao: LibraryDao, affectedPaths: Collection<String>) {
        val foldersToUpdate = mutableSetOf<String>()
        for (childPath in affectedPaths) {
            var path = childPath
            while (path.contains('/')) {
                path = path.substringBeforeLast('/')
                foldersToUpdate.add(path)
            }
        }

        // Sort folders by depth descending so that we update children folders before their parents!
        val sortedFolders = foldersToUpdate.sortedByDescending { it.count { char -> char == '/' } }

        for (path in sortedFolders) {
            rollUp(libraryDao, path)
        }
    }
}
