package com.tortugapower.audiobookplayer.logic

import android.util.Log
import com.google.gson.stream.MalformedJsonException
import com.tortugapower.audiobookplayer.database.dao.LibraryDao
import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.database.entities.ItemType
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.network.ExternalService
import com.tortugapower.audiobookplayer.network.ExternalServiceFactory
import com.tortugapower.audiobookplayer.network.SessionExpiredException
import com.tortugapower.audiobookplayer.network.SharedSignInCapable
import com.tortugapower.audiobookplayer.network.StreamFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Playable media-server URLs, looked up when items are about to play or download.
 *
 * Jellyfin serves a whole item from one URL ([ExternalServiceUtils.downloadUrlFor]). AudiobookShelf serves
 * raw audio only per file: its item download is a zip for any book stored in a folder, and a file's id is
 * its inode, which changes whenever the file is replaced. So its files are asked for each time
 * ([ExternalService.getStreamFiles]) and never stored.
 *
 * A Jellyfin server saved here at several addresses is asked at which it answers now ([answering]), and the URL is there.
 *
 * A book plays from the media-server link that owns it ([owner]): its own, or, for a book inside a
 * streamed volume, the volume's. Items sharing an owner cost one lookup together.
 */
object MediaServerStreams {

    /**
     * A lookup sits on the playback path: an unreachable server (a home server away from home) must fall
     * through to the cloud copy quickly instead of waiting out the HTTP client's connect + read timeouts.
     */
    private const val LOOKUP_TIMEOUT_MS = 5_000L

    /** The item holding the media-server link that streams a book, and that link. */
    data class Owner(val item: LibraryItemEntity, val resource: ExternalResourceEntity)

    /**
     * URLs keyed by item uuid; items no saved server can serve are absent. [expiredServerId] is the saved server
     * whose session is over, so playback can offer to sign in again instead of reporting a generic failure.
     * [noFile] holds the items whose server answered but has no file for them (the item is gone, or has
     * several files but was imported as one book): asking again won't change that, unlike a failed lookup.
     * [unreachable] holds the items whose own server timed out or couldn't be reached: asking later may work,
     * unlike a server that answered with an error, or one that may not even have the item.
     * [serverMissing] holds the items whose server isn't here: none is saved at their address, and none that was asked
     * instead ([ExternalServiceUtils.candidates]) has them.
     */
    data class Lookup(
        val urls: Map<String, String>,
        val expiredServerId: Long?,
        val noFile: Set<String>,
        val unreachable: Set<String> = emptySet(),
        val serverMissing: Set<String> = emptySet(),
    ) {
        val sessionExpired: Boolean get() = expiredServerId != null
    }

