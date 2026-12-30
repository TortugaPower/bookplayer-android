package com.tortugapower.audiobookplayer.database.dao

import androidx.room.*
import com.tortugapower.audiobookplayer.database.entities.BookmarkEntity
import com.tortugapower.audiobookplayer.database.entities.ChapterEntity
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.BookCompletionEntity
import kotlinx.coroutines.flow.Flow

/**
 * What a folder or volume holds, at any depth. The path is compared as text and never with LIKE, where `_` and `%` in a
 * name stand for other characters: "My_Books" also held what was in "My Books", and deleting it deleted both. LIKE
 * ignores the case of A-Z as well, and files don't.
 */
private const val IN_PATH = "substr(relativePath, 1, length(:path) + 1) = :path || '/'"

/** What a folder or volume holds itself, without its subfolders' contents. */
private const val DIRECTLY_IN_PATH = "$IN_PATH AND instr(substr(relativePath, length(:path) + 2), '/') = 0"

/** An item with that file name, wherever it is. Compared as text too: "01_intro.mp3" isn't "01-intro.mp3". */
private const val HAS_FILE_NAME = "(relativePath = :fileName OR substr(relativePath, -length(:fileName) - 1) = '/' || :fileName)"

@Dao
interface LibraryDao {
    @Query("SELECT * FROM library_items WHERE relativePath NOT LIKE '%/%' ORDER BY orderRank ASC")
    fun getRootItems(): Flow<List<LibraryItemEntity>>

    @Query("SELECT * FROM library_items WHERE $DIRECTLY_IN_PATH ORDER BY orderRank ASC")
    fun getItemsInPath(path: String): Flow<List<LibraryItemEntity>>

    @Query("SELECT * FROM library_items WHERE $DIRECTLY_IN_PATH ORDER BY orderRank ASC")
    suspend fun getItemsInPathSync(path: String): List<LibraryItemEntity>

    /**
     * A folder's direct children summed up for its roll-up ([LibraryContentsSync.recomputeFolder]), in one aggregate
     * read rather than loading them (iOS `calculateFolderProgress` fetches a sum and a count too).
     */
    @Query(
        """SELECT COUNT(*) AS count, COALESCE(SUM(duration), 0) AS duration, COALESCE(SUM(currentTime), 0) AS currentTime,
        COALESCE(SUM(CASE WHEN isFinished THEN 1.0 ELSE percentCompleted END), 0) AS progressSum,
        COALESCE(SUM(isFinished), 0) AS finishedCount
        FROM library_items WHERE $DIRECTLY_IN_PATH"""
    )
    suspend fun getFolderChildrenSummary(path: String): FolderChildrenSummary

    /**
     * The play date of the folders at [paths], in one statement: a playback save stamps every folder above the book,
     * and a write per folder made the library's lists read again once per folder level.
     */
    @Query("UPDATE library_items SET lastPlayDate = :lastPlayDate WHERE relativePath IN (:paths) AND type IN ('FOLDER', 'BOUND')")
    suspend fun setFoldersLastPlayDate(paths: List<String>, lastPlayDate: Long?)

    /** A folder's rolled-up columns; the rest of its row stays as it's stored now. */
    @Query(
        """UPDATE library_items SET duration = :duration, currentTime = :currentTime, author = :author,
        percentCompleted = :percentCompleted, isFinished = :isFinished WHERE uuid = :uuid"""
    )
    suspend fun setFolderRollUp(uuid: String, duration: Double, currentTime: Double, author: String?, percentCompleted: Double, isFinished: Boolean)

    @Query("SELECT * FROM library_items WHERE relativePath NOT LIKE '%/%' ORDER BY orderRank ASC")
    suspend fun getRootItemsSync(): List<LibraryItemEntity>

    @Query("SELECT * FROM library_items WHERE uuid = :uuid")
    suspend fun getItemById(uuid: String): LibraryItemEntity?

