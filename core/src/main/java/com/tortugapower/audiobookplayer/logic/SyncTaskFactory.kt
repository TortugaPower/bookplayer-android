package com.tortugapower.audiobookplayer.logic

import com.google.gson.Gson
import com.tortugapower.audiobookplayer.database.entities.BookmarkEntity
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.SyncTaskEntity
import com.tortugapower.audiobookplayer.repository.SyncTaskRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

object SyncTaskFactory {
    private val gson = Gson()

    // Whole numbers read back whole (a rank, a play date in seconds), not as the doubles Gson defaults to.
    private val pendingGson = payloadGson()

    /** A Gson for a task's stored payload that reads whole numbers back whole, as they were written. */
    internal fun payloadGson(): Gson = com.google.gson.GsonBuilder()
        .setObjectToNumberStrategy(com.google.gson.ToNumberPolicy.LONG_OR_DOUBLE)
        .create()

    // One update merge at a time, as iOS merges inside its SyncQueueRepository actor with no await in between: a merge
    // reads the pending update and writes it back, and another running in between would lose one of the two's fields.
    private val updateMergeLock = Mutex()

    private fun pendingPayloadOf(task: SyncTaskEntity): Map<String, Any?> {
        val type = object : com.google.gson.reflect.TypeToken<Map<String, Any?>>() {}.type
        return runCatching { pendingGson.fromJson<Map<String, Any?>>(task.payload, type) }.getOrNull() ?: emptyMap()
    }

    const val QUEUE_SYNC = "sync"
    const val QUEUE_FILE = "file"
    const val QUEUE_HARDCOVER = "hardcover"
    // User preferences (library sort rules) sync on their own serial queue, independent of item sync
    // and file transfers, so a pref push/pull never waits behind (or blocks) library operations.
    const val QUEUE_PREFERENCES = "preferences"

    /**
     * Book file uploads, a lane of their own (iOS `uploadFile`): an hour-long upload never holds up the
     * file lane's downloads, and an account pause holds it with the other BookPlayer-server lanes.
     */
    const val QUEUE_UPLOAD = "upload"

    // Job Types (matching Swift models where applicable)
    const val JOB_UPLOAD_METADATA = "upload_metadata"
    const val JOB_UPDATE = "update"
    const val JOB_MOVE = "move"
    const val JOB_DELETE = "delete"
    const val JOB_DELETE_SHALLOW = "delete_shallow"
    const val JOB_SET_BOOKMARK = "set_bookmark"
    const val JOB_DELETE_BOOKMARK = "delete_bookmark"
    const val JOB_RENAME_FOLDER = "rename_folder"
    const val JOB_UPLOAD_ARTWORK = "upload_artwork"
    const val JOB_FETCH_CONTENTS = "fetch_contents"
    const val JOB_UPLOAD_FILE = "upload_file"
    const val JOB_QUEUE_FILE_UPLOAD = "queue_file_upload"
    const val JOB_DOWNLOAD_FILE = "download_file"
    const val JOB_MATCH_UUIDS = "match_uuids"
    const val JOB_HARDCOVER_AUTO_MATCH = "hardcover_auto_match"
    const val JOB_HARDCOVER_UPDATE_STATUS = "hardcover_update_status"
    const val JOB_HARDCOVER_UPDATE_PROGRESS = "hardcover_update_progress"
    const val JOB_UPLOAD_EXTERNAL_RESOURCE = "upload_external_resource"
    const val JOB_DELETE_EXTERNAL_RESOURCE = "delete_external_resource"
    const val JOB_EXTERNAL_UPDATE = "external_update"
    const val JOB_UPLOAD_PREFERENCE = "upload_preference"
    const val JOB_FETCH_PREFERENCES = "fetch_preferences"
    // A media-server connection saved on, or removed from, the BookPlayer API (IntegrationSync)
    const val JOB_PUT_INTEGRATION = "put_integration"
    const val JOB_DELETE_INTEGRATION = "delete_integration"

    // Jobs this build no longer runs: SyncTaskRetirement converts or drops what an older build queued
    // 1.2's stream-to-cloud pipe
    const val RETIRED_JOB_UPLOAD_STREAM_FILE = "upload_stream_file"
    const val RETIRED_JOB_SET_EXTERNAL_RESOURCE_TO_DOWNLOAD = "set_external_resource_to_download"
    // The path-based catch-up through `/v1/library/keys`, replaced by the first sync's missing-items pass
    const val RETIRED_JOB_SYNC_IDENTIFIERS = "sync_identifiers"