    suspend fun lookUp(
        items: List<LibraryItemEntity>,
        libraryDao: LibraryDao,
        sessions: MediaServerSessions,
        serviceFor: (ExternalServiceType) -> ExternalService = ExternalServiceFactory::getService,
        timeoutMs: Long = LOOKUP_TIMEOUT_MS,
    ): Lookup {
        val membersByOwner = LinkedHashMap<String, Pair<Owner, MutableList<LibraryItemEntity>>>()
        // A volume's books share their parent and siblings: read each once per lookup, not once per book.
        val parents = mutableMapOf<String, Owner?>()
        val siblingsByVolume = mutableMapOf<String, List<LibraryItemEntity>>()
        for (item in items) {
            val owner = owner(item, libraryDao, parents) ?: continue
            membersByOwner.getOrPut(owner.item.uuid) { owner to mutableListOf() }.second.add(item)
        }

        val urls = mutableMapOf<String, String>()
        val noFile = mutableSetOf<String>()
        val unreachable = mutableSetOf<String>()
        val serverMissing = mutableSetOf<String>()
        var expiredServerId: Long? = null
        val saved = sessions.servers.allServers.first()
        // Servers that timed out, couldn't be reached or rejected the token: their other items would fail
        // the same way, one wait each (a folder of single books is one lookup per book).
        val given = ConcurrentHashMap<Long, Answer>()
        // Where each Jellyfin server at several addresses answers, by its rows: asked once too. Empty: nowhere.
        val answeringAt = mutableMapOf<Set<Long>, List<ExternalServerEntity>>()
        for ((owner, allMembers) in membersByOwner.values) {
            // A volume has no file of its own: asked for itself, there's nothing to look up.
            val members = allMembers.filterNot { it.uuid == owner.item.uuid && owner.item.type == ItemType.BOUND }
            if (members.isEmpty()) continue
            val type = ExternalServiceUtils.serviceTypeFor(owner.resource.providerName) ?: continue
            val hostId = owner.resource.hostId
            val isItsOwn = ExternalServiceUtils.serverForHost(saved, type, hostId) != null
            var candidates = ExternalServiceUtils.candidates(saved, type, hostId)
            if (isAtSeveralAddresses(candidates)) {
                val there = answeringAt.getOrPut(candidates.map { it.id }.toSet()) {
                    val service = serviceFor(type) as SharedSignInCapable
                    listOfNotNull(withTimeoutOrNull(timeoutMs) { answering(candidates, service).firstOrNull() })
                }
                // With no answer it's the first's, as if it were the only one: its request says what's wrong
                candidates = there.ifEmpty { candidates.take(1) }
            }
            val answer = firstWithFiles(candidates, isItsOwn) { server ->
                given[server.id] ?: ask(server, owner.resource.providerId, sessions, serviceFor(type), timeoutMs)
                    .also { if (it is Answer.Expired || it is Answer.Unreachable) given[server.id] = it }
            }
            // Nobody has it, and its own server isn't here to say so
            if ((answer == null || answer.isEmpty) && !isItsOwn) {
                members.mapTo(serverMissing) { it.uuid }
                continue
            }
            val (server, files) = when (answer) {
                is Answer.Files -> answer.server to answer.files
                is Answer.Expired -> { expiredServerId = answer.server.id; continue }
                Answer.Unreachable -> { if (isItsOwn) members.mapTo(unreachable) { it.uuid }; continue }
                Answer.Refused, null -> continue
            }
            if (files == null) {
                // One URL per item (Jellyfin): only an item's own link names it.
                if (members.any { it.uuid == owner.item.uuid }) {
                    ExternalServiceUtils.downloadUrlFor(server, owner.resource)?.let { urls[owner.item.uuid] = it }
                }
                members.filterNot { it.uuid in urls }.forEach { noFile += it.uuid }
                continue
            }
            val base = ExternalServiceUtils.sanitizeUrl(server.url)
            // The names the volume's books were imported under, rebuilt from the server's current files.
            val childNames by lazy { VirtualImportManager.volumeChildFileNames(files.map { it.name }) }
            for (member in members) {
                val file = if (member.uuid == owner.item.uuid) {
                    // A book plays one file. A multi-file item imported as a single book (before volumes)
                    // has no file of its own to play.
                    files.singleOrNull()
                } else {
                    fileForChild(member, owner.item, files, childNames, libraryDao, siblingsByVolume)
                }
                if (file != null) urls[member.uuid] = base + file.path else noFile += member.uuid
            }
        }
        return Lookup(urls, expiredServerId, noFile, unreachable, serverMissing)
    }

    /**
     * Whether [candidates] are one Jellyfin server at several addresses, where a request goes only once it's known which of
     * them is that server now ([answering]). An AudiobookShelf's are asked for the book itself: no other has its id.
     */
    fun isAtSeveralAddresses(candidates: List<ExternalServerEntity>): Boolean =
        candidates.size > 1 && candidates.first().type == ExternalServiceType.JELLYFIN

    /**
     * The ones of [addresses], all one server's, where it answers, each as it does. Asked at once, and without the token:
     * on somebody else's network the address at home is another device's.
     */
    fun answering(addresses: List<ExternalServerEntity>, service: SharedSignInCapable): Flow<ExternalServerEntity> =
        addresses.map { server ->
            flow { if (service.serverIdAt(server.url, server.customHeaders).equals(server.stableId, ignoreCase = true)) emit(server) }
        }.merge()

    /** What a server answered about an item */
    private sealed interface Answer {
        /** [files] is null when one URL serves the whole item (Jellyfin), empty when the server has none for it */
        class Files(val server: ExternalServerEntity, val files: List<StreamFile>?) : Answer
        class Expired(val server: ExternalServerEntity) : Answer
        data object Unreachable : Answer
        data object Refused : Answer

        val isEmpty: Boolean get() = this is Files && files?.isEmpty() == true
    }

    /**
     * Asks [servers] at once, and the first with files is the item's server: who has it is waited for, not everyone.
     * With none, gone from its own server ([isItsOwn]) at one address, the item is gone. A guess that couldn't tell may be
     * the one that has it, so it goes before the ones that don't. Null without servers.
     */
    private suspend fun firstWithFiles(
        servers: List<ExternalServerEntity>,
        isItsOwn: Boolean,
        ask: suspend (ExternalServerEntity) -> Answer,
    ): Answer? {
        val answers = mutableListOf<Answer>()
        return servers.map { flow { emit(ask(it)) } }.merge().onEach { answers += it }
            .firstOrNull { it is Answer.Files && !it.isEmpty }
            ?: answers.find { isItsOwn && it.isEmpty }
            ?: answers.find { it is Answer.Expired }
            ?: answers.find { it is Answer.Unreachable }
            ?: answers.find { it is Answer.Refused }
            ?: answers.firstOrNull()
    }