    @Query("SELECT * FROM library_items WHERE relativePath = :path LIMIT 1")
    suspend fun getItemByPath(path: String): LibraryItemEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM library_items WHERE type = 'BOOK' AND $HAS_FILE_NAME)")
    suspend fun existsWithFileName(fileName: String): Boolean

    @Query("SELECT * FROM library_items WHERE type = 'BOOK' AND $HAS_FILE_NAME LIMIT 1")
    suspend fun getItemByFileName(fileName: String): LibraryItemEntity?

    @Query("SELECT * FROM library_items WHERE type = 'FOLDER' AND relativePath NOT LIKE '%/%'")
    fun getRootFolders(): Flow<List<LibraryItemEntity>>

    @Query("SELECT * FROM library_items WHERE type = 'FOLDER' AND $DIRECTLY_IN_PATH")
    fun getFoldersInPath(path: String): Flow<List<LibraryItemEntity>>

    @Query("SELECT * FROM library_items WHERE type = 'BOOK' AND title LIKE '%' || :query || '%' ORDER BY title ASC")
    fun searchBooks(query: String): Flow<List<LibraryItemEntity>>

    @Query("SELECT * FROM library_items WHERE type = 'BOOK'")
    suspend fun getAllBooksSync(): List<LibraryItemEntity>

    @Query("SELECT COUNT(DISTINCT bookUuid) FROM book_completions")
    fun getCompletedBooksCount(): Flow<Int>

    @Insert
    suspend fun insertCompletion(completion: BookCompletionEntity)

    @Query("SELECT EXISTS(SELECT 1 FROM book_completions WHERE bookUuid = :bookUuid)")
    suspend fun hasCompletion(bookUuid: String): Boolean

    // One completion row per book: re-finishing (or two concurrent progress updates racing on the
    // same finish) must not grow the table. Transactional so check-then-insert can't interleave.
    @Transaction
    suspend fun insertCompletionIfMissing(completion: BookCompletionEntity) {
        if (!hasCompletion(completion.bookUuid)) {
            insertCompletion(completion)
        }
    }

    @Query("SELECT * FROM library_items")
    suspend fun getAllItemsSync(): List<LibraryItemEntity>

    /** Every item's uuid, without loading the items (the missing-items pass sends them all) */
    @Query("SELECT uuid FROM library_items WHERE uuid != ''")
    suspend fun getAllUuids(): List<String>

    /** Records whether the server holds [uuids] (LibraryItemEntity.serverKnown), in chunks a statement can bind */
    @Transaction
    suspend fun setServerKnown(uuids: Collection<String>, known: Boolean) {
        uuids.distinct().chunked(500).forEach { setServerKnownChunk(it, known) }
    }

    @Query("UPDATE library_items SET serverKnown = :known WHERE uuid IN (:uuids)")
    suspend fun setServerKnownChunk(uuids: List<String>, known: Boolean)

    /** Sign-out: the next account's server holds none of them */
    @Query("UPDATE library_items SET serverKnown = 0")
    suspend fun clearServerKnown()

    @Query("SELECT MAX(orderRank) FROM library_items WHERE relativePath NOT LIKE '%/%'")
    suspend fun getMaxRootOrderRank(): Int?

    @Query("SELECT MAX(orderRank) FROM library_items WHERE $DIRECTLY_IN_PATH")
    suspend fun getMaxPathOrderRank(path: String): Int?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertItem(item: LibraryItemEntity)

    @Update
    suspend fun updateItem(item: LibraryItemEntity)

    @Query("UPDATE library_items SET orderRank = :rank WHERE uuid = :uuid")
    suspend fun setOrderRank(uuid: String, rank: Int)

    /**
     * Ranks [uuids] in that order. In one transaction, so a list observing the table never sees part of the change,
     * and only the rank: writing whole items would undo a progress write that landed since they were read.
     */
    @Transaction
    suspend fun setOrderRanks(uuids: List<String>) {
        uuids.forEachIndexed { rank, uuid -> setOrderRank(uuid, rank) }
    }

    /**
     * A book's freshly issued links and nothing else: a media server's stream URL, or a cloud listing's signed file
     * URL with its cover's ([artworkURL]; the stored one is kept when null). The one way to store a link: it's local,
     * since the server issued it, so it's never synced; and it never goes through a whole-row update, which writes back
     * the row as read before the lookup (stale by then if a position was saved meanwhile) and, through
     * `SyncingLibraryRepository`, sends that row to the server as the book's progress.
     */
    @Query("UPDATE library_items SET remoteURL = :remoteURL, artworkURL = COALESCE(:artworkURL, artworkURL) WHERE uuid = :uuid")
    suspend fun updateLinks(uuid: String, remoteURL: String?, artworkURL: String?)

    @Delete
    suspend fun deleteItem(item: LibraryItemEntity)

    @Delete
    suspend fun deleteItems(items: List<LibraryItemEntity>)

    @Query("SELECT * FROM library_items WHERE $IN_PATH")
    suspend fun getDescendantsOfPath(path: String): List<LibraryItemEntity>

    @Query("SELECT * FROM chapters WHERE bookUuid = :bookUuid ORDER BY `index` ASC")
    fun getChaptersForBook(bookUuid: String): Flow<List<ChapterEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChapters(chapters: List<ChapterEntity>)

    @Query("DELETE FROM chapters WHERE bookUuid = :bookUuid")
    suspend fun deleteChaptersForBook(bookUuid: String)

    /**
     * Idempotently set a book's chapters. Delete-then-insert in one transaction so two concurrent
     * first-play back-fills of the same synced book (both passing an "is empty?" check) can't leave
     * duplicated rows — the last transaction wins with exactly one set. `ChapterEntity` has no unique
     * index on `(bookUuid, index)`, so `insertChapters`' REPLACE cannot dedupe on its own.
     */
    @Transaction
    suspend fun replaceChaptersForBook(bookUuid: String, chapters: List<ChapterEntity>) {
        // Chapter extraction runs asynchronously after a play/load; by the time it lands the book may
        // have been deleted or replaced by a sync pull (uuid churn). `chapters.bookUuid` is a FOREIGN KEY
        // to `library_items`, so inserting would fail the transaction and, unhandled, the process
        // (Sentry ANDROID-BOOKPLAYER-15). Checked inside the same transaction, so it cannot race the delete.
        if (getItemById(bookUuid) == null) return
        deleteChaptersForBook(bookUuid)
        insertChapters(chapters)
    }

    @Query("UPDATE library_items SET speed = :speed WHERE uuid = :uuid")
    suspend fun updateItemSpeed(uuid: String, speed: Double)

    /** The finished state and the position it moved to; the rest of the row stays as it's stored now. */
    @Query("UPDATE library_items SET isFinished = :isFinished, currentTime = :currentTime, percentCompleted = :percentCompleted WHERE uuid = :uuid")
    suspend fun setFinished(uuid: String, isFinished: Boolean, currentTime: Double, percentCompleted: Double)

    /**
     * A playback save: the position, its progress and the play date. The finished flag only turns on here, when the
     * book [reachedEnd]; a finished book keeps it. Its progress is the position's, finished or not, as iOS stores it:
     * screens show a finished book's 100% from the flag. One statement, so a write of the flag (Mark as finished) or
     * of another column made while playback saved isn't undone, as saving the whole row read before would.
     */
    @Query(
        """UPDATE library_items SET currentTime = :currentTime, lastPlayDate = :lastPlayDate,
        isFinished = (isFinished OR :reachedEnd), percentCompleted = :percentCompleted
        WHERE uuid = :uuid"""
    )
    suspend fun savePlaybackPosition(uuid: String, currentTime: Double, percentCompleted: Double, reachedEnd: Boolean, lastPlayDate: Long)

    /** The title and author; the rest of the row stays as it's stored now. */
    @Query("UPDATE library_items SET title = :title, author = :author WHERE uuid = :uuid")
    suspend fun setDetails(uuid: String, title: String, author: String?)

    /** The artwork; the rest of the row stays as it's stored now. */
    @Query("UPDATE library_items SET artworkURL = :artworkURL WHERE uuid = :uuid")
    suspend fun setArtwork(uuid: String, artworkURL: String?)

    @Query("SELECT * FROM bookmarks WHERE bookUuid = :bookUuid ORDER BY time ASC")
    fun getBookmarksForBook(bookUuid: String): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks WHERE bookUuid = :bookUuid AND time = :time LIMIT 1")
    suspend fun getBookmarkAtTime(bookUuid: String, time: Double): BookmarkEntity?

    /** The user's own bookmarks (the ones that sync) of these books, by time. At most 500 books per call. */
    @Query("SELECT * FROM bookmarks WHERE bookUuid IN (:bookUuids) AND type = 'USER' ORDER BY time ASC")
    suspend fun getUserBookmarksForBooks(bookUuids: List<String>): List<BookmarkEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBookmark(bookmark: BookmarkEntity): Long

    /**
     * Insert a bookmark only while its book still exists. The player keeps its item in memory, and a
     * sync pull can delete or replace the row underneath it (uuid churn); `bookmarks.bookUuid` is a
     * FOREIGN KEY to `library_items`, so inserting then would fail the transaction and, unhandled,
     * the process (Sentry ANDROID-BOOKPLAYER-23). Checked inside the same transaction, so it cannot
     * race the delete. Returns the new row id, or null when the book is gone and nothing was written.
     */
    @Transaction
    suspend fun insertBookmarkIfBookExists(bookmark: BookmarkEntity): Long? {
        if (getItemById(bookmark.bookUuid) == null) return null
        return insertBookmark(bookmark)
    }

    @Update
    suspend fun updateBookmark(bookmark: BookmarkEntity)

    @Delete
    suspend fun deleteBookmark(bookmark: BookmarkEntity)

    /**
     * Gives the item [oldUuid] the server's [newUuid]. The new row is stored first and every row that
     * points at the item moves to it before the old row is deleted: foreign keys are enforced, so
     * repointing first fails, and deleting first cascades the item's chapters, bookmarks, external
     * resources and listening sessions away. Returns false, changing nothing, when another item
     * already has [newUuid]; true otherwise, including when there's no local item to move (so a retry
     * after the item moved still moves its queued tasks).
     */
    @Transaction
    suspend fun migrateItemUuid(oldUuid: String, newUuid: String): Boolean {
        if (oldUuid == newUuid) return true
        val item = getItemById(oldUuid) ?: return true
        if (getItemById(newUuid) != null) return false

        insertItem(item.copy(uuid = newUuid))
        updateChaptersUuid(oldUuid, newUuid)
        updateBookmarksUuid(oldUuid, newUuid)
        updateExternalResourcesUuid(oldUuid, newUuid)
        updatePlaybackSessionsUuid(oldUuid, newUuid)
        updateCompletionsUuid(oldUuid, newUuid)
        updateChildrenParentUuid(oldUuid, newUuid)
        deleteItem(item)
        return true
    }

    @Query("UPDATE external_resources SET libraryItemUuid = :newUuid WHERE libraryItemUuid = :oldUuid")
    suspend fun updateExternalResourcesUuid(oldUuid: String, newUuid: String)

    @Query("UPDATE playback_sessions SET bookUuid = :newUuid WHERE bookUuid = :oldUuid")
    suspend fun updatePlaybackSessionsUuid(oldUuid: String, newUuid: String)

    @Query("UPDATE book_completions SET bookUuid = :newUuid WHERE bookUuid = :oldUuid")
    suspend fun updateCompletionsUuid(oldUuid: String, newUuid: String)

    @Query("UPDATE library_items SET parentFolderUuid = :newUuid WHERE parentFolderUuid = :oldUuid")
    suspend fun updateChildrenParentUuid(oldUuid: String, newUuid: String)

    @Query("UPDATE chapters SET bookUuid = :newUuid WHERE bookUuid = :oldUuid")
    suspend fun updateChaptersUuid(oldUuid: String, newUuid: String)

    @Query("UPDATE bookmarks SET bookUuid = :newUuid WHERE bookUuid = :oldUuid")
    suspend fun updateBookmarksUuid(oldUuid: String, newUuid: String)

    @Query("SELECT * FROM external_resources WHERE libraryItemUuid = :itemUuid AND providerName = :provider LIMIT 1")
    suspend fun getExternalResource(itemUuid: String, provider: String): com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity?

    @Query("SELECT * FROM external_resources WHERE providerName = :providerName AND providerId = :providerId LIMIT 1")
    suspend fun getExternalResourceByProvider(providerName: String, providerId: String): com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity?

    @Query("SELECT * FROM external_resources WHERE libraryItemUuid = :itemUuid")
    fun getExternalResourcesForBookFlow(itemUuid: String): Flow<List<com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity>>

    @Query("SELECT * FROM external_resources WHERE libraryItemUuid = :itemUuid")
    suspend fun getExternalResourcesForBookSync(itemUuid: String): List<com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertExternalResource(externalResource: com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity)

    /** Records that the link's file is on this device, touching nothing else on the row */
    @Query("UPDATE external_resources SET processedFile = 1 WHERE id = :id")
    suspend fun markExternalResourceFileProcessed(id: Long)

    /**
     * Insert a library item together with its external resource atomically — a failure in the second
     * insert must not leave an orphaned item without its backing resource (a stream item without its
     * "stream" resource is unplayable: resolveStreamingUrl has nothing to rebuild the URL from).
     */
    @Transaction
    suspend fun insertItemWithExternalResource(
        item: LibraryItemEntity,
        externalResource: com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity,
    ) {
        insertItem(item)
        insertExternalResource(externalResource)
    }

    /** A streamed volume in one step: its books are unplayable without the volume's "stream" resource. */
    @Transaction
    suspend fun insertVolumeWithExternalResource(
        volume: LibraryItemEntity,
        books: List<LibraryItemEntity>,
        externalResource: com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity,
    ) {
        insertItem(volume)
        books.forEach { insertItem(it) }
        insertExternalResource(externalResource)
    }

    @Query("DELETE FROM external_resources WHERE libraryItemUuid = :itemUuid AND providerName = :provider")
    suspend fun deleteExternalResource(itemUuid: String, provider: String)

    @Transaction
    @Query("SELECT * FROM library_items WHERE relativePath NOT LIKE '%/%' ORDER BY orderRank ASC")
    fun getRootItemsWithResources(): Flow<List<com.tortugapower.audiobookplayer.database.entities.LibraryItemWithExternalResources>>

    @Transaction
    @Query("SELECT * FROM library_items WHERE $DIRECTLY_IN_PATH ORDER BY orderRank ASC")
    fun getItemsInPathWithResources(path: String): Flow<List<com.tortugapower.audiobookplayer.database.entities.LibraryItemWithExternalResources>>

    @Transaction
    @Query("SELECT * FROM library_items WHERE type = 'BOOK' AND title LIKE '%' || :query || '%' ORDER BY title ASC")
    fun searchBooksWithResources(query: String): Flow<List<com.tortugapower.audiobookplayer.database.entities.LibraryItemWithExternalResources>>

    @Transaction
    @Query("SELECT * FROM library_items WHERE uuid = :uuid")
    suspend fun getItemByIdWithResources(uuid: String): com.tortugapower.audiobookplayer.database.entities.LibraryItemWithExternalResources?

    /** Callers pass at most 500: SQLite on API 28 binds 999 variables at most */
    @Transaction
    @Query("SELECT * FROM library_items WHERE uuid IN (:uuids)")
    suspend fun getItemsByIdsWithResources(uuids: List<String>): List<com.tortugapower.audiobookplayer.database.entities.LibraryItemWithExternalResources>

    @Transaction
    @Query("SELECT * FROM library_items WHERE relativePath = :path LIMIT 1")
    suspend fun getItemByPathWithResources(path: String): com.tortugapower.audiobookplayer.database.entities.LibraryItemWithExternalResources?

    @Transaction
    @Query("SELECT * FROM library_items WHERE $DIRECTLY_IN_PATH ORDER BY orderRank ASC")
    suspend fun getItemsInPathSyncWithResources(path: String): List<com.tortugapower.audiobookplayer.database.entities.LibraryItemWithExternalResources>

    /**
     * The home-screen widget's list: unfinished books and volumes, the last played first, then the never played ones.
     * A volume plays as one book, so its files are left out. The rtrim() is an item's folder, "Shelf/Dune/" for
     * "Shelf/Dune/1.mp3" (it drops the characters after the last slash), as SQLite has no function for that.
     */
    @Query(
        """SELECT * FROM library_items WHERE type IN ('BOOK', 'BOUND') AND isFinished = 0
        AND rtrim(relativePath, replace(relativePath, '/', '')) NOT IN
            (SELECT relativePath || '/' FROM library_items WHERE type = 'BOUND' AND relativePath IS NOT NULL)
        ORDER BY lastPlayDate IS NULL ASC, lastPlayDate DESC, title ASC LIMIT :limit"""
    )
    suspend fun getRecentUnfinishedSync(limit: Int): List<LibraryItemEntity>

    // Recently played PLAYABLE items — BOOK and BOUND (a multi-file audiobook you're actively listening
    // to must appear in Android Auto's Recent tab). Only actually-played items (lastPlayDate set), newest
    // first. Distinct from getRecentUnfinishedSync (unfinished only, used by the home-screen widget).
    @Query("SELECT * FROM library_items WHERE type IN ('BOOK', 'BOUND') AND lastPlayDate IS NOT NULL ORDER BY lastPlayDate DESC LIMIT :limit")
    suspend fun getRecentPlayedItemsSync(limit: Int): List<LibraryItemEntity>

    // Reactive variant: re-emits when the recent set changes (e.g. a contents sync writes lastPlayDate), so
    // the phone can re-publish the watch's recent list live instead of only on a playback change.
    @Query("SELECT * FROM library_items WHERE type IN ('BOOK', 'BOUND') AND lastPlayDate IS NOT NULL ORDER BY lastPlayDate DESC LIMIT :limit")
    fun getRecentPlayedItems(limit: Int): Flow<List<LibraryItemEntity>>

    // Global search over playable items (BOOK + BOUND, excludes folders) matching title OR author,
    // newest-played first — mirrors iOS LibraryService.searchAllBooks. Shared by Android Auto's in-car
    // search (suspend, capped) and the in-app library search tab (reactive Flow, with resources).
    // Distinct from searchBooks (BOOK + title only), which StorageManagementScreen uses to list all books.
    @Query("SELECT * FROM library_items WHERE type != 'FOLDER' AND (title LIKE '%' || :query || '%' OR author LIKE '%' || :query || '%') ORDER BY lastPlayDate DESC LIMIT :limit")
    suspend fun searchAllBooksSync(query: String, limit: Int): List<LibraryItemEntity>

    @Transaction
    @Query("SELECT * FROM library_items WHERE type != 'FOLDER' AND (title LIKE '%' || :query || '%' OR author LIKE '%' || :query || '%') ORDER BY lastPlayDate DESC")
    fun searchAllBooksWithResources(query: String): Flow<List<com.tortugapower.audiobookplayer.database.entities.LibraryItemWithExternalResources>>
}

/** [LibraryDao.getFolderChildrenSummary]: a folder's direct children, summed (progress in the local 0..1 fraction). */
data class FolderChildrenSummary(
    val count: Int,
    val duration: Double,
    val currentTime: Double,
    val progressSum: Double,
    val finishedCount: Int,
)