    suspend fun createUploadMetadataTask(repository: SyncTaskRepository, item: LibraryItemEntity) {
        val payload = mapOf(
            "uuid" to item.uuid,
            "title" to item.title,
            // Containers translate their bare-count author into the server display format ("N Files"/
            // "N Chapters") at this boundary; books pass through (LibraryContentsSync KDoc).
            "details" to LibraryContentsSync.serverFolderDetails(item),
            "relativePath" to item.relativePath,
            "originalFileName" to (item.originalFileName ?: ""),
            "duration" to item.duration,
            "currentTime" to item.currentTime,
            // The API/iOS convention is 0..100; the local column is the 0..1 fraction.
            "percentCompleted" to item.percentCompleted * 100.0,
            "isFinished" to item.isFinished,
            "orderRank" to item.orderRank,
            // Epoch SECONDS (local column is ms), matching iOS/the API — without it the server's
            // last_play_date never advances from Android, breaking cross-device "recently played".
            "lastPlayDateTimestamp" to item.lastPlayDate?.let { it / 1000 },
            "type" to item.type.ordinal,
            // Per-book speed (iOS registers items with theirs); null is dropped by Gson.
            "speed" to item.speed
        )
        enqueue(repository, QUEUE_SYNC, JOB_UPLOAD_METADATA, item.uuid, payload)
    }

    /**
     * Queue an update of [item]'s [fields] (`POST /v1/library`, which writes only the fields sent): what the change
     * touched, from [ItemUpdateFields], as iOS sends. Every other field is left out, so this device's copy of it
     * can't overwrite a newer one from another device. A null field is left out too: absent means unchanged. The
     * item's path goes with it, as on iOS, for the queued-tasks list; the server finds the item by its uuid.
     *
     * Merges into the item's pending update field by field (iOS `TasksDataManager.updateTaskModel`): a field queued
     * before and not in [fields] still goes up, with the newer value of any field in both. Except the path, which
     * keeps the pending update's, as iOS does: that update can sit ahead of a move queued since, and goes up
     * before the server has moved the item. Not every server lookup is by uuid yet. Merges run one at a time, so two
     * at once (a playback save and a reorder) both reach the server, and queue one task when none was pending.
     */
    suspend fun createUpdateTask(repository: SyncTaskRepository, item: LibraryItemEntity, fields: Map<String, Any?>) {
        val payload = (mapOf("uuid" to item.uuid, "relativePath" to item.relativePath) + fields)
            .filterValues { it != null }

        updateMergeLock.withLock {
            val existingTask = repository.getPendingTaskByTypeAndTaskId(JOB_UPDATE, item.uuid)
            if (existingTask != null &&
                repository.updatePendingTaskPayload(existingTask, gson.toJson(mergedUpdate(pendingPayloadOf(existingTask), payload)))
            ) {
                android.util.Log.d("SyncTaskFactory", "🔄 Merging update task for item: ${item.uuid}")
            } else {
                enqueue(repository, QUEUE_SYNC, JOB_UPDATE, item.uuid, payload)
            }
        }
    }

    /** [pending] with [update]'s fields over it, and [pending]'s path (none if it had none). */
    private fun mergedUpdate(pending: Map<String, Any?>, update: Map<String, Any?>): Map<String, Any?> =
        (pending + update - "relativePath") + pending.filterKeys { it == "relativePath" }

    suspend fun createMoveTask(repository: SyncTaskRepository, item: LibraryItemEntity, origin: String, destination: String) {
        val payload = mapOf(
            "uuid" to item.uuid,
            "title" to item.title,
            "origin" to origin,
            "destination" to destination,
            "relativePath" to item.relativePath
        )
        enqueue(repository, QUEUE_SYNC, JOB_MOVE, item.uuid, payload)
    }

