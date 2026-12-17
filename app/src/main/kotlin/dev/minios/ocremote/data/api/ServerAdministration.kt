package dev.minios.ocremote.data.api

import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.domain.model.ConsoleOrganization
import dev.minios.ocremote.domain.model.McpOAuthMethod
import dev.minios.ocremote.domain.model.McpOAuthMethods
import dev.minios.ocremote.domain.model.SavedPermission
import dev.minios.ocremote.domain.model.ServerCredential
import dev.minios.ocremote.domain.model.ServerIntegration
import dev.minios.ocremote.domain.model.ServerPlugin
import dev.minios.ocremote.domain.model.ServerShellSettings
import dev.minios.ocremote.logging.AppLogger as Log
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Server settings and provider/account administration through the shared negotiated transport. */
internal class ServerAdministration(
    private val httpClient: HttpClient,
    private val json: Json,
    private val v2: OpenCodeV2Api,
    private val isV2: suspend (ServerConnection) -> Boolean,
    private val notifyServerCatalogChanged: (ServerConnection) -> Unit,
) {
    private val integrationSources = IntegrationSourcesApi(v2)

    suspend fun getConfig(conn: ServerConnection, directory: String?, workspaceId: String?): ServerConfigResponse {
        if (isV2(conn)) return v2.config(conn, directory)
        return httpClient.get("${conn.baseUrl}/config") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
        }.body()
    }

    suspend fun getGlobalConfig(conn: ServerConnection): ServerConfigResponse {
        if (isV2(conn)) return v2.config(conn)
        return httpClient.get("${conn.baseUrl}/global/config") {
            conn.authHeader?.let { header("Authorization", it) }
        }.body()
    }

    suspend fun updateGlobalConfig(conn: ServerConnection, patch: ServerConfigPatch): ServerConfigResponse {
        if (isV2(conn)) error("OpenCode v2 does not expose these configuration edits; use the server configuration file")
        return httpClient.patch("${conn.baseUrl}/global/config") {
            conn.authHeader?.let { header("Authorization", it) }
            contentType(ContentType.Application.Json)
            setBody(patch)
        }.body()
    }

    suspend fun disposeGlobal(conn: ServerConnection): Boolean {
        if (isV2(conn)) {
            v2.request(conn, "/api/location/reload", HttpMethod.Post)
            return true
        }
        val response = httpClient.post("${conn.baseUrl}/global/dispose") {
            conn.authHeader?.let { header("Authorization", it) }
        }
        return response.status.isSuccess()
    }

    suspend fun shellSettings(conn: ServerConnection): ServerShellSettings {
        if (!isV2(conn)) throw UnsupportedOperationException("Shell selection API requires V2")
        return v2.shellSettings(conn)
    }

    suspend fun setGlobalShell(conn: ServerConnection, shell: String?) {
        if (!isV2(conn)) throw UnsupportedOperationException("Shell selection API requires V2")
        v2.setGlobalShell(conn, shell)
    }

    suspend fun consoleOrganizations(conn: ServerConnection): List<ConsoleOrganization> {
        if (isV2(conn)) throw UnsupportedOperationException("Console organization switching uses the V1 API")
        return v1ConsoleOrganizations(httpClient, json, conn)
    }

    suspend fun switchConsoleOrganization(conn: ServerConnection, organization: ConsoleOrganization) {
        if (isV2(conn)) throw UnsupportedOperationException("Console organization switching uses the V1 API")
        switchV1ConsoleOrganization(httpClient, json, conn, organization)
        notifyServerCatalogChanged(conn)
    }

    suspend fun plugins(conn: ServerConnection, directory: String?): List<ServerPlugin> {
        if (!isV2(conn)) throw UnsupportedOperationException("Plugin management requires V2")
        return v2.plugins(conn, directory)
    }

    suspend fun checkPlugins(conn: ServerConnection, directory: String?): List<ServerPlugin> {
        if (!isV2(conn)) throw UnsupportedOperationException("Plugin management requires V2")
        return v2.checkPlugins(conn, directory)
    }

    suspend fun updatePlugin(conn: ServerConnection, target: String, directory: String?) {
        if (!isV2(conn)) throw UnsupportedOperationException("Plugin management requires V2")
        v2.updatePlugin(conn, target, directory)
    }

    suspend fun savedPermissions(conn: ServerConnection, projectId: String?): List<SavedPermission> {
        if (!isV2(conn)) throw UnsupportedOperationException("Saved permissions require V2")
        return v2.savedPermissions(conn, projectId)
    }

    suspend fun updateSavedPermission(conn: ServerConnection, id: String, action: String, resource: String): SavedPermission {
        check(isV2(conn)) { "Saved permissions require V2" }
        return v2.updateSavedPermission(conn, id, action, resource)
    }

    suspend fun removeSavedPermission(conn: ServerConnection, id: String) {
        check(isV2(conn)) { "Saved permissions require V2" }
        v2.removeSavedPermission(conn, id)
    }

    suspend fun getProviders(conn: ServerConnection, directory: String?, workspaceId: String?): ProvidersResponse {
        val catalog = listProviderCatalog(conn, directory, workspaceId)
        val connected = catalog.connected.toSet()
        return ProvidersResponse(catalog.all.filter { it.id in connected }, catalog.default.filterKeys { it in connected })
    }

    suspend fun listProviderCatalog(conn: ServerConnection, directory: String?, workspaceId: String?): ProviderCatalogResponse {
        if (isV2(conn)) return v2.providers(conn, directory)
        return httpClient.get("${conn.baseUrl}/provider") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
        }.body()
    }

    suspend fun getProviderAuthMethods(conn: ServerConnection): Map<String, List<ProviderAuthMethod>> {
        if (isV2(conn)) return v2.authMethods(conn)
        return httpClient.get("${conn.baseUrl}/provider/auth") {
            conn.authHeader?.let { header("Authorization", it) }
        }.body()
    }

    suspend fun authorizeProviderOauth(conn: ServerConnection, providerId: String, methodIndex: Int): ProviderOauthAuthorization? {
        if (isV2(conn)) return v2.authorizeOauth(conn, providerId, methodIndex)
        val response = httpClient.post("${conn.baseUrl}/provider/$providerId/oauth/authorize") {
            conn.authHeader?.let { header("Authorization", it) }
            contentType(ContentType.Application.Json)
            setBody(ProviderOauthAuthorizeRequest(method = methodIndex))
        }
        val body = response.bodyAsText().trim()
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "authorizeProviderOauth: status=${response.status}")
        }

        if (!response.status.isSuccess()) {
            throw ProviderAuthException(
                response.status.value,
                providerAuthErrorMessage(json, response.status.value, body, "Failed to start OAuth"),
            )
        }
        if (body.isBlank() || body == "null") return ProviderOauthAuthorization()

        return runCatching {
            json.decodeFromString(ProviderOauthAuthorization.serializer(), body)
        }.getOrElse {
            // Some server builds return an empty object for headless mode.
            ProviderOauthAuthorization()
        }
    }

    suspend fun completeProviderOauth(conn: ServerConnection, providerId: String, methodIndex: Int, code: String?): Boolean {
        if (isV2(conn)) return v2.completeOauth(conn, providerId, code)
        val body = ProviderOauthCallbackRequest(method = methodIndex, code = code)
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "completeProviderOauth: POST /provider/$providerId/oauth/callback method=$methodIndex hasCode=${code != null}")
        }
        val response = httpClient.post("${conn.baseUrl}/provider/$providerId/oauth/callback") {
            conn.authHeader?.let { header("Authorization", it) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        val responseBody = response.bodyAsText().trim()
        if (BuildConfig.DEBUG) Log.d(TAG, "completeProviderOauth: status=${response.status}")
        if (!response.status.isSuccess()) {
            throw ProviderAuthException(
                response.status.value,
                providerAuthErrorMessage(json, response.status.value, responseBody, "Failed to complete OAuth"),
            )
        }
        return true
    }

    suspend fun setProviderApiKey(conn: ServerConnection, providerId: String, apiKey: String): Boolean {
        if (isV2(conn)) return v2.setApiKey(conn, providerId, apiKey)
        val response = httpClient.put("${conn.baseUrl}/auth/$providerId") {
            conn.authHeader?.let { header("Authorization", it) }
            contentType(ContentType.Application.Json)
            setBody(mapOf("type" to "api", "key" to apiKey))
        }
        return response.status.isSuccess()
    }

    suspend fun removeProviderAuth(conn: ServerConnection, providerId: String): Boolean {
        if (isV2(conn)) return v2.removeAuth(conn, providerId)
        if (BuildConfig.DEBUG) Log.d(TAG, "removeProviderAuth: request")
        val response = httpClient.delete("${conn.baseUrl}/auth/$providerId") {
            conn.authHeader?.let { header("Authorization", it) }
        }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "removeProviderAuth: status=${response.status}")
        }
        return response.status.isSuccess()
    }

    suspend fun providerIntegrationMethods(conn: ServerConnection, providerId: String, directory: String?) =
        v2.providerIntegrationMethods(conn, providerId, directory)

    suspend fun integrations(conn: ServerConnection, directory: String?): List<ServerIntegration> {
        if (!isV2(conn)) throw UnsupportedOperationException("Integration discovery requires V2")
        return integrationSources.list(conn, directory)
    }

    suspend fun integrationMethods(conn: ServerConnection, integrationId: String, directory: String?): McpOAuthMethods {
        if (!isV2(conn)) throw UnsupportedOperationException("Integration discovery requires V2")
        return integrationSources.methods(conn, integrationId, directory)
    }

    suspend fun addIntegrationSource(conn: ServerConnection, url: String, directory: String?) {
        if (!isV2(conn)) throw UnsupportedOperationException("Well-known sources require V2")
        integrationSources.add(conn, url, directory)
        invalidateProviderCatalog(conn, directory)
    }

    suspend fun connectIntegrationMethod(
        conn: ServerConnection, integrationId: String, method: McpOAuthMethod,
        answer: JsonObject?, key: String?, directory: String?, canMutate: () -> Boolean,
    ) = v2.connectIntegrationMethod(conn, integrationId, method, answer, key, directory, canMutate)

    suspend fun integrationCommandStatus(conn: ServerConnection, integrationId: String, attemptId: String, directory: String?) =
        v2.integrationCommandStatus(conn, integrationId, attemptId, directory)

    suspend fun cancelIntegrationCommand(conn: ServerConnection, integrationId: String, attemptId: String, directory: String?) =
        v2.cancelIntegrationCommand(conn, integrationId, attemptId, directory)

    suspend fun invalidateProviderCatalog(conn: ServerConnection, directory: String?) {
        v2.invalidateProviderCatalog(conn, directory)
        notifyServerCatalogChanged(conn)
    }

    suspend fun credentials(conn: ServerConnection): List<ServerCredential> {
        if (!isV2(conn)) throw UnsupportedOperationException("Credential management requires V2")
        return v2.credentials(conn)
    }

    suspend fun renameCredential(conn: ServerConnection, id: String, label: String, canMutate: () -> Boolean) {
        check(isV2(conn))
        v2.renameCredential(conn, id, label, canMutate)
        notifyServerCatalogChanged(conn)
    }

    suspend fun activateCredential(conn: ServerConnection, id: String, canMutate: () -> Boolean) {
        check(isV2(conn))
        v2.activateCredential(conn, id, canMutate)
        notifyServerCatalogChanged(conn)
    }

    suspend fun removeCredential(conn: ServerConnection, id: String, canMutate: () -> Boolean) {
        check(isV2(conn))
        v2.removeCredential(conn, id, canMutate)
        notifyServerCatalogChanged(conn)
    }

    private companion object {
        const val TAG = "OpenCodeApi"
    }
}

@Serializable
internal data class ProviderOauthAuthorizeRequest(
    val method: Int,
)

@Serializable
internal data class ProviderOauthCallbackRequest(
    val method: Int,
    val code: String? = null,
)