    private suspend fun ask(
        server: ExternalServerEntity,
        itemId: String,
        sessions: MediaServerSessions,
        service: ExternalService,
        timeoutMs: Long,
    ): Answer = try {
        // A timeout covers renewing the token too, which goes on for the next one to ask
        withTimeoutOrNull(timeoutMs) {
            sessions.send(server.id) { ready ->
                Answer.Files(server, service.getStreamFiles(ready.url, ready.token.orEmpty(), itemId, ready.customHeaders))
            }
        } ?: Answer.Unreachable.also { Log.w("MediaServerStreams", "Timed out looking up the files of $itemId") }
    } catch (e: CancellationException) {
        throw e
    } catch (_: SessionExpiredException) {
        Answer.Expired(server)
    } catch (e: MalformedJsonException) {
        // An IOException, but the server answered: with a page that isn't JSON (a proxy's login page)
        Log.w("MediaServerStreams", "The server answered the lookup of $itemId with something that isn't JSON", e)
        Answer.Refused
    } catch (e: IOException) {
        Log.w("MediaServerStreams", "Couldn't reach the server for $itemId", e)
        Answer.Unreachable
    } catch (e: Exception) {
        Log.w("MediaServerStreams", "Couldn't look up the files of $itemId", e)
        Answer.Refused
    }

    /**
     * The media-server link that streams [item] (or streamed it before a download): its own, or the one on
     * the BOUND volume it sits in. [item]'s own links must be loaded (`externalResources`). [parents] caches
     * the answer per parent path across calls.
     */
    suspend fun owner(item: LibraryItemEntity, libraryDao: LibraryDao, parents: MutableMap<String, Owner?> = mutableMapOf()): Owner? {
        item.externalResources.find(::streams)?.let { return Owner(item, it) }
        val parentPath = item.relativePath?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() } ?: return null
        // Not getOrPut: it would read again for a cached "no owner" (every book of a plain cloud volume).
        if (parentPath in parents) return parents[parentPath]
        val parent = libraryDao.getItemByPathWithResources(parentPath)
        val resource = parent?.takeIf { it.item.type == ItemType.BOUND }?.externalResources?.find(::streams)
        return resource?.let { Owner(parent.item.also { it.externalResources = parent.externalResources }, it) }
            .also { parents[parentPath] = it }
    }

    /**
     * Whether the book with [uuid] streams from a media server ([owner]: its own link or its volume's,
     * streamed or downloaded since). Its file reaches the cloud only once it's downloaded (the
     * download-finished hook), never from its registration (iOS `mediaServerProviderName`). A book
     * downloaded from the media-server browser is a plain local book even when it keeps a link to its
     * server, and uploads like one.
     */
    suspend fun isStreamed(uuid: String, libraryDao: LibraryDao): Boolean = ownerOf(uuid, libraryDao) != null

    /** [owner] for the item with [uuid], its links loaded here: the one entry point for "what streams it" */
    suspend fun ownerOf(uuid: String, libraryDao: LibraryDao): Owner? {
        val withResources = libraryDao.getItemByIdWithResources(uuid) ?: return null
        return owner(withResources.item.also { it.externalResources = withResources.externalResources }, libraryDao)
    }

    /** A media-server link that streams its item, or streamed it before a download */
    fun streams(resource: ExternalResourceEntity): Boolean =
        (resource.syncStatus == ExternalResourceEntity.STATUS_STREAM || resource.syncStatus == ExternalResourceEntity.STATUS_DOWNLOADED) &&
            ExternalServiceUtils.serviceTypeFor(resource.providerName) != null

    /**
     * The file a volume's [child] plays: the one its name was made from at import, else the file at the
     * child's position when the volume and the item have the same number of files.
     */
    private suspend fun fileForChild(
        child: LibraryItemEntity,
        volume: LibraryItemEntity,
        files: List<StreamFile>,
        childNames: List<String>,
        libraryDao: LibraryDao,
        siblingsByVolume: MutableMap<String, List<LibraryItemEntity>>,
    ): StreamFile? {
        val childName = child.originalFileName ?: child.relativePath?.substringAfterLast('/')
        files.getOrNull(childNames.indexOf(childName))?.let { return it }
        val volumePath = volume.relativePath ?: return null
        val siblings = siblingsByVolume.getOrPut(volumePath) {
            libraryDao.getItemsInPathSync(volumePath).filter { it.type == ItemType.BOOK }.sortedBy { it.orderRank }
        }
        if (siblings.size != files.size) return null
        return files.getOrNull(siblings.indexOfFirst { it.uuid == child.uuid })
    }
}
