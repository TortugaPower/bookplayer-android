package com.tortugapower.audiobookplayer.logic

import com.tortugapower.audiobookplayer.database.entities.ExternalResourceEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pins the provider cover URL and the headers of the request for it, used by the cross-device backfill. */
class StreamArtworkBackfillTest {

    private fun server(type: ExternalServiceType, url: String = "https://media.example.com") = ExternalServerEntity(
        id = 1, name = "srv", type = type, url = url, token = "tok-1",
    )

    private fun resource(provider: String) = ExternalResourceEntity(
        providerName = provider, providerId = "item-9",
        syncStatus = ExternalResourceEntity.STATUS_STREAM, libraryItemUuid = "b1", hostId = "1",
    )

    // Same endpoints the browse listing uses; auth travels as a header, never in the URL.
    @Test fun coverUrls() {
        assertEquals(
            "https://media.example.com/Items/item-9/Images/Primary",
            StreamArtworkBackfill.artworkUrlFor(server(ExternalServiceType.JELLYFIN), resource("jellyfin")),
        )
        assertEquals(
            "https://media.example.com/api/items/item-9/cover",
            StreamArtworkBackfill.artworkUrlFor(server(ExternalServiceType.AUDIOBOOKSHELF), resource("audiobookshelf")),
        )
    }

    // A persisted illegal header (BOOKPLAYER-B: a Cyrillic name) throws as the request is made and failed every
    // backfill; a custom Authorization must not replace the provider's token.
    @Test fun customHeaders_areSanitized() {
        val headers = ExternalServiceUtils.requestHeaders(
            server(ExternalServiceType.JELLYFIN).copy(
                customHeaders = mapOf("Заголовок" to "x", "CF-Access-Client-Id" to "cf-id", "Authorization" to "Basic custom"),
            ),
        )

        assertEquals(mapOf("CF-Access-Client-Id" to "cf-id", "Authorization" to "MediaBrowser Token=\"tok-1\""), headers)
    }

    @Test fun unknownProvider_yieldsNull() {
        assertNull(
            StreamArtworkBackfill.artworkUrlFor(server(ExternalServiceType.JELLYFIN), resource("plex"))
        )
    }
}
