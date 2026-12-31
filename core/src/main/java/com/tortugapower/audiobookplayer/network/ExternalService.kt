package com.tortugapower.audiobookplayer.network

import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.LibraryItemEntity
import com.tortugapower.audiobookplayer.model.ExternalLibraryItem
import java.io.IOException

interface ExternalService {
    /**
     * Validates that a server is reachable at [url] and asks it which sign-in methods it offers, before
     * any credentials exist. Nothing is persisted; the result feeds the connection flow's routing
     * (`ConnectionRouting.decide`). Never throws for server/network failures — those come back as
     * [ProbeResult.Failure] with a typed [ConnectionError].
     */
    suspend fun probe(url: String, headers: Map<String, String>? = null): ProbeResult

    suspend fun connect(url: String, username: String? = null, password: String? = null, headers: Map<String, String>? = null): ConnectionResult

    /**
     * The server's selectable libraries. Which libraries qualify is service-specific and mirrors
     * iOS deliberately: Jellyfin returns ALL user views with no media-type filter (audiobooks
     * often live in music-typed or untyped views, so filtering risks hiding the real library);
     * Audiobookshelf returns only `mediaType == "book"` libraries (drops podcasts).
     */
    suspend fun getLibraries(url: String, token: String, headers: Map<String, String>? = null): List<ExternalLibraryInfo>

    suspend fun getLibrary(url: String, token: String, startIndex: Int = 0, limit: Int = 50, headers: Map<String, String>? = null, libraryId: String? = null): LibraryResult
    /**
     * The REAL audio file extension (no leading dot) of each requested item, keyed by the item's id on the
     * server. List responses don't carry audio-file metadata, so a virtual import hydrates its selection
     * through this before naming anything; an id absent from the result has no audio file the server
     * knows about and is skipped — an extension is never guessed. Mirrors iOS's `fetchItems(ids:)`.
     */
    suspend fun getFileExtensions(url: String, token: String, ids: List<String>, headers: Map<String, String>? = null): Map<String, String>

    /**
     * [getFileExtensions], plus the audio files of each requested item made of several (imported as a volume
     * of one book per file). Same keys and skipping as [getFileExtensions]; one file per item by default
     * (Jellyfin). Asked once, at import: the files' playable URLs are looked up later ([getStreamFiles]).
     */
    suspend fun getStreamImportInfo(url: String, token: String, ids: List<String>, headers: Map<String, String>? = null): Map<String, StreamImportInfo> =
        getFileExtensions(url, token, ids, headers).mapValues { (_, extension) -> StreamImportInfo(extension, emptyList()) }
    suspend fun getStreamUrl(url: String, token: String, item: LibraryItemEntity): String

    /**
     * The audio files the server plays item [itemId] from, in playback order — or null when the service
     * serves a whole item from one URL ([com.tortugapower.audiobookplayer.logic.ExternalServiceUtils.downloadUrlFor]),
     * which is Jellyfin. Asked when a stream is about to play or download and never stored: AudiobookShelf
     * identifies a file by its inode, which changes whenever the file is replaced. An empty list means the
     * server no longer has the item.
     */
    suspend fun getStreamFiles(url: String, token: String, itemId: String, headers: Map<String, String>? = null): List<StreamFile>? = null
    suspend fun getThumbnailUrl(url: String, token: String, item: LibraryItemEntity): String?

    /**
     * Best-effort revocation of [server]'s sign-in, which is being discarded (server deleted, or replaced by a
     * re-auth). Fire-and-forget: implementations swallow failures — it is being dropped locally either way.
     */
    suspend fun revokeToken(server: ExternalServerEntity)
}

/**
 * One playable file of a media-server item. [path] is relative to the saved server URL (so a server
 * behind a reverse-proxy subpath keeps working); [name] is the file's path inside the item's folder,
 * unique within the item.
 */
data class StreamFile(val path: String, val name: String, val duration: Double)

/** An item's REAL file extension, and its audio files when it has more than one (else empty). */
data class StreamImportInfo(val extension: String, val files: List<StreamFile>)

data class LibraryResult(
    val items: List<ExternalLibraryItem>,
    val totalCount: Int
)

/** A selectable library on an external server, as shown in the library picker. */
data class ExternalLibraryInfo(
    val id: String,
    val name: String,
    val artworkUrl: String? = null,
    /** Optional caption under the name (e.g. ABS shows "Audiobook library"); null for none. */
    val subtitleResId: Int? = null,
    /** The server's self-reported id, which Jellyfin tells with each library */
    val serverStableId: String? = null
)

/**
 * Thrown when an authenticated call to a SAVED external server returns 401/403: the token it was sent with is no
 * longer valid. From [com.tortugapower.audiobookplayer.logic.MediaServerSessions], which tried another one, it means
 * the user must sign in again to the server saved as [serverId]. Never thrown from [ExternalService.connect]
 * (pre-save sign-in failures stay [ConnectionResult.Failure], matching iOS). An [IOException], so that it can
 * come out of an OkHttp call or a player's data source.
 *
 * [tokenRefused] is false for a 403, which says nothing of the token: a user kept out at this hour, a proxy in front.
 */
class SessionExpiredException(val serverId: Long? = null, val tokenRefused: Boolean = true) : IOException("Session expired")

/**
 * What a server told us it can do, so the UI only offers sign-in methods that can actually work.
 * Defaults are the failure-safe direction: when a probe can't answer, offering a password form that
 * might work beats hiding the only sign-in path a server may have.
 */
