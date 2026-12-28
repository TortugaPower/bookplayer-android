package com.tortugapower.audiobookplayer.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

enum class ExternalServiceType {
    JELLYFIN, AUDIOBOOKSHELF
}

@Entity(tableName = "external_servers")
data class ExternalServerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val type: ExternalServiceType,
    val url: String,
    val username: String? = null,
    // What requests go out with: Jellyfin's token, an AudiobookShelf session's access token (JWT, an hour by
    // default), or the legacy one of an AudiobookShelf older than 2.26.0. Read it through MediaServerSessions,
    // which renews one about to expire.
    val token: String? = null,
    val customHeaders: Map<String, String>? = null,
    // Which of the server's libraries the user browses; null = not chosen yet (service default).
    val selectedLibraryId: String? = null,
    // The server's SELF-REPORTED unique id, captured at connect/re-auth (Jellyfin System/Info Id).
    // Cross-device stable — written as external resources' hostId so any device with this server
    // configured can resolve synced-down items. Null when never reported, and always for ABS (no
    // instance id); resolution then falls back to canonicalServerKey(url). NOT a credential: stays
    // out of the repository's encrypted()/decrypted() field set.
    val stableId: String? = null,
    // The account's id on the server (Jellyfin User.Id, ABS user.id), captured at sign-in. The
    // identity a re-auth matches on so the same account replaces its row while a second account on
    // the same server stays separate (iOS keys its store on url + userID). Null for rows saved
    // before the column existed; those fall back to matching on username. Not a credential.
    val userId: String? = null,
    // An AudiobookShelf session's refresh token: it buys the next pair, once (MediaServerSessions). Null for a
    // token that has no session (Jellyfin, AudiobookShelf before 2.26.0), and once the server ended it.
    // A credential: encrypted like the token.
    val refreshToken: String? = null,
    // Addresses this server had before url, as canonicalServerKeys: it moved, or one only works at home. Books added
    // from there carry it as their hostId and find the server by it (ExternalServiceUtils.serverForResource).
    val oldAddresses: List<String>? = null
)
