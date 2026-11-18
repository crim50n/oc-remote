package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.ConsoleOrganization
import dev.minios.ocremote.domain.model.ConsoleOrganizationList
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal suspend fun v1ConsoleOrganizations(client: HttpClient, json: Json, conn: ServerConnection): List<ConsoleOrganization> =
    client.prepareGet("${conn.baseUrl}/experimental/console/orgs") {
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
    }.execute { response ->
        if (response.status.value == 401) throw ServerAuthenticationException(401)
        if (!response.status.isSuccess()) throw OpenCodeHttpException(response.status.value)
        withContext(Dispatchers.IO) {
            V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 1024L * 1024).reader(Charsets.UTF_8).use { input ->
                json.decodeFromJsonElement<ConsoleOrganizationList>(readV2Response(json, input, "/experimental/console/orgs")).orgs
            }
        }
    }

internal suspend fun switchV1ConsoleOrganization(client: HttpClient, json: Json, conn: ServerConnection, organization: ConsoleOrganization) {
    client.preparePost("${conn.baseUrl}/experimental/console/switch") {
        conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
        contentType(ContentType.Application.Json)
        setBody(buildJsonObject { put("accountID", organization.accountId); put("orgID", organization.orgId) })
    }.execute { response ->
        if (response.status.value == 401) throw ServerAuthenticationException(401)
        if (!response.status.isSuccess()) throw OpenCodeHttpException(response.status.value)
        withContext(Dispatchers.IO) {
            V2LimitedInputStream(response.bodyAsChannel().toInputStream(), 4096).reader(Charsets.UTF_8).use { input ->
                check(readV2Response(json, input, "/experimental/console/switch") == JsonPrimitive(true)) { "Console organization switch not acknowledged" }
            }
        }
    }
}