    /**
     * iOS-parity shallow folder delete ("Delete folder only"): tells the server to move the
     * folder's contents up into its parent (the root for a top-level folder) and drop the folder row
     * (DELETE /v1/library/folder_in_out — the same endpoint iOS's shallowDelete job hits).
     */
    suspend fun createShallowDeleteTask(repository: SyncTaskRepository, item: LibraryItemEntity) {
        val payload = mapOf(
            "uuid" to item.uuid,
            "title" to item.title,
            "relativePath" to item.relativePath
        )
        enqueue(repository, QUEUE_SYNC, JOB_DELETE_SHALLOW, item.uuid, payload)
    }

    suspend fun createDeleteTask(repository: SyncTaskRepository, item: LibraryItemEntity) {
        val payload = mapOf(
            "uuid" to item.uuid,
            "title" to item.title,
            "relativePath" to item.relativePath
        )
        enqueue(repository, QUEUE_SYNC, JOB_DELETE, item.uuid, payload)
    }

    suspend fun createSetBookmarkTask(repository: SyncTaskRepository, bookmark: BookmarkEntity, title: String, path: String) {
        val payload = mapOf(
            "uuid" to bookmark.bookUuid,
            "bookmarkId" to bookmark.id.toString(),
            "title" to title,
            "relativePath" to path,
            "time" to bookmark.time,
            "note" to (bookmark.note ?: "")
        )

        val existingTask = repository.getPendingTaskByTypeAndTaskId(JOB_SET_BOOKMARK, bookmark.bookUuid)
        if (existingTask != null) {
            // Check if it's the same bookmark ID by looking at the existing payload
            val existingPayloadType = object : com.google.gson.reflect.TypeToken<Map<String, Any?>>() {}.type
            val existingPayload: Map<String, Any?> = gson.fromJson(existingTask.payload, existingPayloadType)
            if (existingPayload["bookmarkId"] == bookmark.id.toString() &&
                repository.updatePendingTaskPayload(existingTask, gson.toJson(payload))
            ) {
                android.util.Log.d("SyncTaskFactory", "🔄 Merging set_bookmark task for bookmark: ${bookmark.id}")
                return
            }
        }
        
        enqueue(repository, QUEUE_SYNC, JOB_SET_BOOKMARK, bookmark.bookUuid, payload)
    }

    suspend fun createDeleteBookmarkTask(repository: SyncTaskRepository, bookmark: BookmarkEntity, title: String, path: String) {
        val payload = mapOf(
            "uuid" to bookmark.bookUuid,
            "bookmarkId" to bookmark.id.toString(),
            "title" to title,
            "relativePath" to path,
            "time" to bookmark.time
        )
        enqueue(repository, QUEUE_SYNC, JOB_DELETE_BOOKMARK, bookmark.bookUuid, payload)
    }

    suspend fun createRenameFolderTask(repository: SyncTaskRepository, folder: LibraryItemEntity, newName: String) {
        val payload = mapOf(
            "uuid" to folder.uuid,
            "title" to folder.title,
            "relativePath" to folder.relativePath,
            "name" to newName
        )
        enqueue(repository, QUEUE_SYNC, JOB_RENAME_FOLDER, folder.uuid, payload)
    }

    suspend fun createUploadArtworkTask(repository: SyncTaskRepository, item: LibraryItemEntity) {
        val payload = mapOf(
            "uuid" to item.uuid,
            "title" to item.title,
            "relativePath" to item.relativePath,
            "filePath" to (item.artworkURL ?: "")
        )
        // The sync lane (iOS): behind the item's registration, so the server never gets the cover first
        enqueue(repository, QUEUE_SYNC, JOB_UPLOAD_ARTWORK, item.uuid, payload)
    }

    /**
     * [canDelete] lets the listing remove the level's local items it lacks: every caller says whether its
     * listing may (a first sync's, or anything before it on the phone, may not).
     */
    suspend fun createFetchContentsTask(repository: SyncTaskRepository, path: String?, force: Boolean = false, canDelete: Boolean): Boolean {
        if (!force) {
            // Only fetch if the sync queue is empty to avoid desyncs with local actions: a parked task
            // counts, since the listing would undo a change the server never got. An account pause in any
            // lane holds the sync lane too, so a fetch queued now would only wait.
            if (repository.countQueuedTasksInQueue(QUEUE_SYNC) > 0 || repository.hasAccountPause()) {
                android.util.Log.d("SyncTaskFactory", "⏭️ Skipping fetch_contents: sync queue not empty")
                return false
            }

            if (!SyncStatusManager.checkAndMarkFetchContents(path ?: "root")) return false
        }

        val formattedPath = if (path.isNullOrEmpty()) "" else if (path.endsWith("/")) path else "$path/"

        val payload = mapOf(
            "title" to (path?.substringAfterLast('/') ?: "Library Root"),
            "relativePath" to formattedPath,
            "canDelete" to canDelete
        )
        enqueue(repository, QUEUE_SYNC, JOB_FETCH_CONTENTS, path ?: "root", payload)
        return true
    }

