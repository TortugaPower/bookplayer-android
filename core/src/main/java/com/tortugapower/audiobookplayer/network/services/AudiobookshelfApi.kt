package com.tortugapower.audiobookplayer.network.services

import com.google.gson.annotations.SerializedName
import retrofit2.Response
import retrofit2.http.*

interface AudiobookshelfApi {
    // Unauthenticated reachability check — `{"success": true}`.
    @GET("ping")
    suspend fun ping(): Response<AudiobookshelfPingResponse>

    // Unauthenticated capability probe: which sign-in methods the admin enabled (`authMethods`:
    // "local", "openid") and the provider button label the web UI shows.
    @GET("status")
    suspend fun status(): Response<AudiobookshelfStatusResponse>

    // `x-return-tokens` puts the refresh token in the body (ABS 2.26+); without it, it goes into an HTTP-only cookie
    @Headers("x-return-tokens: true")
    @POST("login")
    suspend fun login(@Body request: AudiobookshelfLoginRequest): Response<AudiobookshelfLoginResponse>

    // What the web client calls on startup with a token: the login-response shape (user + serverSettings)
    // without credentials. SSO uses it to learn the server's name and stable id, which the OIDC
    // exchange doesn't return.
    @POST("api/authorize")
    suspend fun authorize(@Header("Authorization") auth: String): Response<AudiobookshelfLoginResponse>

    // Ends the session: the refresh token's (ABS 2.26+, its `x-refresh-token` header pinned to the server's origin by
    // the client), or on older servers the one behind the bearer token.
    @POST("logout")
    suspend fun logout(@Header("Authorization") auth: String): Response<Unit>

    // A new access token and a NEW refresh token (they rotate on every use), in the login answer's shape. 401: the
    // session is over (expired, revoked, the user gone).
    // The refresh token goes in `x-refresh-token`, pinned to the server's origin by the client: OkHttp keeps every
    // header but `Authorization` across a redirect to another host.
    @POST("auth/refresh")
    suspend fun refresh(): Response<AudiobookshelfLoginResponse>

    @GET("api/libraries")
    suspend fun getLibraries(@Header("Authorization") auth: String): Response<AudiobookshelfLibrariesResponse>

    @GET("api/libraries/{id}/items")
    suspend fun getLibraryItems(
        @Header("Authorization") auth: String,
        @Path("id") libraryId: String,
        @Query("limit") limit: Int,
        @Query("page") page: Int,
        @Query("sort") sort: String = "media.metadata.title",
        @Query("desc") desc: Int = 0,
        @Query("include") include: String = "media"
    ): Response<AudiobookshelfItemsResponse>

    /**
     * Expanded items for exact ids, in one round-trip — list endpoints return MINIFIED items without
     * `audioFiles`, and virtual import needs the REAL file extension.
     */
    @POST("api/items/batch/get")
    suspend fun getItemsBatch(
        @Header("Authorization") auth: String,
        @Body request: AudiobookshelfBatchItemsRequest
    ): Response<AudiobookshelfBatchItemsResponse>

    /**
     * One expanded item: its playable `tracks`, which list responses leave out. Asked when a stream is
     * about to play or download (see [AudiobookshelfService.getStreamFiles]).
     */
    @GET("api/items/{id}")
    suspend fun getItemExpanded(
        @Header("Authorization") auth: String,
        @Path("id") itemId: String,
        @Query("expanded") expanded: Int = 1
    ): Response<AudiobookshelfItem>

    @PATCH("api/me/progress/{id}")
    suspend fun updateProgress(
        @Header("Authorization") auth: String,
        @Path("id") itemId: String,
        @Body request: AudiobookshelfProgressRequest
    ): Response<Unit>
}

data class AudiobookshelfPingResponse(
    @SerializedName("success") val success: Boolean? = null
)

data class AudiobookshelfStatusResponse(
    @SerializedName("authMethods") val authMethods: List<String>? = null,
    @SerializedName("authFormData") val authFormData: AudiobookshelfAuthFormData? = null
)

data class AudiobookshelfAuthFormData(
    @SerializedName("authOpenIDButtonText") val authOpenIDButtonText: String? = null
)

// No `isFinished`, like iOS: ABS reads a payload's `progress` only when it carries no `isFinished`
// (MediaProgress.applyProgressUpdate), so sending one kept the percentage at 0. A finished book reaches
// ABS as progress 1, without the finished flag.
data class AudiobookshelfProgressRequest(
    @SerializedName("progress") val progress: Double,
    @SerializedName("currentTime") val currentTime: Double,
    // When this position was reached (epoch ms), so ABS records our play time rather than the moment
    // the push landed. ABS honors it when updating an existing entry; the first write for a book still
    // takes the server's clock. Null is left out of the body (Gson skips nulls).
    @SerializedName("lastUpdate") val lastUpdate: Long? = null
)

