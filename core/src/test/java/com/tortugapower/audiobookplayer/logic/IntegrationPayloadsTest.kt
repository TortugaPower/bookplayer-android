package com.tortugapower.audiobookplayer.logic

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity
import com.tortugapower.audiobookplayer.database.entities.ExternalServiceType
import com.tortugapower.audiobookplayer.network.IntegrationsResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The `/v1/user/integrations` wire shapes: what a PUT sends for a saved connection (never its token), and what a GET's
 * entries become for the connect form. Gson is the same converter Retrofit uses.
 */
class IntegrationPayloadsTest {

    private val gson = Gson()

    private fun server(
        type: ExternalServiceType = ExternalServiceType.JELLYFIN,
        url: String = "https://jf.example.com:8096",
        username: String? = "reader",
        headers: Map<String, String>? = mapOf("X-Api-Key" to "k1"),
        stableId: String? = "82f33a82610b4869879615f9c6cb1ece",
    ) = ExternalServerEntity(
        id = 7, name = "Home", type = type, url = url, username = username, token = "secret-token",
        customHeaders = headers, stableId = stableId, userId = "u1",
    )

    private fun putJson(server: ExternalServerEntity) = JsonParser.parseString(gson.toJson(IntegrationPayloads.bodyFor(server))).asJsonObject

    @Test fun `a PUT carries every field but header values, and never the token`() {
        val json = putJson(server())

        assertEquals(
            JsonParser.parseString(
                """{"hostId":"82f33a82610b4869879615f9c6cb1ece","providerName":"jellyfin",
                   "url":"https://jf.example.com:8096","username":"reader","headers":{"X-Api-Key":""}}"""
            ),
            json,
        )
        assertFalse(gson.toJson(IntegrationPayloads.bodyFor(server())).contains("secret-token"))
        // A header's value is often a proxy's credentials: the restoring device asks for it
        assertFalse(gson.toJson(IntegrationPayloads.bodyFor(server())).contains("k1"))
    }

    @Test fun `a PUT leaves out a null port and username, and sends empty headers as an object`() {
        val json = putJson(server(type = ExternalServiceType.AUDIOBOOKSHELF, url = "https://abs.example.com", username = null, headers = null, stableId = null))

        assertEquals(
            JsonParser.parseString("""{"hostId":"https://abs.example.com","providerName":"audiobookshelf","url":"https://abs.example.com","headers":{}}"""),
            json,
        )
        assertFalse(json.has("port"))
        assertFalse(json.has("username"))
    }

    @Test fun `an anonymous connection sends no username, and only headers that are ever sent`() {
        val body = IntegrationPayloads.bodyFor(server(username = " ", headers = mapOf("Authorization" to "x", "CF-Access-Client-Id" to "id")))

        assertNull(body.username)
        assertEquals(mapOf("CF-Access-Client-Id" to ""), body.headers)
    }

    @Test fun `the hostId is the one the server's items carry`() {
        assertEquals("82f33a82610b4869879615f9c6cb1ece", IntegrationPayloads.bodyFor(server()).hostId)
        assertEquals("https://abs.example.com:13378", IntegrationPayloads.bodyFor(server(url = "https://ABS.example.com:13378/", stableId = null)).hostId)
    }

    @Test fun `a GET decodes, with nulls and empty headers`() {
        val response = gson.fromJson(
            """{"integrations":[
                {"hostId":"https://abs.example.com","providerName":"audiobookshelf","url":"https://abs.example.com",
                 "port":13378,"username":null,"headers":{},"updatedAt":"2026-12-11T10:00:00.000Z"},
                {"hostId":"82f33a82610b4869879615f9c6cb1ece","providerName":"jellyfin","url":"https://jf.example.com:8096",
                 "port":null,"username":"reader","headers":{"CF-Access-Client-Id":"id"},"updatedAt":"2026-12-11T10:00:00Z"}
            ]}""",
            IntegrationsResponse::class.java,
        )
        val saved = response.integrations!!.mapNotNull(IntegrationPayloads::savedFrom)

        assertEquals(
            listOf(
                // A port kept apart goes into the address that has none
                SavedIntegration("https://abs.example.com", ExternalServiceType.AUDIOBOOKSHELF, "https://abs.example.com:13378", null, emptyMap()),
                SavedIntegration(
                    "82f33a82610b4869879615f9c6cb1ece", ExternalServiceType.JELLYFIN, "https://jf.example.com:8096",
                    "reader", mapOf("CF-Access-Client-Id" to "id"),
                ),
            ),
            saved,
        )
    }

    @Test fun `entries this app can't connect are skipped`() {
        val response = gson.fromJson(
            """{"integrations":[
                {"hostId":"123","providerName":"hardcover","url":"https://hardcover.app","headers":{}},
                {"hostId":"","providerName":"jellyfin","url":"https://jf.example.com","headers":{}},
                {"hostId":"x","providerName":"jellyfin","url":"not a url","headers":{}},
                {"hostId":"y","providerName":"jellyfin","url":"https://jf.example.com"}
            ]}""",
            IntegrationsResponse::class.java,
        )

        assertEquals(listOf("y"), response.integrations!!.mapNotNull(IntegrationPayloads::savedFrom).map { it.hostId })
        assertNull(gson.fromJson("{}", IntegrationsResponse::class.java).integrations)
    }