    /**
     * Uploads the book's file as a multipart upload ([MultipartUploadProcessor]). The task names the book
     * by uuid; the file is found again on every run. Title and path are for the Queued Tasks row.
     */
    suspend fun createUploadFileTask(repository: SyncTaskRepository, item: LibraryItemEntity) {
        val payload = mapOf(
            "uuid" to item.uuid,
            "title" to item.title,
            "relativePath" to item.relativePath,
        )
        enqueue(repository, QUEUE_UPLOAD, JOB_UPLOAD_FILE, item.uuid, payload)
    }

    /**
     * Queues the book's file upload from the sync lane, after the tasks ahead of it there (iOS
     * `externalResourceToDownload`): for a streamed media-server book, whose registration never asks for its
     * file, once it's downloaded ([DownloadFileProcessor]) or registered again. No server call of its own.
     */
    suspend fun createQueueFileUploadTask(repository: SyncTaskRepository, item: LibraryItemEntity) {
        val payload = mapOf(
            "uuid" to item.uuid,
            "title" to item.title,
            "relativePath" to item.relativePath,
        )
        enqueue(repository, QUEUE_SYNC, JOB_QUEUE_FILE_UPLOAD, item.uuid, payload)
    }

    suspend fun createDownloadFileTask(repository: SyncTaskRepository, item: LibraryItemEntity) {
        val payload = mapOf(
            "uuid" to item.uuid,
            "title" to item.title,
            "relativePath" to item.relativePath,
            "remoteURL" to (item.remoteURL ?: "")
        )
        enqueue(repository, QUEUE_FILE, JOB_DOWNLOAD_FILE, item.uuid, payload)
    }

    /** One match_uuids task per request the API accepts ([MatchUuidsBatching]: 1,000 items, under its 100 KB body) */
    suspend fun createMatchUuidsTask(repository: SyncTaskRepository, items: Map<String, String>) {
        // items is a map of relativePath -> generatedUuid, one task per request the API accepts
        MatchUuidsBatching.batches(items).forEach { batch ->
            val payload = mapOf("items" to batch)
            // Use a unique ID for this task to avoid duplicates if multiple fetches generate IDs
            val taskId = "match_${java.util.UUID.randomUUID().toString().take(8)}"
            enqueue(repository, QUEUE_SYNC, JOB_MATCH_UUIDS, taskId, payload)
        }
    }

    /**
     * One import's items, matched together (iOS parity: HardcoverService.processAutoMatch), so the ones that
     * all match the same Hardcover book are skipped instead of all being linked to it. Tasks queued before
     * this carried one `itemUuid`.
     */
    suspend fun createHardcoverAutoMatchTask(repository: SyncTaskRepository, items: List<LibraryItemEntity>) {
        val first = items.firstOrNull() ?: return
        val payload = mapOf(
            "itemUuids" to items.map { it.uuid },
            // What the Queued Tasks screen shows: the first item, and how many more.
            "title" to if (items.size == 1) first.title else "${first.title} (+${items.size - 1})"
        )
        enqueue(repository, QUEUE_HARDCOVER, JOB_HARDCOVER_AUTO_MATCH, "hardcover_match_${first.uuid}", payload)
    }

    suspend fun createHardcoverUpdateStatusTask(repository: SyncTaskRepository, itemUuid: String, status: Int) {
        val payload = mapOf(
            "itemUuid" to itemUuid,
            "status" to status
        )
        enqueue(repository, QUEUE_HARDCOVER, JOB_HARDCOVER_UPDATE_STATUS, "${itemUuid}_$status", payload)
    }

