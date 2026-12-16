package com.tortugapower.audiobookplayer.network

import com.google.gson.annotations.SerializedName
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.HTTP
import retrofit2.http.PUT

/**
 * The user's media-server connections, kept by the BookPlayer API so another device can reconnect without the
 * details being typed again (PRO and LITE, like `/v1/library`). Never a password or token: those stay on the device.
 *
 * - GET    /v1/user/integrations             → the saved servers (removed ones aren't listed)
 * - PUT    /v1/user/integrations  {hostId,…} → creates or replaces the server with this hostId (safe to repeat)
 * - DELETE /v1/user/integrations  {hostId}   → removes it (succeeds when it was never saved, too)
 */
@JvmSuppressWildcards
interface IntegrationsApi {
    @GET("/v1/user/integrations")
    suspend fun getIntegrations(): Response<IntegrationsResponse>

    @PUT("/v1/user/integrations")
    suspend fun putIntegration(@Body body: IntegrationBody): Response<IntegrationResponse>

    @HTTP(method = "DELETE", path = "/v1/user/integrations", hasBody = true)
    suspend fun deleteIntegration(@Body body: DeleteIntegrationBody): Response<Unit>
}

/**
 * PUT's body: one server's details, without its password or token. Gson leaves a null field out, which the API reads
 * as null: a PUT replaces the whole server, so an omitted port or username clears it there.
 */
data class IntegrationBody(
    /** The server's uuid here ([com.tortugapower.audiobookplayer.database.entities.ExternalServerEntity.uuid]) */
    @SerializedName("uuid") val uuid: String?,
    /** The id the server's external resources carry ([com.tortugapower.audiobookplayer.logic.ExternalServiceUtils.stableHostId]) */
    @SerializedName("hostId") val hostId: String,
    /** The provider name external resources carry: `jellyfin`, `audiobookshelf` */
    @SerializedName("providerName") val providerName: String,
    @SerializedName("url") val url: String,
    /** Null when the port is part of [url], as it always is here */
    @SerializedName("port") val port: Int?,
    @SerializedName("username") val username: String?,
    @SerializedName("headers") val headers: Map<String, String>,
)

data class DeleteIntegrationBody(@SerializedName("hostId") val hostId: String)

/** A saved server as the API lists it */
data class IntegrationDto(
    /** The uuid the account keeps for this hostId: the first one it got */
    @SerializedName("uuid") val uuid: String? = null,
    @SerializedName("hostId") val hostId: String? = null,
    @SerializedName("providerName") val providerName: String? = null,
    @SerializedName("url") val url: String? = null,
    @SerializedName("port") val port: Int? = null,
    @SerializedName("username") val username: String? = null,
    @SerializedName("headers") val headers: Map<String, String>? = null,
    @SerializedName("updatedAt") val updatedAt: String? = null,
)

data class IntegrationsResponse(@SerializedName("integrations") val integrations: List<IntegrationDto>? = null)

data class IntegrationResponse(@SerializedName("integration") val integration: IntegrationDto? = null)