    @Test fun `an item's hostId finds its server for its provider, whatever the case`() {
        val saved = listOf(
            SavedIntegration("82F33A82", ExternalServiceType.JELLYFIN, "https://jf.example.com", null, emptyMap()),
            SavedIntegration("https://abs.example.com", ExternalServiceType.AUDIOBOOKSHELF, "https://abs.example.com", null, emptyMap()),
        )

        assertEquals("82F33A82", IntegrationPayloads.matching(saved, "82f33a82", ExternalServiceType.JELLYFIN)?.hostId)
        assertNull(IntegrationPayloads.matching(saved, "82f33a82", ExternalServiceType.AUDIOBOOKSHELF))
        assertNull(IntegrationPayloads.matching(saved, "other", ExternalServiceType.JELLYFIN))
    }

    @Test fun `an AudiobookShelf entry saved under iOS's legacy id is its address, and one server is listed once`() {
        // An iOS connection saved before ABS servers were identified by address sends serverSettings.id, the constant
        // "server-settings", and its stored URL with a trailing slash
        val response = gson.fromJson(
            """{"integrations":[
                {"hostId":"https://abs.example.com:8443","providerName":"audiobookshelf","url":"https://abs.example.com:8443","headers":{}},
                {"hostId":"server-settings","providerName":"audiobookshelf","url":"https://abs.example.com:8443/","headers":{}},
                {"hostId":"server-settings","providerName":"audiobookshelf","url":"https://other.example.com/","headers":{}}
            ]}""",
            IntegrationsResponse::class.java,
        )

        val saved = IntegrationPayloads.savedList(response.integrations!!)

        assertEquals(listOf("https://abs.example.com:8443", "https://other.example.com"), saved.map { it.hostId })
        // Restoring it never stores the legacy id, which every new import would stamp on its items
        assertNull(IntegrationPayloads.stableIdForRestore(saved[1].hostId, null, saved[1].url))
    }

    @Test fun `a Jellyfin item imported before its server's id was known finds the server saved under the id`() {
        val saved = listOf(SavedIntegration("de62232491f04dd8b7df28e951f4e825", ExternalServiceType.JELLYFIN, "http://192.168.100.157:8096", null, emptyMap()))

        assertEquals(
            "de62232491f04dd8b7df28e951f4e825",
            IntegrationPayloads.matching(saved, "http://192.168.100.157:8096", ExternalServiceType.JELLYFIN)?.hostId,
        )
        // A legacy row id ("1") is no server's
        assertNull(IntegrationPayloads.matching(saved, "1", ExternalServiceType.JELLYFIN))
    }

    @Test fun `a restored connection keeps the hostId its items carry`() {
        // Jellyfin reported its id: kept, whatever the restored one (another id would be another server)
        assertEquals("srv-1", IntegrationPayloads.stableIdForRestore("srv-1", "srv-1", "https://jf.example.com"))
        assertEquals("srv-2", IntegrationPayloads.stableIdForRestore("srv-1", "srv-2", "https://jf.example.com"))
        // It reported none: the restored id is pinned, unless the address gives it already
        assertEquals("srv-1", IntegrationPayloads.stableIdForRestore("srv-1", null, "https://jf.example.com"))
        assertNull(IntegrationPayloads.stableIdForRestore("https://abs.example.com", null, "https://abs.example.com/"))
        // AudiobookShelf reached at a corrected address: its items still carry the saved one
        assertEquals(
            "https://abs.example.com",
            IntegrationPayloads.stableIdForRestore("https://abs.example.com", null, "https://abs.example.com:443/abs"),
        )
    }

    @Test fun `a catch-up sends a server the API lacks or has out of date`() {
        val local = server()
        val upToDate = SavedIntegration(
            "82f33a82610b4869879615f9c6cb1ece", ExternalServiceType.JELLYFIN, "https://jf.example.com:8096/", "reader", mapOf("X-Api-Key" to ""),
        )

        assertFalse(IntegrationPayloads.needsUpload(local, listOf(upToDate)))
        // A copy still holding the value (sent before values stopped going) is replaced by one without it
        assertTrue(IntegrationPayloads.needsUpload(local, listOf(upToDate.copy(headers = mapOf("X-Api-Key" to "k1")))))
        assertTrue(IntegrationPayloads.needsUpload(local, emptyList()))
        assertTrue(IntegrationPayloads.needsUpload(local, listOf(upToDate.copy(username = "other"))))
        assertTrue(IntegrationPayloads.needsUpload(local, listOf(upToDate.copy(headers = emptyMap()))))
        assertTrue(IntegrationPayloads.needsUpload(local, listOf(upToDate.copy(url = "https://jf2.example.com"))))
    }

    @Test fun `the saved servers offered are the ones not connected here, by hostId or address`() {
        fun saved(hostId: String, url: String, type: ExternalServiceType = ExternalServiceType.JELLYFIN) =
            SavedIntegration(hostId, type, url, "reader", emptyMap())
        val sameId = saved("82F33A82610B4869879615F9C6CB1ECE", "https://moved.example.com")
        val sameAddress = saved("other-id", "https://JF.example.com:8096/")
        val otherProvider = saved("https://jf.example.com:8096", "https://jf.example.com:8096", ExternalServiceType.AUDIOBOOKSHELF)
        val elsewhere = saved("abc", "https://b.example.com")
        val first = saved("def", "https://a.example.com")

        assertEquals(
            listOf(otherProvider, first, elsewhere).sortedBy { ExternalServiceUtils.canonicalServerKey(it.url) },
            IntegrationPayloads.notConnectedHere(listOf(sameId, sameAddress, otherProvider, elsewhere, first), listOf(server())),
        )
        assertEquals(listOf(first, elsewhere), IntegrationPayloads.notConnectedHere(listOf(elsewhere, first), emptyList()))
    }
}