    suspend fun createDeleteExternalResourceTask(
        repository: SyncTaskRepository,
        externalResource: ExternalResourceEntity
    ) {
        val taskId = "${externalResource.libraryItemUuid}_${externalResource.providerName}_delete"
        val existing = repository.getPendingTaskByTypeAndTaskId(JOB_DELETE_EXTERNAL_RESOURCE, taskId)
        if (existing != null) return

        val payload = mapOf(
            "uuid" to externalResource.libraryItemUuid,
            "providerName" to externalResource.providerName,
            "providerId" to externalResource.providerId
        )
        enqueue(repository, QUEUE_SYNC, JOB_DELETE_EXTERNAL_RESOURCE, taskId, payload)
    }

    suspend fun createUploadExternalResourceTask(
        repository: SyncTaskRepository,
        externalResource: ExternalResourceEntity
    ) {
        val taskId = "${externalResource.libraryItemUuid}_${externalResource.providerName}"
        val existing = repository.getPendingTaskByTypeAndTaskId(JOB_UPLOAD_EXTERNAL_RESOURCE, taskId)
        if (existing != null) return

        val payload = mapOf(
            "id" to java.util.UUID.randomUUID().toString(),
            "uuid" to externalResource.libraryItemUuid,
            "providerId" to externalResource.providerId,
            "providerName" to externalResource.providerName,
            "syncStatus" to externalResource.syncStatus,
            "processedFile" to externalResource.processedFile,
            "lastSyncedAt" to externalResource.lastSyncedAt,
            "hostId" to externalResource.hostId
        )
        enqueue(repository, QUEUE_SYNC, JOB_UPLOAD_EXTERNAL_RESOURCE, taskId, payload)
    }

    suspend fun createExternalUpdateTask(
        repository: SyncTaskRepository,
        libraryItemUuid: String,
        providerName: String,
        providerId: String,
        hostId: String?,
        currentTime: Double,
        percentCompleted: Double,
        // Epoch ms of the save this push carries (the item's lastPlayDate); the server's "last played".
        lastPlayDate: Long?
    ) {
        val taskId = "${libraryItemUuid}_${providerId}"
        val queueKey = providerName.lowercase()
        val payload = mapOf(
            "uuid" to libraryItemUuid,
            "providerName" to providerName,
            "providerId" to providerId,
            "hostId" to hostId,
            "currentTime" to currentTime,
            "percentCompleted" to percentCompleted,
            "lastPlayDate" to lastPlayDate
        )
        val existingTask = repository.getPendingTaskByTypeAndTaskId(JOB_EXTERNAL_UPDATE, taskId)
        if (existingTask != null && repository.updatePendingTaskPayload(existingTask, gson.toJson(payload))) {
            android.util.Log.d("SyncTaskFactory", "🔄 Merging external update task for $taskId in queue $queueKey")
        } else {
            enqueue(repository, queueKey, JOB_EXTERNAL_UPDATE, taskId, payload)
        }
    }

    /**
     * A linked book's listening percentage (0–100) for its read on Hardcover (HardcoverProgressSync), whose run sets
     * the book Currently Reading first once it's past the reading threshold. One task per book: a newer percentage
     * replaces a waiting one's. In the Hardcover lane.
     */
    suspend fun createHardcoverProgressTask(repository: SyncTaskRepository, itemUuid: String, percent: Double) {
        val payload = mapOf("itemUuid" to itemUuid, "percent" to percent)
        val existing = repository.getPendingTaskByTypeAndTaskId(JOB_HARDCOVER_UPDATE_PROGRESS, itemUuid)
        if (existing != null && repository.updatePendingTaskPayload(existing, gson.toJson(payload))) return
        enqueue(repository, QUEUE_HARDCOVER, JOB_HARDCOVER_UPDATE_PROGRESS, itemUuid, payload)
    }

    /** The book moved where nothing is sent (back to the start, or the end): its waiting percentage is stale. */
    suspend fun dropHardcoverProgressTask(repository: SyncTaskRepository, itemUuid: String) {
        repository.getPendingTaskByTypeAndTaskId(JOB_HARDCOVER_UPDATE_PROGRESS, itemUuid)?.let { repository.deleteTask(it) }
    }