data class ServerCapabilities(
    /**
     * Whether the server accepts username/password at all. AudiobookShelf admins can disable local
     * auth outright (SSO-only servers), and `/status` then omits `"local"` from `authMethods`.
     * Jellyfin's core API always accepts it.
     */
    val supportsPassword: Boolean = true,
    /** AudiobookShelf: an OpenID provider is configured (`authMethods` contains `"openid"`). */
    val supportsOidc: Boolean = false,
    /** The provider button label ABS's own web UI shows (`authFormData.authOpenIDButtonText`), when set. */
    val oidcButtonText: String? = null,
    /** Jellyfin: `/QuickConnect/Enabled` answered `true`. Admins can switch the feature off. */
    val quickConnectEnabled: Boolean = false,
)

/**
 * A validated-but-not-yet-signed-in server: what the probe learned, held by the flow across the
 * Connect → sign-in transition. Mirrors iOS's `PendingServer` / `pingedURL`: credentials only ever go
 * to the address that was probed, so an edit between Connect and Sign In can't redirect them.
 */
data class PendingServer(
    /** The address as probed — the string [ExternalService.connect] and friends must be given. */
    val url: String,
    /** Jellyfin: the public `ServerName`. AudiobookShelf: the host (iOS parity — `/ping` carries no name; the login response does). */
    val serverName: String,
    /** The server's self-reported id when the probe can see it (Jellyfin public info `Id`); always null for ABS, which has none. */
    val stableId: String?,
    val capabilities: ServerCapabilities,
)

sealed class ProbeResult {
    data class Found(val server: PendingServer) : ProbeResult()
    data class Failure(val error: ConnectionError) : ProbeResult()
}

/**
 * What the method screen offers besides typing a password — at most one, which is why this is a single
 * optional value rather than parallel booleans (the invalid "both at once" state is unrepresentable).
 */
sealed class AlternativeSignIn {
    /** Native SSO through the server's identity provider (AudiobookShelf OIDC). [buttonText] is the provider's own label when the server supplied one. */
    data class Oidc(val buttonText: String?) : AlternativeSignIn()

    /** Out-of-band code flow (Jellyfin Quick Connect). */
    data object QuickConnect : AlternativeSignIn()
}

/**
 * Implemented by services whose server offers Jellyfin-style Quick Connect: an out-of-band code the
 * user enters in an already-signed-in web session, exchanged here for a token. The flow only offers
 * the method when the probe reported it enabled ([ServerCapabilities.quickConnectEnabled]).
 */
interface QuickConnectCapable {
    /** A poller bound to [url] (and its custom headers); the caller owns its lifecycle. */
    fun quickConnect(url: String, headers: Map<String, String>?): com.tortugapower.audiobookplayer.logic.JellyfinQuickConnect

    /** Exchanges an approved Quick Connect secret for a session. Returns the same shape as [ExternalService.connect]. */
    suspend fun signInWithQuickConnect(url: String, secret: String, headers: Map<String, String>?): ConnectionResult
}

/**
 * Implemented by services where a sign-in works at every address of its server, and a second one from this device ends it
 * (Jellyfin). AudiobookShelf keeps a session for each.
 */
interface SharedSignInCapable {
    /** The id of the user [token] belongs to at [url]. Null when it can't be used there: refused, or no answer. */
    suspend fun userIdFor(url: String, token: String, headers: Map<String, String>?): String?

    /** The id of the server at [url], asked without a token: it can be anybody's. Null when none answers. */
    suspend fun serverIdAt(url: String, headers: Map<String, String>?): String?
}

/**
 * Implemented by services whose server offers native single sign-on through an identity provider
 * (AudiobookShelf OpenID Connect). The flow only offers it when the probe reported it, the address is
 * `https`, and this device has a browser that supports Auth Tab.
 */
interface SsoCapable {
    /**
     * Runs the handshake against [url] with [webAuth] driving the browser leg. [ephemeral] asks for a
     * private browser session (a second account on a server that already has one). Never throws for
     * server/network failures.
     */
    suspend fun signInWithSso(url: String, headers: Map<String, String>?, webAuth: WebAuthenticator, ephemeral: Boolean): SsoResult
}

sealed class SsoResult {
    data class Success(val result: ConnectionResult.Success) : SsoResult()
    /** The user closed the browser. Callers stay silent. */
    data object Cancelled : SsoResult()
    data class Failure(val failure: ConnectionResult.Failure) : SsoResult()
}

sealed class ConnectionResult {
    /**
     * [stableId] is the server's SELF-REPORTED unique id (Jellyfin `/System/Info` `Id`) — the
     * cross-device half of the hostId contract (`hostId := stableId ?: canonicalServerKey(url)`).
     * Null when the server didn't report one (old versions, info call failed): callers fall back to
     * the canonical URL key. Always null for AudiobookShelf: it has no instance id (its
     * `serverSettings.id` is the same constant on every server).
     *
     * [userId] is the account's id on the server (Jellyfin `User.Id`, AudiobookShelf `user.id`) — the
     * identity connections are de-duplicated on, so two accounts on one server stay separate and a
     * re-auth of the same account replaces its row. Null when the response lacked it.
     */
    data class Success(
        val token: String? = null,
        val name: String? = null,
        val stableId: String? = null,
        val userId: String? = null,
        /** The account's display name from the auth response — Quick Connect never asks for one up front. */
        val userName: String? = null,
        /** AudiobookShelf 2.26.0 and later: what renews [token], which then expires. */
        val refreshToken: String? = null,
    ) : ConnectionResult()
    data class Failure(
        val message: String,
        val messageResId: Int? = null,
        val args: List<Any>? = null
    ) : ConnectionResult()
}
