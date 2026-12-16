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
        customHeaders = headers, stableId = stableId, userId = "u1", uuid = UUID,
    )

    private val UUID = "5f0c1d2e-3a4b-4c5d-8e6f-7a8b9c0d1e2f"

    private fun putJson(server: ExternalServerEntity) = JsonParser.parseString(gson.toJson(IntegrationPayloads.bodyFor(server))).asJsonObject

    @Test fun `a PUT carries every field but header values, and never the token`() {
        val json = putJson(server())

        assertEquals(
            JsonParser.parseString(
                """{"uuid":"5f0c1d2e-3a4b-4c5d-8e6f-7a8b9c0d1e2f","hostId":"82f33a82610b4869879615f9c6cb1ece","providerName":"jellyfin",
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
            JsonParser.parseString(
                """{"uuid":"5f0c1d2e-3a4b-4c5d-8e6f-7a8b9c0d1e2f","hostId":"https://abs.example.com","providerName":"audiobookshelf",
                   "url":"https://abs.example.com","headers":{}}"""
            ),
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
                {"uuid":"5F0C1D2E-3A4B-4C5D-8E6F-7A8B9C0D1E2F","hostId":"https://abs.example.com","providerName":"audiobookshelf",
                 "url":"https://abs.example.com","port":13378,"username":null,"headers":{},"updatedAt":"2026-12-11T10:00:00.000Z"},
                {"uuid":null,"hostId":"82f33a82610b4869879615f9c6cb1ece","providerName":"jellyfin","url":"https://jf.example.com:8096",
                 "port":null,"username":"reader","headers":{"CF-Access-Client-Id":""},"updatedAt":"2026-12-11T10:00:00Z"},
                {"uuid":"not-a-uuid","hostId":"jf-2","providerName":"jellyfin","url":"https://jf2.example.com","headers":{}}
            ]}""",
            IntegrationsResponse::class.java,
        )
        val saved = response.integrations!!.mapNotNull(IntegrationPayloads::savedFrom)

        assertEquals(
            listOf(
                // A port kept apart goes into the address that has none; the uuid is kept lowercase
                SavedIntegration("https://abs.example.com", ExternalServiceType.AUDIOBOOKSHELF, "https://abs.example.com:13378", null, emptyMap(), UUID),
                SavedIntegration(
                    "82f33a82610b4869879615f9c6cb1ece", ExternalServiceType.JELLYFIN, "https://jf.example.com:8096",
                    "reader", mapOf("CF-Access-Client-Id" to ""),
                ),
                // One that isn't a uuid is none: a restore makes its own, and the account answers with its uuid
                SavedIntegration("jf-2", ExternalServiceType.JELLYFIN, "https://jf2.example.com", null, emptyMap()),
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

    @Test fun `an entry under AudiobookShelf's legacy id is never offered or looked up`() {
        // Older builds saved serverSettings.id, the constant "server-settings" on every AudiobookShelf server
        val response = gson.fromJson(
            """{"integrations":[
                {"hostId":"https://abs.example.com:8443","providerName":"audiobookshelf","url":"https://abs.example.com:8443","headers":{}},
                {"hostId":"server-settings","providerName":"audiobookshelf","url":"https://other.example.com/","headers":{}},
                {"hostId":"SERVER-SETTINGS","providerName":"audiobookshelf","url":"https://third.example.com/","headers":{}}
            ]}""",
            IntegrationsResponse::class.java,
        )

        val saved = IntegrationPayloads.savedList(response.integrations!!)

        assertEquals(listOf("https://abs.example.com:8443"), saved.map { it.hostId })
        assertNull(IntegrationPayloads.matching(saved, "https://other.example.com", ExternalServiceType.AUDIOBOOKSHELF))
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
        val jf = ExternalServiceType.JELLYFIN
        // Jellyfin reported its id: kept, whatever the restored one (another id would be another server)
        assertEquals("srv-1", IntegrationPayloads.stableIdForRestore(jf, "srv-1", "srv-1", "https://jf.example.com"))
        assertEquals("srv-2", IntegrationPayloads.stableIdForRestore(jf, "srv-1", "srv-2", "https://jf.example.com"))
        // It reported none: the restored id is pinned, unless the address gives it already
        assertEquals("srv-1", IntegrationPayloads.stableIdForRestore(jf, "srv-1", null, "https://jf.example.com"))
        assertNull(IntegrationPayloads.stableIdForRestore(jf, "https://jf.example.com", null, "https://jf.example.com/"))
        // AudiobookShelf has no id: none is ever taken from the account's entry
        val abs = ExternalServiceType.AUDIOBOOKSHELF
        assertNull(IntegrationPayloads.stableIdForRestore(abs, "https://abs.example.com", null, "https://abs.example.com:443/abs"))
        assertNull(IntegrationPayloads.stableIdForRestore(abs, "server-settings", null, "https://abs.example.com"))
    }

    @Test fun `a save sends the address without credentials, query, fragment or a trailing slash`() {
        assertEquals("https://abs.example.com:8443/abs", IntegrationPayloads.sentUrl("https://me:pw@abs.example.com:8443/abs/?x=1#top"))
        assertEquals("https://jf.example.com", IntegrationPayloads.sentUrl("https://jf.example.com/"))
        assertEquals(
            "https://abs.example.com:8443/abs",
            IntegrationPayloads.bodyFor(server().copy(url = "https://abs.example.com:8443/abs/")).url,
        )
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