    /**
     * Push one preference level (root or a folder) to the server. Keyed by the preference key so
     * rapid changes to the same level coalesce onto a single pending task (last write wins) — the
     * same merge [createUpdateTask] uses for items. A parked push of the same key is superseded:
     * resumed later, it would send the older value over this one.
     */
    suspend fun createUploadPreferenceTask(repository: SyncTaskRepository, key: String, value: String, changedAt: Long?) {
        repository.deleteParkedTasks(JOB_UPLOAD_PREFERENCE, key)
        // When the value changed here (PreferenceChanges): the upload clears that change, not a later one
        val payload = mapOf("key" to key, "value" to value, "changedAt" to changedAt)
        val existing = repository.getPendingTaskByTypeAndTaskId(JOB_UPLOAD_PREFERENCE, key)
        if (existing == null || !repository.updatePendingTaskPayload(existing, gson.toJson(payload))) {
            enqueue(repository, QUEUE_PREFERENCES, JOB_UPLOAD_PREFERENCE, key, payload)
        }
    }

    /**
     * Pull the user's preferences from the server. Skipped (unless [force]) when we still have an
     * unsynced preference push queued, parked ones included — the local store is the source of truth,
     * so a pull must never clobber a change we haven't sent yet. Debounced to one per 60 s per launch, like fetch_contents.
     * A [force]d pull (app foreground, login, upgrade — iOS parity) skips both checks and starts the
     * cooldown itself; PreferenceFetchProcessor still leaves every key with a queued upload alone.
     */
    suspend fun createFetchPreferencesTask(repository: SyncTaskRepository, force: Boolean = false): Boolean {
        if (!force) {
            if (repository.countQueuedTasksByType(JOB_UPLOAD_PREFERENCE) > 0) return false
            if (!SyncStatusManager.checkAndMarkFetchPreferences()) return false
        } else {
            SyncStatusManager.markFetchPreferences()
        }
        // Singleton task — one pending pull is enough.
        if (repository.getPendingTaskByTypeAndTaskId(JOB_FETCH_PREFERENCES, PREFERENCES_TASK_ID) != null) return true
        enqueue(repository, QUEUE_PREFERENCES, JOB_FETCH_PREFERENCES, PREFERENCES_TASK_ID, emptyMap<String, Any?>())
        return true
    }

    const val PREFERENCES_TASK_ID = "all_preferences"

    /**
     * Save the connection with [hostId] on the API (IntegrationSync), in the preferences lane: the account's settings,
     * which an account pause holds and a lapse or sign-out wipes. The payload names the server, never its details:
     * the processor reads the saved row when it runs, so the task table never holds the custom headers' values (the
     * servers table keeps them encrypted), and a later change goes up with it. One task per server: a queued one
     * already sends the latest details, and a queued removal of it is superseded.
     */
    suspend fun createPutIntegrationTask(repository: SyncTaskRepository, hostId: String, serverId: Long) {
        repository.getPendingTaskByTypeAndTaskId(JOB_DELETE_INTEGRATION, hostId)?.let { repository.deleteTask(it) }
        if (repository.getPendingTaskByTypeAndTaskId(JOB_PUT_INTEGRATION, hostId) != null) return
        enqueue(repository, QUEUE_PREFERENCES, JOB_PUT_INTEGRATION, hostId, mapOf("hostId" to hostId, "serverId" to serverId))
    }

    /** Remove the connection with [hostId] from the API (IntegrationSync); supersedes a queued save of it */
    suspend fun createDeleteIntegrationTask(repository: SyncTaskRepository, hostId: String) {
        repository.getPendingTaskByTypeAndTaskId(JOB_PUT_INTEGRATION, hostId)?.let { repository.deleteTask(it) }
        if (repository.getPendingTaskByTypeAndTaskId(JOB_DELETE_INTEGRATION, hostId) != null) return
        enqueue(repository, QUEUE_PREFERENCES, JOB_DELETE_INTEGRATION, hostId, mapOf("hostId" to hostId))
    }

    private suspend fun enqueue(
        repository: SyncTaskRepository,
        queueKey: String,
        jobType: String,
        taskId: String,
        payload: Map<String, Any?>
    ) {
        val task = SyncTaskEntity(
            id = UUID.randomUUID().toString(),
            taskID = taskId,
            queueKey = queueKey,
            jobType = jobType,
            position = 0, // assigned at insert (SyncTaskDao.insertAtEnd): a lane runs in stored order
            payload = gson.toJson(payload)
        )
        android.util.Log.d("SyncTaskFactory", "📝 Enqueuing task: $jobType into $queueKey queue [TaskID: $taskId]")
        repository.saveTask(task)
    }
}