data class AudiobookshelfLoginRequest(
    @SerializedName("username") val username: String?,
    @SerializedName("password") val password: String?
)

data class AudiobookshelfLoginResponse(
    @SerializedName("user") val user: AudiobookshelfUser,
    @SerializedName("serverSettings") val serverSettings: AudiobookshelfServerSettings? = null
)

data class AudiobookshelfUser(
    // The account's id on this server — the identity connections de-duplicate on.
    @SerializedName("id") val id: String? = null,
    // The legacy API token: the only one before ABS 2.26.0, alongside the new pair until 3.0.0, gone since
    @SerializedName("token") val token: String? = null,
    // A JWT that expires (an hour by default), and the refresh token that gets the next one (ABS 2.26+)
    @SerializedName("accessToken") val accessToken: String? = null,
    @SerializedName("refreshToken") val refreshToken: String? = null,
    @SerializedName("username") val username: String? = null
) {
    /** The token requests authenticate with: the access token, else the legacy one; null when there's neither */
    fun signInToken(): String? = accessToken?.takeIf { it.isNotBlank() } ?: token?.takeIf { it.isNotBlank() }
}

// Deliberately no `id`: ABS reports the constant "server-settings" there on every instance (it's
// the settings row's key), so it can't tell two servers apart. ABS has no instance id at all.
data class AudiobookshelfServerSettings(
    @SerializedName("serverName") val serverName: String?
)

data class AudiobookshelfLibrariesResponse(
    @SerializedName("libraries") val libraries: List<AudiobookshelfLibrary>
)

data class AudiobookshelfLibrary(
    @SerializedName("id") val id: String,
    @SerializedName("name") val name: String,
    // "book" or "podcast" — what iOS filters on for the library picker.
    @SerializedName("mediaType") val mediaType: String?
)

data class AudiobookshelfItemsResponse(
    @SerializedName("results") val results: List<AudiobookshelfItem>,
    @SerializedName("total") val total: Int,
    @SerializedName("limit") val limit: Int,
    @SerializedName("page") val page: Int
)

data class AudiobookshelfItem(
    @SerializedName("id") val id: String,
    @SerializedName("libraryId") val libraryId: String,
    @SerializedName("mediaType") val mediaType: String,
    @SerializedName("media") val media: AudiobookshelfMedia?
)

data class AudiobookshelfMedia(
    @SerializedName("metadata") val metadata: AudiobookshelfMetadata?,
    @SerializedName("duration") val duration: Double?,
    @SerializedName("coverPath") val coverPath: String?,
    @SerializedName("audioFiles") val audioFiles: List<AudiobookshelfAudioFile>?,
    // Only on expanded items: the files ABS plays, in order (excluded audio files are left out).
    @SerializedName("tracks") val tracks: List<AudiobookshelfTrack>? = null
)

data class AudiobookshelfTrack(
    @SerializedName("index") val index: Int,
    // The file's id on the server: its inode, so it changes whenever the file is replaced. On tracks since
    // ABS 2.18; earlier versions only carry it at the end of [contentUrl].
    @SerializedName("ino") val ino: String? = null,
    @SerializedName("duration") val duration: Double?,
    // `[<router base path>]/api/items/<id>/file/<ino>` since ABS 2.3.
    @SerializedName("contentUrl") val contentUrl: String? = null,
    @SerializedName("metadata") val metadata: AudiobookshelfFileMetadata?
)

data class AudiobookshelfAudioFile(
    @SerializedName("index") val index: Int,
    @SerializedName("ino") val ino: String,
    @SerializedName("metadata") val metadata: AudiobookshelfFileMetadata?,
    @SerializedName("duration") val duration: Double?,
    @SerializedName("mimeType") val mimeType: String?
)

data class AudiobookshelfFileMetadata(
    @SerializedName("filename") val filename: String?,
    /** The file's extension WITH its leading dot, as the server reports it (`".m4b"`). */
    @SerializedName("ext") val ext: String? = null,
    /** The file's path inside the item's folder (`"Disc 1/01.mp3"`); unique within the item, unlike [filename]. */
    @SerializedName("relPath") val relPath: String? = null
)

data class AudiobookshelfBatchItemsRequest(
    @SerializedName("libraryItemIds") val libraryItemIds: List<String>
)

data class AudiobookshelfBatchItemsResponse(
    @SerializedName("libraryItems") val libraryItems: List<AudiobookshelfItem>?
)

data class AudiobookshelfMetadata(
    @SerializedName("title") val title: String?,
    @SerializedName("authorName") val authorName: String?,
    @SerializedName("genres") val genres: List<String>?
)
