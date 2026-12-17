package dev.minios.ocremote.data.api
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.*
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.HttpMethod
import io.ktor.http.*
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Holds resolved connection info for a server.
 * Create one via [ServerConnection.from] and pass it to every API / SSE call.
 */
data class ServerConnection(
    val baseUrl: String,
    val authHeader: String?
) {
    companion object {
        fun from(url: String, username: String = "opencode", password: String? = null): ServerConnection {
            val base = url.trimEnd('/')
            val auth = if (password != null) {
                val credentials = "$username:$password"
                "Basic ${Base64.getEncoder().encodeToString(credentials.toByteArray())}"
            } else {
                null
            }
            return ServerConnection(base, auth)
        }
    }
}

class ServerAuthenticationException(val statusCode: Int) : Exception("Server authentication failed (HTTP $statusCode)")

class ServerHealthHttpException(val statusCode: Int) : Exception("Server health check failed (HTTP $statusCode)")

internal fun healthStatusException(statusCode: Int): Exception? = when (statusCode) {
    in 200..299 -> null
    401 -> ServerAuthenticationException(statusCode)
    else -> ServerHealthHttpException(statusCode)
}

/**
 * OpenCode REST API Client
 *
 * All methods take a [ServerConnection] so the client is stateless
 * and safe to use for multiple servers concurrently.
 */
@Singleton
class OpenCodeApi @Inject constructor(
    private val httpClient: HttpClient,
    private val json: Json,
    settingsRepository: SettingsRepository,
    messageImageCache: MessageImageCache,
    private val pairingClients: PairingClientFactory = PairingClientFactory(),
    @dev.minios.ocremote.di.TransferHttpClient transferClient: HttpClient = httpClient,
) {
    companion object {
        private const val TAG = "OpenCodeApi"
    }

    private val v2 = OpenCodeV2Api(httpClient, json, messageImageCache)
    internal val workspaceFiles = WorkspaceFiles(
        httpClient, json, v2, OpenCodeV2Api(transferClient, json, messageImageCache), ::isV2,
    )
    internal val sessionHistory = SessionHistory(httpClient, json, settingsRepository, messageImageCache, v2, ::isV2)
    internal val sessionMedia = SessionMedia(httpClient, messageImageCache, ::isV2)
    private val sessionActions = SessionActions(httpClient, json, v2, ::isV2)
    private val serverAdministration = ServerAdministration(httpClient, json, v2, ::isV2, ::notifyServerCatalogChanged)
    internal val backgroundCommandsApi by lazy { BackgroundCommandsApi(httpClient, json, cancellationClient = transferClient) }
    internal suspend fun listFamilyBackgroundJobs(conn: ServerConnection, parentSessionId: String): List<FamilyBackgroundJob>? {
        if (ServerProtocolRegistry.knownProtocol(conn) != ServerProtocol.V2) return null
        return listV2FamilyBackgroundJobs(httpClient, json, conn, parentSessionId)
    }
    // One-shot generation has its own bounded reader and never enters the chat adapters/reducer.
    private val generation = GenerationApi(httpClient, json)
    internal val guiPlugins: GuiPluginSource = GuiPluginApi(httpClient, json)
    internal fun parseGenerationJson(text: String): JsonElement {
        require(text.length <= GENERATION_TEXT_LIMIT)
        return readV2Response(json, text.reader(), "/generation-input", V2ResponseLimits(
            maxNodes = 16_384, maxRetainedChars = GENERATION_TEXT_LIMIT, maxLiteralChars = GENERATION_TEXT_LIMIT, maxDepth = 24))
    }
    internal suspend fun generateText(conn: ServerConnection, request: GenerateTextRequest, current: () -> Boolean = { true }) =
        generation.text(conn, request, current)
    internal suspend fun generateSessionText(conn: ServerConnection, sessionId: String, prompt: String, current: () -> Boolean = { true }) =
        generation.sessionText(conn, sessionId, prompt, current)
    internal suspend fun generateImage(conn: ServerConnection, request: GenerateImageRequest, current: () -> Boolean = { true }) =
        generation.image(conn, request, current)
    internal suspend fun generateDecisions(conn: ServerConnection, request: GenerateDecisionsRequest, current: () -> Boolean = { true }) =
        generation.decisions(conn, request, current)
    private data class FeatureContext(val conn: ServerConnection, val feature: dev.minios.ocremote.domain.model.ApiFeature, val directory: String?)
    private val featureCache = java.util.concurrent.ConcurrentHashMap<FeatureContext, Pair<Long, dev.minios.ocremote.domain.model.FeatureAvailability>>()
    private val featureGenerations = java.util.concurrent.ConcurrentHashMap<ServerConnection, Long>()
    private val _catalogChanges = kotlinx.coroutines.flow.MutableSharedFlow<ServerConnection>(extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    val catalogChanges: kotlinx.coroutines.flow.SharedFlow<ServerConnection> = _catalogChanges
    fun notifyServerCatalogChanged(conn: ServerConnection) {
        featureGenerations.merge(conn, 1L, Long::plus)
        featureCache.keys.removeIf { it.conn == conn }
        _catalogChanges.tryEmit(conn)
    }

    suspend fun featureAvailability(conn: ServerConnection, feature: dev.minios.ocremote.domain.model.ApiFeature,
        directory: String? = null, force: Boolean = false, current: (() -> Boolean)? = null,
    ): dev.minios.ocremote.domain.model.FeatureAvailability {
        if (!isV2(conn)) return dev.minios.ocremote.domain.model.FeatureAvailability.UNSUPPORTED
        val key = FeatureContext(conn, feature, directory)
        val generation = featureGenerations[conn] ?: 0L
        if (!force) featureCache[key]?.takeIf { System.nanoTime() < it.first }?.let { return it.second }
        return v2.featureAvailability(conn, feature, directory).also {
            // Explicit UI probes can outlive a config/location ABA before its collector runs.
            // Do not let a retired probe poison the shared TTL cache used by feature dialogs.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (current != null && (!current() || (featureGenerations[conn] ?: 0L) != generation)) {
                throw kotlinx.coroutines.CancellationException("Feature context changed")
            }
            if ((featureGenerations[conn] ?: 0L) == generation) featureCache[key] = (System.nanoTime() + 30_000_000_000L) to it
        }
    }
    suspend fun requireFeature(conn: ServerConnection, feature: dev.minios.ocremote.domain.model.ApiFeature, directory: String? = null, force: Boolean = false) {
        val availability = featureAvailability(conn, feature, directory, force)
        if (!availability.allowsActions) throw FeatureUnavailableException(availability)
    }
    private val worktrees = WorktreeApi(httpClient, json)
    private val legacyWorkspaces = LegacyWorkspacesApi(httpClient, json)

    suspend fun watchFile(conn: ServerConnection, path: String, directory: String): Boolean =
        workspaceFiles.watch(conn, path, directory)

    suspend fun mediaImage(conn: ServerConnection, uri: String, allowNetwork: Boolean = true): String =
        sessionMedia.image(conn, uri, allowNetwork)

    suspend fun supportsSessionMove(conn: ServerConnection): Boolean =
        isV2(conn) || supportsV1SessionMove(getHealth(conn).version.orEmpty())
    suspend fun serverProtocol(conn: ServerConnection, refresh: Boolean = false, current: () -> Boolean = { true }): ServerProtocol =
        ServerProtocolRegistry.resolve(httpClient, json, conn, refresh, current)

    suspend fun schedules(conn: ServerConnection, sessionId: String): List<dev.minios.ocremote.domain.model.ServerSchedule> {
        if (!isV2(conn)) throw UnsupportedOperationException("Schedules require V2")
        return v2.schedules(conn, sessionId)
    }
    suspend fun createSchedule(conn: ServerConnection, sessionId: String, request: JsonObject): dev.minios.ocremote.domain.model.ServerSchedule {
        check(isV2(conn)); return v2.createSchedule(conn, sessionId, request)
    }
    suspend fun updateSchedule(conn: ServerConnection, scheduleId: String, pause: Boolean): dev.minios.ocremote.domain.model.ServerSchedule {
        check(isV2(conn)); return v2.updateSchedule(conn, scheduleId, pause)
    }
    suspend fun removeSchedule(conn: ServerConnection, scheduleId: String) {
        check(isV2(conn)); v2.removeSchedule(conn, scheduleId)
    }
    suspend fun artifactProviders(conn: ServerConnection, directory: String): List<dev.minios.ocremote.domain.model.ServerArtifact.Provider> {
        if (!isV2(conn)) throw UnsupportedOperationException("Artifacts require V2")
        return v2.artifactProviders(conn, directory)
    }
    suspend fun artifacts(conn: ServerConnection, directory: String, sessionId: String?): List<dev.minios.ocremote.domain.model.ServerArtifact> {
        check(isV2(conn)); return v2.artifacts(conn, directory, sessionId)
    }
    suspend fun artifact(conn: ServerConnection, directory: String, artifactId: String): dev.minios.ocremote.domain.model.ServerArtifact.Content {
        check(isV2(conn)); return v2.artifact(conn, directory, artifactId)
    }
    suspend fun saveArtifact(conn: ServerConnection, directory: String, artifactId: String?, sessionId: String, title: String,
        entry: String, files: Map<String, String>, provider: String?): dev.minios.ocremote.domain.model.ServerArtifact {
        check(isV2(conn)); return v2.saveArtifact(conn, directory, artifactId, sessionId, title, entry, files, provider)
    }
    suspend fun removeArtifact(conn: ServerConnection, directory: String, artifactId: String) {
        check(isV2(conn)); v2.removeArtifact(conn, directory, artifactId)
    }
    suspend fun importSession(conn: ServerConnection, transfer: JsonObject, directory: String): Session =
        sessionActions.importSession(conn, transfer, directory)
    suspend fun instructions(conn: ServerConnection, sessionId: String): List<dev.minios.ocremote.domain.model.SessionDetails.Instruction> {
        if (!isV2(conn)) throw UnsupportedOperationException("Instruction entries require V2")
        return v2.instructions(conn, sessionId)
    }
    suspend fun putInstruction(conn: ServerConnection, sessionId: String, key: String, value: JsonElement) {
        check(isV2(conn)); v2.putInstruction(conn, sessionId, key, value)
    }
    suspend fun removeInstruction(conn: ServerConnection, sessionId: String, key: String) {
        check(isV2(conn)); v2.removeInstruction(conn, sessionId, key)
    }
    suspend fun references(conn: ServerConnection, directory: String): List<dev.minios.ocremote.domain.model.SessionDetails.Reference> {
        check(isV2(conn)); return v2.references(conn, directory)
    }
    suspend fun sessionContext(conn: ServerConnection, sessionId: String): List<MessageWithParts> {
        check(isV2(conn)); return v2.sessionContext(conn, sessionId)
    }
    suspend fun sessionGoal(conn: ServerConnection, sessionId: String, directory: String): dev.minios.ocremote.domain.model.SessionDetails.Goal? {
        check(isV2(conn)); return v2.sessionGoal(conn, sessionId, directory)
    }
    suspend fun shellJobs(conn: ServerConnection, directory: String): List<dev.minios.ocremote.domain.model.ServerShellJob> {
        check(isV2(conn)); return v2.shellJobs(conn, directory)
    }
    suspend fun shellJob(conn: ServerConnection, directory: String, jobId: String): dev.minios.ocremote.domain.model.ServerShellJob {
        check(isV2(conn)); return v2.shellJob(conn, directory, jobId)
    }
    suspend fun createShellJob(conn: ServerConnection, directory: String, sessionId: String, command: String): dev.minios.ocremote.domain.model.ServerShellJob {
        check(isV2(conn)); return v2.createShellJob(conn, directory, sessionId, command)
    }
    suspend fun shellOutput(conn: ServerConnection, directory: String, jobId: String, cursor: Long): dev.minios.ocremote.domain.model.ServerShellJob.Output {
        check(isV2(conn)); return v2.shellOutput(conn, directory, jobId, cursor)
    }
    suspend fun removeShellJob(conn: ServerConnection, directory: String, jobId: String) {
        check(isV2(conn)); v2.removeShellJob(conn, directory, jobId)
    }
    suspend fun sessionStatistics(conn: ServerConnection, from: Long?, to: Long?, projectId: String?, timezone: String): dev.minios.ocremote.domain.model.SessionStatistics {
        check(isV2(conn)); return v2.sessionStatistics(conn, from, to, projectId, timezone)
    }
    suspend fun backgroundSession(conn: ServerConnection, sessionId: String, directory: String?): SessionBackgroundResult =
        sessionActions.backgroundSession(conn, sessionId, directory)

    suspend fun providerIntegrationMethods(conn: ServerConnection, providerId: String, directory: String?) =
        serverAdministration.providerIntegrationMethods(conn, providerId, directory)
    suspend fun integrations(conn: ServerConnection, directory: String?): List<ServerIntegration> =
        serverAdministration.integrations(conn, directory)
    suspend fun integrationMethods(conn: ServerConnection, integrationId: String, directory: String?): McpOAuthMethods =
        serverAdministration.integrationMethods(conn, integrationId, directory)
    suspend fun addIntegrationSource(conn: ServerConnection, url: String, directory: String?) =
        serverAdministration.addIntegrationSource(conn, url, directory)
    suspend fun connectIntegrationMethod(conn: ServerConnection, integrationId: String, method: McpOAuthMethod,
        answer: JsonObject?, key: String?, directory: String?, canMutate: () -> Boolean = { true }) =
        serverAdministration.connectIntegrationMethod(conn, integrationId, method, answer, key, directory, canMutate)
    suspend fun integrationCommandStatus(conn: ServerConnection, integrationId: String, attemptId: String, directory: String?) =
        serverAdministration.integrationCommandStatus(conn, integrationId, attemptId, directory)
    suspend fun cancelIntegrationCommand(conn: ServerConnection, integrationId: String, attemptId: String, directory: String?) =
        serverAdministration.cancelIntegrationCommand(conn, integrationId, attemptId, directory)
    suspend fun invalidateProviderCatalog(conn: ServerConnection, directory: String?) =
        serverAdministration.invalidateProviderCatalog(conn, directory)
    suspend fun credentials(conn: ServerConnection): List<ServerCredential> = serverAdministration.credentials(conn)
    suspend fun renameCredential(conn: ServerConnection, id: String, label: String, canMutate: () -> Boolean = { true }) =
        serverAdministration.renameCredential(conn, id, label, canMutate)
    suspend fun activateCredential(conn: ServerConnection, id: String, canMutate: () -> Boolean = { true }) =
        serverAdministration.activateCredential(conn, id, canMutate)
    suspend fun removeCredential(conn: ServerConnection, id: String, canMutate: () -> Boolean = { true }) =
        serverAdministration.removeCredential(conn, id, canMutate)
    suspend fun shellSettings(conn: ServerConnection): ServerShellSettings = serverAdministration.shellSettings(conn)
    suspend fun setGlobalShell(conn: ServerConnection, shell: String?) = serverAdministration.setGlobalShell(conn, shell)

    suspend fun consoleOrganizations(conn: ServerConnection): List<ConsoleOrganization> =
        serverAdministration.consoleOrganizations(conn)

    suspend fun switchConsoleOrganization(conn: ServerConnection, organization: ConsoleOrganization) =
        serverAdministration.switchConsoleOrganization(conn, organization)
    suspend fun clientMcpSocket(conn: ServerConnection, name: String, directory: String?): ClientMcpSocket {
        if (!isV2(conn)) throw UnsupportedOperationException("Client MCP requires V2")
        return v2.clientMcpSocket(conn, name, directory)
    }

    internal suspend fun typedModels(
        conn: ServerConnection,
        types: Set<RequestedModelType>,
        directory: String? = null,
    ): List<TypedModel> {
        if (!isV2(conn)) throw UnsupportedOperationException("Typed generation catalogs require V2")
        return TypedModelsApi(httpClient, json).list(conn, types, directory)
    }
    suspend fun skills(conn: ServerConnection, directory: String?, workspaceId: String? = null): List<dev.minios.ocremote.domain.model.ServerSkill> =
        if (isV2(conn)) v2.skills(conn, directory) else readV1Skills(httpClient, json, conn, directory, workspaceId)
    suspend fun activateSkill(conn: ServerConnection, sessionId: String, skillId: String) =
        sessionActions.activateSkill(conn, sessionId, skillId)
    suspend fun plugins(conn: ServerConnection, directory: String?): List<ServerPlugin> =
        serverAdministration.plugins(conn, directory)
    suspend fun checkPlugins(conn: ServerConnection, directory: String?): List<ServerPlugin> =
        serverAdministration.checkPlugins(conn, directory)
    suspend fun updatePlugin(conn: ServerConnection, target: String, directory: String?) =
        serverAdministration.updatePlugin(conn, target, directory)

    private suspend fun requirePersistentApi(conn: ServerConnection) {
        if (!isV2(conn)) throw UnsupportedOperationException("Persistent terminals and logs require V2")
    }
    suspend fun persistentTerminals(conn: ServerConnection, sessionId: String): List<dev.minios.ocremote.domain.model.PersistentTerminal> {
        requirePersistentApi(conn); return v2.persistentTerminals(conn, sessionId)
    }
    suspend fun persistentTerminalCapability(conn: ServerConnection): Boolean? {
        val cached = ServerProtocolRegistry.freshMetadata(conn)
        if (cached != null) {
            // Refresh V2 on a new user operation: the server can enable or disable its
            // persistent service without a reconnect or a change to the API version.
            return if (cached.protocol == ServerProtocol.V1) false else v2.persistentTerminalCapability(conn)
        }
        // The negotiation read already checked /api/info. Missing capability remains unknown
        // and must be validated by the scoped session terminal list before any creation.
        val metadata = ServerProtocolRegistry.resolveMetadata(httpClient, json, conn)
        return if (metadata.protocol == ServerProtocol.V1) false else metadata.persistentPty
    }

    suspend fun renamePersistentTerminal(conn: ServerConnection, ptyId: String, title: String?): dev.minios.ocremote.domain.model.PersistentTerminal {
        requirePersistentApi(conn)
        return v2.renamePersistentTerminal(conn, ptyId, title)
    }
    suspend fun createPersistentTerminal(conn: ServerConnection, sessionId: String, title: String, cwd: String): dev.minios.ocremote.domain.model.PersistentTerminal {
        requirePersistentApi(conn); return v2.createPersistentTerminal(conn, sessionId, title, cwd)
    }
    suspend fun persistentSnapshot(conn: ServerConnection, ptyId: String): dev.minios.ocremote.domain.model.PersistentTerminal.Snapshot {
        requirePersistentApi(conn); return v2.persistentSnapshot(conn, ptyId)
    }
    suspend fun persistentRead(conn: ServerConnection, sessionId: String): dev.minios.ocremote.domain.model.PersistentTerminal.ReadResult? {
        requirePersistentApi(conn); return v2.persistentRead(conn, sessionId)
    }
    suspend fun removePersistentTerminal(conn: ServerConnection, ptyId: String) {
        requirePersistentApi(conn); v2.removePersistentTerminal(conn, ptyId)
    }
    suspend fun persistentSocket(conn: ServerConnection, terminal: dev.minios.ocremote.domain.model.PersistentTerminal,
        attachmentId: String, takeover: Boolean, control: Boolean = true): PersistentTerminalSocket {
        requirePersistentApi(conn); return v2.persistentSocket(conn, terminal, attachmentId, takeover, control)
    }
    suspend fun resizePersistentTerminal(conn: ServerConnection, id: String, attachmentId: String, cols: Int, rows: Int) {
        requirePersistentApi(conn); v2.resizePersistentTerminal(conn, id, attachmentId, cols, rows)
    }
    suspend fun sessionLog(conn: ServerConnection, sessionId: String, after: Long?): dev.minios.ocremote.domain.model.SessionLogPage {
        requirePersistentApi(conn); return readV2SessionLog(httpClient, json, conn, sessionId, after)
    }
    suspend fun followSessionLog(conn: ServerConnection, sessionId: String, after: Long?, onUpdate: suspend (dev.minios.ocremote.domain.model.SessionLogPage.Update) -> Unit) {
        requirePersistentApi(conn); followV2SessionLog(httpClient, json, conn, sessionId, after, onUpdate)
    }

    suspend fun savedPermissions(conn: ServerConnection, projectId: String? = null): List<SavedPermission> =
        serverAdministration.savedPermissions(conn, projectId)

    suspend fun updateSavedPermission(conn: ServerConnection, id: String, action: String, resource: String): SavedPermission =
        serverAdministration.updateSavedPermission(conn, id, action, resource)

    suspend fun removeSavedPermission(conn: ServerConnection, id: String) = serverAdministration.removeSavedPermission(conn, id)

    /** V2 has a server-wide session index; V1 needs each known checkout scope. */
    suspend fun sessionListDirectories(conn: ServerConnection, projects: List<Project>): List<String?> =
        sessionCheckoutScopes(isV2(conn), projects)

    suspend fun listWorktrees(conn: ServerConnection, project: Project) = worktrees.list(conn, project, isV2(conn))

    suspend fun createWorktree(conn: ServerConnection, project: Project, name: String,
        branch: String? = null, from: String? = null, parent: String? = null) = worktrees.create(conn, project, isV2(conn), name, branch, from, parent)

    suspend fun resetWorktree(conn: ServerConnection, project: Project, directory: String) {
        if (isV2(conn)) throw UnsupportedOperationException("Worktree reset is not exposed by V2")
        worktrees.reset(conn, project, directory)
    }

    suspend fun removeWorktree(conn: ServerConnection, project: Project, directory: String) =
        worktrees.remove(conn, project, isV2(conn), directory)

    suspend fun refreshWorktrees(conn: ServerConnection, project: Project) {
        if (isV2(conn)) worktrees.refresh(conn, project)
    }

    suspend fun moveSession(conn: ServerConnection, sessionId: String, directory: String, moveChanges: Boolean = false) =
        sessionActions.moveSession(conn, sessionId, directory, moveChanges)

    private suspend fun isV2(conn: ServerConnection): Boolean =
        ServerProtocolRegistry.resolve(httpClient, json, conn) == ServerProtocol.V2

    // ============ Global ============

    suspend fun getHealth(conn: ServerConnection): ServerHealth {
        if (isV2(conn)) return v2.health(conn)
        val response = httpClient.get("${conn.baseUrl}/global/health") {
            conn.authHeader?.let { header("Authorization", it) }
        }
        healthStatusException(response.status.value)?.let { throw it }
        return response.body()
    }

    /**
     * Get server paths (home directory, worktree, etc.).
     * GET /path
     */
    suspend fun getServerPaths(conn: ServerConnection, directory: String? = null, workspaceId: String? = null): ServerPaths {
        if (isV2(conn)) {
            require(workspaceId == null) { "Legacy workspace IDs are not V2 locations" }
            return v2.paths(conn, directory)
        }
        return httpClient.get("${conn.baseUrl}/path") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
        }.body()
    }

    // ============ Read-only V1 diagnostics ============

    suspend fun diagnosticToolIds(conn: ServerConnection, directory: String?, workspaceId: String?) =
        LegacyDiagnosticsApi(httpClient, json).toolIds(conn, directory, workspaceId)

    suspend fun diagnosticToolSchemas(conn: ServerConnection, directory: String?, workspaceId: String?,
        provider: String, model: String,
    ) = LegacyDiagnosticsApi(httpClient, json).toolSchemas(conn, directory, workspaceId, provider, model)

    suspend fun diagnosticLsp(conn: ServerConnection, directory: String?, workspaceId: String?) =
        LegacyDiagnosticsApi(httpClient, json).lsp(conn, directory, workspaceId)

    suspend fun diagnosticFormatters(conn: ServerConnection, directory: String?, workspaceId: String?) =
        LegacyDiagnosticsApi(httpClient, json).formatters(conn, directory, workspaceId)

    // ============ Project ============

    suspend fun listProjects(conn: ServerConnection, archived: Boolean = false): List<Project> {
        if (isV2(conn)) return v2.projects(conn, archived)
        return httpClient.get("${conn.baseUrl}/project") {
            conn.authHeader?.let { header("Authorization", it) }
        }.body()
    }

    suspend fun updateProjectMetadata(conn: ServerConnection, project: Project, patch: JsonObject): Project =
        ProjectManagementApi(httpClient, json).update(conn, project, patch, isV2(conn))

    suspend fun initializeProjectGit(conn: ServerConnection, directory: String, provider: String = "git") =
        ProjectManagementApi(httpClient, json).initializeGit(conn, directory, isV2(conn), provider)

    suspend fun redeemPairingLink(input: String, serverUrl: String): PairingCredentials {
        val target = pairingTarget(input, serverUrl)
        return pairingClients.create().use { client -> redeemPairing(client, json, target) }
    }

    suspend fun listWorkspaces(
        conn: ServerConnection,
        directory: String,
        workspaceId: String? = null,
    ): List<WorkspaceInfo> {
        if (isV2(conn)) return emptyList() // V2 identifies workspaces by location, not workspace IDs.
        return legacyWorkspaces.list(conn, directory, workspaceId)
    }

    private suspend fun requireLegacyWorkspaces(conn: ServerConnection) {
        if (isV2(conn)) throw UnsupportedOperationException("Workspace adapters use the V1 API; V2 uses locations and worktrees")
    }
    suspend fun workspaceAdapters(conn: ServerConnection, directory: String, sourceWorkspace: String?): List<LegacyWorkspace.Adapter> {
        requireLegacyWorkspaces(conn); return legacyWorkspaces.adapters(conn, directory, sourceWorkspace)
    }
    suspend fun workspaceStatuses(conn: ServerConnection, directory: String, sourceWorkspace: String?): List<LegacyWorkspace.Status> {
        requireLegacyWorkspaces(conn); return legacyWorkspaces.statuses(conn, directory, sourceWorkspace)
    }
    suspend fun syncWorkspaceInventory(conn: ServerConnection, directory: String, sourceWorkspace: String?) {
        requireLegacyWorkspaces(conn); legacyWorkspaces.sync(conn, directory, sourceWorkspace)
    }
    suspend fun createWorkspace(conn: ServerConnection, directory: String, sourceWorkspace: String?, id: String, type: String, branch: String?, extra: JsonElement?): WorkspaceInfo {
        requireLegacyWorkspaces(conn); return legacyWorkspaces.create(conn, directory, sourceWorkspace, id, type, branch, extra)
    }
    suspend fun removeWorkspace(conn: ServerConnection, directory: String, sourceWorkspace: String?, workspaceId: String) {
        requireLegacyWorkspaces(conn); legacyWorkspaces.remove(conn, directory, sourceWorkspace, workspaceId)
    }
    suspend fun warpSession(conn: ServerConnection, directory: String, sourceWorkspace: String?, sessionId: String, destination: String?, copyChanges: Boolean) {
        requireLegacyWorkspaces(conn); legacyWorkspaces.warp(conn, directory, sourceWorkspace, sessionId, destination, copyChanges)
    }

    suspend fun getProjectIdForDirectory(conn: ServerConnection, directory: String): String {
        require(directory.isNotBlank())
        return if (isV2(conn)) v2.projectIdAt(conn, directory) else getCurrentProject(conn, directory).id
    }

    suspend fun getCurrentProject(conn: ServerConnection, directory: String? = null): Project {
        if (isV2(conn)) return v2.currentProject(conn, directory)
        return httpClient.get("${conn.baseUrl}/project/current") {
            conn.authHeader?.let { header("Authorization", it) }
            directory?.let { directoryHeader(it); parameter("directory", it) }
        }.body()
    }

    // ============ Agents ============

    /**
     * List available agents (build, plan, etc.).
     * GET /agent
     * Returns agents filtered to primary/visible ones for the mode selector.
     */
    suspend fun listAgents(conn: ServerConnection, directory: String? = null, workspaceId: String? = null): List<AgentInfo> {
        if (isV2(conn)) return v2.agents(conn, directory)
        return httpClient.get("${conn.baseUrl}/agent") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
        }.body()
    }

    // ============ Session ============

    suspend fun supportsSessionRestore(conn: ServerConnection): Boolean = isV2(conn)

    suspend fun listArchivedSessions(conn: ServerConnection): List<Session> =
        if (isV2(conn)) v2.sessions(conn, archived = true).filter { it.isArchived }
        else listV1ArchivedSessions(httpClient, json, conn)

    suspend fun setSessionArchived(conn: ServerConnection, session: Session, archived: Boolean): Session =
        sessionActions.setSessionArchived(conn, session, archived)

    suspend fun listSessions(conn: ServerConnection, directory: String? = null): List<Session> {
        if (isV2(conn)) return v2.sessions(conn, directory)
        return httpClient.get("${conn.baseUrl}/session") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            parameter("roots", "true")
        }.body()
    }

    /** A bounded V2 page with an opaque continuation. V1 has no server cursor, so it
     * retains its existing bounded catalogue and explicitly refuses continuation. */
    internal suspend fun voiceSessionPage(conn: ServerConnection, pageSize: Int, cursor: String?): BoundedSessionCatalogue {
        require(pageSize in 1..50)
        if (isV2(conn)) return v2.boundedRootSessions(conn, pageSize, cursor)
        require(cursor == null) { "V1 session pagination is not supported" }
        return boundedVoiceSessions(conn, 500)
    }

    /** Bounded root discovery for assistant queries; never use unbounded sessions() here. */
    internal suspend fun boundedVoiceSessions(conn: ServerConnection, maxRows: Int = 500): BoundedSessionCatalogue {
        require(maxRows in 1..500)
        if (isV2(conn)) return v2.boundedRootSessions(conn, maxRows)
        val sessions = listSessions(conn)
        return BoundedSessionCatalogue(sessions.take(maxRows), sessions.size <= maxRows)
    }

    suspend fun listSessionStatuses(
        conn: ServerConnection,
        directory: String? = null,
        workspaceId: String? = null,
    ): Map<String, SessionStatus> {
        if (isV2(conn)) return v2.statuses(conn)
        val payload: JsonObject = httpClient.get("${conn.baseUrl}/session/status") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
        }.body()
        return payload.mapValues { (_, value) ->
            val status = value.jsonObject
            when (status["type"]?.jsonPrimitive?.content) {
                "busy" -> SessionStatus.Busy
                "retry" -> SessionStatus.Retry(
                    attempt = status["attempt"]?.jsonPrimitive?.intOrNull ?: 0,
                    message = status["message"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    next = status["next"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0,
                )
                else -> SessionStatus.Idle
            }
        }
    }

    suspend fun getSession(conn: ServerConnection, sessionId: String, directory: String? = null, workspaceId: String? = null): Session {
        if (isV2(conn)) return v2.session(conn, sessionId)
        return getScopedV1Session(httpClient, conn, sessionId, directory, workspaceId)
    }

    suspend fun listSessionInbox(conn: ServerConnection, sessionId: String): List<V2InboxItem> =
        sessionActions.listSessionInbox(conn, sessionId)

    suspend fun cancelSessionInbox(conn: ServerConnection, sessionId: String, inboxId: String) =
        sessionActions.cancelSessionInbox(conn, sessionId, inboxId)

    suspend fun changeSessionInboxDelivery(conn: ServerConnection, sessionId: String, inboxId: String, delivery: String) =
        sessionActions.changeSessionInboxDelivery(conn, sessionId, inboxId, delivery)

    suspend fun listChildSessions(
        conn: ServerConnection,
        sessionId: String,
        directory: String? = null,
        remainingBudget: Int? = null,
        workspaceId: String? = null,
    ): List<Session> {
        require(remainingBudget == null || remainingBudget in 1..100)
        if (isV2(conn)) return if (remainingBudget == null) v2.sessions(conn, directory, sessionId)
            else v2.childSessions(conn, directory, sessionId, remainingBudget)
        val children: List<Session> = httpClient.get("${conn.baseUrl}/session/$sessionId/children") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
        }.body()
        return if (remainingBudget == null) children else children.take(remainingBudget)
    }

    suspend fun createSession(
        conn: ServerConnection,
        title: String? = null,
        parentId: String? = null,
        directory: String? = null,
        workspaceId: String? = null,
    ): Session = sessionActions.createSession(conn, title, parentId, directory, workspaceId)

    suspend fun deleteSession(
        conn: ServerConnection,
        sessionId: String,
        directory: String? = null,
        workspaceId: String? = null,
        current: () -> Boolean = { true },
    ): Boolean = sessionActions.deleteSession(conn, sessionId, directory, workspaceId, current)

    suspend fun updateSession(conn: ServerConnection, sessionId: String, title: String): Session =
        sessionActions.updateSession(conn, sessionId, title)

    suspend fun abortSession(conn: ServerConnection, sessionId: String, directory: String? = null): Boolean =
        sessionActions.abortSession(conn, sessionId, directory)

    /** Retired public entry point. Never probe or mutate a server, even for a stale caller. */
    suspend fun shareSession(
        conn: ServerConnection,
        sessionId: String,
        directory: String? = null,
        workspaceId: String? = null,
        current: () -> Boolean = { true },
    ): SessionShareResult.Published {
        throw IllegalStateException("Session publication is disabled by app policy")
    }

    /** Retired public entry point. A legacy local-link cleanup is not public unpublication. */
    suspend fun unshareSession(
        conn: ServerConnection,
        sessionId: String,
        directory: String? = null,
        workspaceId: String? = null,
        current: () -> Boolean = { true },
    ): SessionShareResult.Unpublished {
        throw IllegalStateException("Session unpublication is disabled by app policy")
    }

    /**
     * Summarize (compact) a session to reduce context.
     * POST /session/{sessionId}/summarize
     */
    suspend fun summarizeSession(
        conn: ServerConnection,
        sessionId: String,
        providerId: String,
        modelId: String
    ): Boolean = sessionActions.summarizeSession(conn, sessionId, providerId, modelId)

    /**
     * Revert (undo) messages starting from the given messageId.
     * POST /session/{sessionId}/revert
     */
    suspend fun revertSession(conn: ServerConnection, sessionId: String, messageId: String): Session =
        sessionActions.revertSession(conn, sessionId, messageId)

    /**
     * Unrevert (redo) the last reverted message in a session.
     * POST /session/{sessionId}/unrevert
     */
    suspend fun unrevertSession(conn: ServerConnection, sessionId: String): Session =
        sessionActions.unrevertSession(conn, sessionId)

    /**
     * Fork a session (create a new session from a message point).
     * POST /session/{sessionId}/fork
     */
    suspend fun forkSession(conn: ServerConnection, sessionId: String, messageId: String? = null,
        directory: String? = null, workspaceId: String? = null,
        current: () -> Boolean = { true },
    ): Session = sessionActions.forkSession(conn, sessionId, messageId, directory, workspaceId, current)

    /**
     * Execute a server-side command in a session.
     * POST /session/{sessionId}/command
     * Body: { command: String, arguments: String }
     */
    suspend fun executeCommand(
        conn: ServerConnection,
        sessionId: String,
        command: String,
        arguments: String = "",
        directory: String? = null
    ): Boolean = sessionActions.executeCommand(conn, sessionId, command, arguments, directory)

    /**
     * Run a shell command in a session.
     * POST /session/{sessionId}/shell
     */
    suspend fun runShellCommand(
        conn: ServerConnection,
        sessionId: String,
        command: String,
        agent: String,
        model: ModelSelection? = null,
        directory: String? = null
    ): Boolean = sessionActions.runShellCommand(conn, sessionId, command, agent, model, directory)

    suspend fun createPty(
        conn: ServerConnection,
        title: String? = null,
        cwd: String? = null,
        directory: String? = null,
        workspaceId: String? = null,
        command: String? = null,
        args: List<String>? = null,
    ): PtyInfo {
        if (isV2(conn)) {
            require(workspaceId == null) { "Legacy workspace IDs are not V2 locations" }
            return v2.createPty(conn, title, cwd, directory, command, args)
        }
        if (BuildConfig.DEBUG) {
            Log.d("OpenCodeApi", "createPty: request")
        }
        val response = httpClient.post("${conn.baseUrl}/pty") {
            conn.authHeader?.let { header("Authorization", it) }
            legacyPtyScope(directory, workspaceId)
            contentType(ContentType.Application.Json)
            setBody(PtyCreateRequest(title = title, cwd = cwd, command = command, args = args))
        }
        val body = response.bodyAsText()
        if (BuildConfig.DEBUG) {
            Log.d("OpenCodeApi", "createPty: status=${response.status}")
        }
        if (!response.status.isSuccess()) {
            throw java.io.IOException("createPty failed: ${response.status}")
        }

        val info = parsePtyInfoFromCreateResponse(body, title, cwd)
        if (BuildConfig.DEBUG) {
            Log.d("OpenCodeApi", "createPty: response parsed")
        }
        return info
    }

    private fun parsePtyInfoFromCreateResponse(body: String, title: String?, cwd: String?): PtyInfo {
        val trimmed = body.trim()

        // Most servers return the full PtyInfo object.
        runCatching { return json.decodeFromString(PtyInfo.serializer(), trimmed) }

        // Some local builds return only an id or wrap it in data/pty.
        val id = extractPtyIdFromResponse(trimmed)
            ?: throw java.io.IOException("createPty: could not parse PTY id")

        return PtyInfo(
            id = id,
            title = title ?: "Tab",
            command = "/bin/sh",
            args = emptyList(),
            cwd = cwd ?: "/",
            status = "running",
            pid = 0,
        )
    }

    private fun extractPtyIdFromResponse(responseBody: String): String? {
        // Raw string id: "pty_xxx" or pty_xxx
        val plain = responseBody.removeSurrounding("\"").trim()
        if (plain.startsWith("pty_")) return plain

        return runCatching {
            val root = json.parseToJsonElement(responseBody)
            findPtyId(root)
        }.getOrNull()
    }

    private fun findPtyId(element: JsonElement): String? {
        val obj = element as? JsonObject ?: return null

        obj["id"]?.jsonPrimitive?.contentOrNull?.let {
            if (it.startsWith("pty_")) return it
        }

        obj["pty"]?.let { nested ->
            findPtyId(nested)?.let { return it }
        }
        obj["data"]?.let { nested ->
            findPtyId(nested)?.let { return it }
        }
        obj["result"]?.let { nested ->
            findPtyId(nested)?.let { return it }
        }

        return null
    }

    /** Legacy servers may remove exited PTYs; V2 retains them until explicit removal. */
    suspend fun getPty(
        conn: ServerConnection,
        ptyId: String,
        directory: String?,
        workspaceId: String? = null,
    ): PtyInfo? {
        val modern = isV2(conn)
        return try {
            if (modern) {
                require(workspaceId == null)
                v2.getPty(conn, ptyId, directory)
            } else {
                httpClient.prepareGet("${conn.baseUrl}/pty/${ptyId.encodeURLPathPart()}") {
                    conn.authHeader?.let { header("Authorization", it) }
                    legacyPtyScope(directory, workspaceId)
                }.execute { response ->
                    requireOpenCodeResponse(response, json)
                    json.decodeFromString<PtyInfo>(response.bodyAsText()).also { check(it.id == ptyId) }
                }
            }
        } catch (error: OpenCodeHttpException) {
            if (error.statusCode == 404) null else throw error
        }
    }

    /** False means the scoped PTY was already absent; other failures are not successful removal. */
    suspend fun removePty(conn: ServerConnection, ptyId: String, directory: String? = null, workspaceId: String? = null): Boolean {
        val modern = isV2(conn)
        return try {
            if (modern) {
                require(workspaceId == null)
                v2.removePty(conn, ptyId, directory)
            } else {
                httpClient.prepareDelete("${conn.baseUrl}/pty/${ptyId.encodeURLPathPart()}") {
                    conn.authHeader?.let { header("Authorization", it) }
                    legacyPtyScope(directory, workspaceId)
                }.execute { response -> requireOpenCodeResponse(response, json) }
            }
            true
        } catch (error: OpenCodeHttpException) {
            if (error.statusCode == 404) false else throw error
        }
    }

    suspend fun updatePtySize(
        conn: ServerConnection,
        ptyId: String,
        cols: Int,
        rows: Int,
        directory: String? = null,
        workspaceId: String? = null,
    ): Boolean {
        if (isV2(conn)) { require(workspaceId == null); return v2.resizePty(conn, ptyId, cols, rows, directory) }
        val body = PtyUpdateRequest(size = PtySize(rows = rows, cols = cols))
        if (BuildConfig.DEBUG) {
            Log.d("OpenCodeApi", "updatePtySize: ${cols}x$rows")
        }
        val response = httpClient.put("${conn.baseUrl}/pty/${ptyId.encodeURLPathPart()}") {
            conn.authHeader?.let { header("Authorization", it) }
            legacyPtyScope(directory, workspaceId)
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        if (BuildConfig.DEBUG) {
            Log.d("OpenCodeApi", "updatePtySize: status=${response.status}")
        }
        return response.status.isSuccess()
    }

    suspend fun openPtySocket(
        conn: ServerConnection,
        ptyId: String,
        cursor: Int,
        directory: String? = null,
        workspaceId: String? = null,
    ): PtySocket = openPtySocket(conn, ptyId, cursor.toLong(), directory, workspaceId)

    suspend fun openPtySocket(
        conn: ServerConnection,
        ptyId: String,
        cursor: Long? = -1L,
        directory: String? = null,
        workspaceId: String? = null,
    ): PtySocket {
        if (isV2(conn)) { require(workspaceId == null); return v2.ptySocket(conn, ptyId, cursor, directory) }
        val ticket = legacyPtyTicket(httpClient, json, conn, ptyId, directory, workspaceId)
        val wsBase = when {
            conn.baseUrl.startsWith("https://") -> conn.baseUrl.replaceFirst("https://", "wss://")
            conn.baseUrl.startsWith("http://") -> conn.baseUrl.replaceFirst("http://", "ws://")
            else -> conn.baseUrl
        }
        val session = try {
            httpClient.webSocketSession {
                method = HttpMethod.Get
                url("$wsBase/pty/${ptyId.encodeURLPathPart()}/connect")
                cursor?.let { parameter("cursor", it) }
                // A PTY ticket is for OpenCode; a same-origin proxy can still require profile auth.
                conn.authHeader?.let { header(HttpHeaders.Authorization, it) }
                ticket?.let { parameter("ticket", it) }
                legacyPtyScope(directory, workspaceId)
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            val status = legacyPtyHandshakeStatus(e)
            val diagnostic = "V1 PTY WebSocket handshake failed: ${e.javaClass.simpleName}; " +
                "status=${status ?: "unavailable"}; ticketed=${ticket != null}"
            // The original exception may include the ticket URL or response headers.
            Log.w(TAG, diagnostic)
            val failure = java.io.IOException(diagnostic)
            if ((status == null || status == 404) &&
                isLegacyPtyMissing(httpClient, conn, ptyId, directory, workspaceId)
            ) {
                throw OpenCodeHttpException(404).apply { initCause(failure) }
            }
            throw failure
        }
        return PtySocket(session, json)
    }

    // ============ Messages ============

    suspend fun listMessages(
        conn: ServerConnection,
        sessionId: String,
        limit: Int? = null,
        directory: String? = null,
    ): List<MessageWithParts> = sessionHistory.page(conn, sessionId, limit, directory = directory).messages

    suspend fun listMessagesPage(
        conn: ServerConnection,
        sessionId: String,
        limit: Int? = null,
        before: String? = null,
        directory: String? = null,
        workspaceId: String? = null,
    ): MessagePage = sessionHistory.page(conn, sessionId, limit, before, directory, workspaceId)

    suspend fun getMessage(
        conn: ServerConnection, sessionId: String, messageId: String,
        directory: String? = null, workspaceId: String? = null,
    ): MessageWithParts = sessionHistory.message(conn, sessionId, messageId, directory, workspaceId)

    /**
     * Send a prompt asynchronously (fire-and-forget).
     * Returns 204 No Content immediately.
     * @param directory The session's working directory, sent as x-opencode-directory header
     *                  so the server resolves the correct project context.
     */
    suspend fun promptAsync(
        conn: ServerConnection,
        sessionId: String,
        messageId: String,
        parts: List<PromptPart>,
        model: ModelSelection? = null,
        agent: String? = null,
        variant: String? = null,
        directory: String? = null,
        metadata: JsonObject? = null,
        workspaceId: String? = null,
    ) = sessionActions.promptAsync(conn, sessionId, messageId, parts, model, agent, variant, directory, metadata, workspaceId)

    suspend fun switchSessionModelV2(
        conn: ServerConnection,
        sessionId: String,
        model: ModelSelection,
        variant: String? = null,
        directory: String? = null,
        workspaceId: String? = null,
    ) = sessionActions.switchSessionModelV2(conn, sessionId, model, variant)

    // ============ Permissions ============

    /**
     * Reply to a permission request.
     * POST /permission/{requestID}/reply
     * Body: { reply: "once" | "always" | "reject", message?: string }
     */
    suspend fun replyToPermission(
        conn: ServerConnection,
        requestId: String,
        reply: String, // "once", "always", or "reject"
        message: String? = null,
        directory: String? = null,
        workspaceId: String? = null,
    ): Boolean {
        if (isV2(conn)) return v2.replyPermission(conn, requestId, reply, message, directory)
        val body = buildMap<String, String> {
            put("reply", reply)
            message?.let { put("message", it) }
        }
        val result = httpClient.post("${conn.baseUrl}/permission/$requestId/reply") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        return result.status.isSuccess()
    }

    /**
     * List pending permission requests.
     * GET /permission
     */
    suspend fun listPendingPermissions(conn: ServerConnection, directory: String? = null, workspaceId: String? = null): List<PermissionRequest> {
        if (isV2(conn)) return v2.permissions(conn, directory)
        return httpClient.get("${conn.baseUrl}/permission") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
        }.body()
    }

    // ============ MCP ============

    suspend fun getMcpStatus(conn: ServerConnection, directory: String? = null): Map<String, McpStatus> {
        if (isV2(conn)) return v2.mcp(conn, directory)
        val response = httpClient.get("${conn.baseUrl}/mcp") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
        }
        if (!response.status.isSuccess()) throw RuntimeException("MCP status failed: ${response.status}")
        return response.body()
    }

    suspend fun connectMcp(conn: ServerConnection, name: String, directory: String? = null): Boolean =
        updateMcpConnection(conn, name, connect = true, directory)

    suspend fun disconnectMcp(conn: ServerConnection, name: String, directory: String? = null): Boolean =
        updateMcpConnection(conn, name, connect = false, directory)

    private suspend fun updateMcpConnection(
        conn: ServerConnection,
        name: String,
        connect: Boolean,
        directory: String?,
    ): Boolean {
        if (isV2(conn)) return v2.updateMcp(conn, name, connect, directory)
        val action = if (connect) "connect" else "disconnect"
        val response = httpClient.post("${conn.baseUrl}/mcp/${name.encodeURLPathPart()}/$action") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
        }
        if (!response.status.isSuccess()) throw RuntimeException("MCP $action failed: ${response.status}")
        return response.body()
    }

    suspend fun startMcpAuth(conn: ServerConnection, name: String, directory: String? = null): McpAuthStart {
        if (isV2(conn)) error("Connect this MCP integration using the OpenCode v2 web client")
        val response = httpClient.post("${conn.baseUrl}/mcp/${name.encodeURLPathPart()}/auth") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
        }
        if (!response.status.isSuccess()) throw RuntimeException("MCP authentication failed: ${response.status}")
        return response.body()
    }

    suspend fun addMcp(conn: ServerConnection, name: String, config: JsonObject, directory: String?) {
        require(name.isNotBlank())
        if (isV2(conn)) v2.addMcp(conn, name, config, directory) else addV1Mcp(httpClient, conn, name, config, directory)
    }

    suspend fun mcpOAuthMethods(conn: ServerConnection, name: String, directory: String?): dev.minios.ocremote.domain.model.McpOAuthMethods =
        if (isV2(conn)) v2.mcpOAuthMethods(conn, name, directory)
        else dev.minios.ocremote.domain.model.McpOAuthMethods(null, listOf(dev.minios.ocremote.domain.model.McpOAuthMethod("legacy", "OAuth")))
    suspend fun beginMcpOAuth(conn: ServerConnection, name: String, integrationId: String?, methodId: String,
        answer: JsonObject?, directory: String?): dev.minios.ocremote.domain.model.McpOAuthChallenge {
        if (isV2(conn)) return v2.beginMcpOAuth(conn, requireNotNull(integrationId), methodId, answer, directory)
        val legacy = startMcpAuth(conn, name, directory)
        return dev.minios.ocremote.domain.model.McpOAuthChallenge(legacy.authorizationUrl, "legacy", state = legacy.oauthState)
    }
    suspend fun completeMcpOAuth(conn: ServerConnection, name: String, integrationId: String?, attemptId: String?,
        code: String?, directory: String?, canMutate: () -> Boolean = { true },
    ) {
        val v2Request = isV2(conn)
        if (!canMutate()) throw kotlinx.coroutines.CancellationException("OAuth attempt changed")
        if (v2Request) v2.completeMcpOAuth(conn, requireNotNull(integrationId), requireNotNull(attemptId), code, directory)
        else httpClient.preparePost("${conn.baseUrl}/mcp/${name.encodeURLPathPart()}/auth/callback") {
            conn.authHeader?.let { header(HttpHeaders.Authorization, it) }; directoryHeader(directory)
            contentType(ContentType.Application.Json); setBody(buildJsonObject { put("code", requireNotNull(code)) })
        }.execute { check(it.status.isSuccess()) { "MCP OAuth completion failed: HTTP ${it.status.value}" } }
    }
    suspend fun mcpOAuthStatus(conn: ServerConnection, integrationId: String, attemptId: String, directory: String?) =
        v2.mcpOAuthStatus(conn, integrationId, attemptId, directory)
    suspend fun cancelMcpOAuth(conn: ServerConnection, integrationId: String, attemptId: String, directory: String?) =
        v2.cancelMcpOAuth(conn, integrationId, attemptId, directory)
    suspend fun removeMcp(conn: ServerConnection, name: String, directory: String?) {
        if (!isV2(conn)) throw UnsupportedOperationException("Removing runtime MCP servers requires V2")
        v2.removeMcp(conn, name, directory)
    }
    suspend fun mcpResources(conn: ServerConnection, directory: String?): dev.minios.ocremote.domain.model.McpResourceCatalog {
        return if (isV2(conn)) v2.mcpResources(conn, directory) else readV1McpResources(httpClient, json, conn, directory)
    }

    // ============ Questions ============

    /**
     * Reply to a question request.
     * POST /question/{requestID}/reply
     * Body: { answers: string[][] }
     */
    suspend fun replyToQuestion(
        conn: ServerConnection,
        requestId: String,
        answers: List<List<String>>,
        directory: String? = null,
        workspaceId: String? = null,
        sessionId: String? = null,
    ): Boolean {
        if (isV2(conn)) return v2.replyQuestion(conn, requestId, answers, directory, sessionId)
        val url = "${conn.baseUrl}/question/$requestId/reply"
        val bodyJson = json.encodeToString(QuestionReplyBody.serializer(), QuestionReplyBody(answers = answers))
        val result = httpClient.post(url) {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
            setBody(io.ktor.http.content.TextContent(bodyJson, ContentType.Application.Json))
        }
        Log.i(
            TAG,
            "Question reply: request=$requestId answers=${answers.size} status=${result.status.value}",
        )
        return result.status.isSuccess()
    }

    /**
     * Reject a question request.
     * POST /question/{requestID}/reject
     */
    suspend fun rejectQuestion(
        conn: ServerConnection,
        requestId: String,
        directory: String? = null,
        workspaceId: String? = null,
        sessionId: String? = null,
    ): Boolean {
        if (isV2(conn)) return v2.rejectQuestion(conn, requestId, directory, sessionId)
        val url = "${conn.baseUrl}/question/$requestId/reject"
        val result = httpClient.post(url) {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
        }
        Log.i(TAG, "Question reject: request=$requestId status=${result.status.value}")
        return result.status.isSuccess()
    }

    /**
     * List pending question requests.
     * GET /question
     */
    suspend fun listPendingQuestions(conn: ServerConnection, directory: String? = null, workspaceId: String? = null): List<QuestionRequest> {
        if (isV2(conn)) return v2.questions(conn, directory)
        val response = httpClient.get("${conn.baseUrl}/question") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
        }
        Log.i(TAG, "Pending questions request: status=${response.status.value}")
        return response.body()
    }

    // ============ Config / Providers ============

    /**
     * Get connected providers and models for the selected scope.
     * V1's /config/providers may retain its pre-auth instance snapshot; /provider is also
     * used by the web client and merges that snapshot with the current credential catalog.
     */
    suspend fun getProviders(conn: ServerConnection, directory: String? = null, workspaceId: String? = null): ProvidersResponse =
        serverAdministration.getProviders(conn, directory, workspaceId)

    /**
     * Get provider catalog with connection status.
     * GET /provider
     */
    suspend fun listProviderCatalog(conn: ServerConnection, directory: String? = null, workspaceId: String? = null): ProviderCatalogResponse =
        serverAdministration.listProviderCatalog(conn, directory, workspaceId)

    /**
     * Get available auth methods for providers.
     * GET /provider/auth
     */
    suspend fun getProviderAuthMethods(conn: ServerConnection): Map<String, List<ProviderAuthMethod>> =
        serverAdministration.getProviderAuthMethods(conn)

    /**
     * Start OAuth authorization for a provider.
     * POST /provider/{providerID}/oauth/authorize
     */
    suspend fun authorizeProviderOauth(
        conn: ServerConnection,
        providerId: String,
        methodIndex: Int
    ): ProviderOauthAuthorization? = serverAdministration.authorizeProviderOauth(conn, providerId, methodIndex)

    /**
     * Complete OAuth authorization for a provider.
     * POST /provider/{providerID}/oauth/callback
     */
    suspend fun completeProviderOauth(
        conn: ServerConnection,
        providerId: String,
        methodIndex: Int,
        code: String? = null
    ): Boolean = serverAdministration.completeProviderOauth(conn, providerId, methodIndex, code)

    /**
     * Set API key auth for provider.
     * PUT /auth/{providerID}
     */
    suspend fun setProviderApiKey(conn: ServerConnection, providerId: String, apiKey: String): Boolean =
        serverAdministration.setProviderApiKey(conn, providerId, apiKey)

    /**
     * Remove stored auth for provider.
     * DELETE /auth/{providerID}
     */
    suspend fun removeProviderAuth(conn: ServerConnection, providerId: String): Boolean =
        serverAdministration.removeProviderAuth(conn, providerId)

    /**
     * Get current server config.
     * GET /config
     */
    suspend fun getConfig(conn: ServerConnection, directory: String? = null, workspaceId: String? = null): ServerConfigResponse =
        serverAdministration.getConfig(conn, directory, workspaceId)

    /**
     * Get global server config.
     * GET /global/config
     */
    suspend fun getGlobalConfig(conn: ServerConnection): ServerConfigResponse = serverAdministration.getGlobalConfig(conn)

    /**
     * Patch global server config.
     * PATCH /global/config
     */
    suspend fun updateGlobalConfig(conn: ServerConnection, patch: ServerConfigPatch): ServerConfigResponse =
        serverAdministration.updateGlobalConfig(conn, patch)

    /**
     * Dispose global instances and force provider/auth state refresh.
     * POST /global/dispose
     */
    suspend fun disposeGlobal(conn: ServerConnection): Boolean = serverAdministration.disposeGlobal(conn)

    // ============ Commands ============

    /**
     * List available slash commands.
     * GET /command
     */
    suspend fun listCommands(conn: ServerConnection, directory: String? = null, workspaceId: String? = null): List<CommandInfo> {
        if (isV2(conn)) return v2.commands(conn, directory)
        return httpClient.get("${conn.baseUrl}/command") {
            conn.authHeader?.let { header("Authorization", it) }
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
        }.body()
    }

    // ============ Files ============

    suspend fun fileCapabilities(conn: ServerConnection, workspaceId: String? = null): WorkspaceFileCapabilities =
        workspaceFiles.capabilities(conn, workspaceId)

    suspend fun fileStatuses(conn: ServerConnection, directory: String, workspaceId: String? = null): List<WorkspaceGitStatus> {
        check(!workspaceFiles.usesV2(conn, workspaceId)) { "File status is unavailable on the V2 filesystem API" }
        return httpClient.get("${conn.baseUrl}/file/status") {
            conn.authHeader?.let { header("Authorization", it) }; directoryHeader(directory)
            parameter("directory", directory); workspaceId?.let { parameter("workspace", it) }
        }.body()
    }

    suspend fun workspaceRawPatch(conn: ServerConnection, directory: String, workspaceId: String? = null): String =
        LegacyPatchApi(httpClient, json).raw(conn, directory, workspaceId)

    suspend fun applyWorkspacePatch(conn: ServerConnection, directory: String, workspaceId: String? = null, patch: String): Boolean =
        LegacyPatchApi(httpClient, json).apply(conn, directory, workspaceId, patch)

    suspend fun workspaceVcsStatus(conn: ServerConnection, directory: String, workspaceId: String? = null): List<WorkspaceVcsChange> {
        if (workspaceFiles.usesV2(conn, workspaceId)) return v2.vcsStatus(conn, directory)
        return readWorkspaceVcsV1(httpClient, json, conn, "/vcs/status", directory, workspaceId = workspaceId) ?: fileStatuses(conn, directory, workspaceId).map {
            WorkspaceVcsChange(it.path, it.additions, it.deletions, it.status)
        }
    }

    suspend fun workspaceVcsReviewBase(conn: ServerConnection, directory: String): WorkspaceReviewBase? {
        check(isV2(conn)) { "Review base discovery requires OpenCode V2" }
        return v2.vcsReviewBase(conn, directory)
    }

    suspend fun workspaceVcsBranches(conn: ServerConnection, directory: String): List<String> {
        check(isV2(conn)) { "Branch discovery requires OpenCode V2" }
        return v2.vcsBranches(conn, directory)
    }

    suspend fun workspaceVcsDiff(conn: ServerConnection, directory: String, mode: WorkspaceDiffMode, workspaceId: String? = null, base: String? = null): List<WorkspaceVcsChange> {
        val isV2 = workspaceFiles.usesV2(conn, workspaceId)
        require(isV2 || base == null) { "Explicit review base requires OpenCode V2" }
        val query = mapOf("mode" to workspaceDiffMode(mode, isV2), "context" to "3")
        if (isV2) return v2.vcsDiff(conn, directory, mode, base)
        return readWorkspaceVcsV1(httpClient, json, conn, "/vcs/diff", directory, query, workspaceId)
            ?: error("This server does not support the project diff API")
    }

    suspend fun searchText(conn: ServerConnection, pattern: String, directory: String? = null, workspaceId: String? = null): List<SearchMatch> {
        if (workspaceFiles.usesV2(conn, workspaceId)) error("Text search is unavailable in the OpenCode v2 API")
        val matches: JsonArray = httpClient.get("${conn.baseUrl}/find") {
            conn.authHeader?.let { header("Authorization", it) }
            parameter("pattern", pattern)
            directoryHeader(directory)
            directory?.let { parameter("directory", it) }
            workspaceId?.let { parameter("workspace", it) }
        }.body()
        return matches.mapNotNull { element ->
            val match = element as? JsonObject ?: return@mapNotNull null
            fun text(key: String): String? = when (val value = match[key]) {
                is kotlinx.serialization.json.JsonPrimitive -> value.contentOrNull
                is JsonObject -> (value["text"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                else -> null
            }
            SearchMatch(text("path") ?: return@mapNotNull null, text("lines").orEmpty(),
                (match["line_number"] ?: match["lineNumber"])?.jsonPrimitive?.intOrNull ?: 1,
                (match["absolute_offset"] ?: match["absoluteOffset"])?.jsonPrimitive?.intOrNull ?: 0)
        }
    }

    suspend fun findFiles(
        conn: ServerConnection, query: String, type: String? = null, directory: String? = null,
        limit: Int? = null, dirs: String? = null, workspaceId: String? = null,
    ): List<String> = workspaceFiles.find(conn, query, type, directory, limit, dirs, workspaceId)

    suspend fun readFile(
        conn: ServerConnection, path: String, directory: String? = null,
        maxResponseBytes: Long = 32L * 1024 * 1024, workspaceId: String? = null,
    ): FileContent = workspaceFiles.read(conn, path, directory, maxResponseBytes, workspaceId)

    /** Create a folder without a chat session, agent, provider, or shell interpolation. */
    suspend fun createDirectory(conn: ServerConnection, parentDirectory: String, folderName: String): String {
        val windows = isWindowsServerPath(parentDirectory) || parentDirectory.startsWith("\\\\") ||
            parentDirectory.startsWith("//")
        require(parentDirectory.startsWith('/') || windows) { "An absolute parent directory is required" }
        val parent = if (windows) parentDirectory.replace('\\', '/') else parentDirectory
        val name = (if (windows) folderName.replace('\\', '/') else folderName).trim().trim('/')
            .replace(Regex("/+"), "/")
        val segments = name.split('/')
        require(name.isNotBlank() && segments.none { it == "." || it == ".." } &&
            name.none { it.isISOControl() } &&
            (!windows || name.none { it in "<>:\"|?*" })) { "Invalid folder name" }
        val target = "${parent.trimEnd('/')}/$name"
        suspend fun exists(): Boolean {
            var relativeParent = ""
            for (segment in segments) {
                // V1 may return HTTP500 for a missing directory: only list confirmed parents.
                val entry = listDirectory(conn, path = relativeParent, directory = parent).firstOrNull {
                    (if (windows) it.name.substringAfterLast('\\') else it.name).equals(segment, ignoreCase = windows)
                } ?: return false
                if (entry.type != "directory") throw java.nio.file.FileAlreadyExistsException(target)
                relativeParent = if (relativeParent.isEmpty()) segment else "$relativeParent/$segment"
            }
            return true
        }

        if (exists()) return target
        val command = if (windows) "powershell.exe" else "mkdir"
        val args = if (windows) listOf(
            "-NoLogo", "-NoProfile", "-NonInteractive", "-Command",
            "[System.IO.Directory]::CreateDirectory('${target.replace("'", "''")}') | Out-Null",
        ) else listOf("-p", "--", name)
        val pty = createPty(conn, title = "mkdir", cwd = parent, directory = parent, command = command, args = args)
        try {
            val created = kotlinx.coroutines.withTimeoutOrNull(15_000) {
                while (true) {
                    if (exists()) return@withTimeoutOrNull true
                    val process = getPty(conn, pty.id, parent)
                    // Recheck after exit: mkdir can finish between the listing and the process query.
                    if (process == null || process.status == "exited") return@withTimeoutOrNull exists()
                    kotlinx.coroutines.delay(100)
                }
                @Suppress("UNREACHABLE_CODE") false
            }
            check(created == true) { "Directory was not created" }
            return target
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                kotlinx.coroutines.withTimeoutOrNull(3_000) {
                    try {
                        removePty(conn, pty.id, directory = parent)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (error !is OpenCodeHttpException || error.statusCode != 404) {
                            Log.e("OpenCodeApi", "Failed to remove folder creation PTY", error)
                        }
                    }
                }
            }
        }
    }

    suspend fun listDirectory(
        conn: ServerConnection, path: String = "", directory: String? = null, workspaceId: String? = null,
    ): List<FileNode> = workspaceFiles.list(conn, path, directory, workspaceId)
}

// ============ Request/Response DTOs ============

@Serializable
data class WorkspaceInfo(
    val id: String,
    val type: String,
    val branch: String? = null,
    val name: String? = null,
    val directory: String? = null,
    @SerialName("projectID") val projectId: String,
    val timeUsed: Long = 0,
    val extra: JsonElement? = null,
)

data class MessagePage(
    val messages: List<MessageWithParts>,
    val nextCursor: String?,
)

@Serializable
data class PromptPart(
    val type: String,
    val text: String? = null,
    val path: String? = null,
    val mime: String? = null,
    val url: String? = null,
    val filename: String? = null,
    val source: JsonElement? = null,
)

@Serializable
data class PtyCreateRequest(
    val title: String? = null,
    val cwd: String? = null,
    val command: String? = null,
    val args: List<String>? = null,
)

@Serializable
data class PtyInfo(
    val id: String,
    val title: String,
    val command: String,
    val args: List<String>,
    val cwd: String,
    val status: String,
    val pid: Int
)

@Serializable
data class PtyUpdateRequest(
    val title: String? = null,
    val size: PtySize? = null
)

@Serializable
data class PtySize(
    val rows: Int,
    val cols: Int
)

@Serializable
data class ModelSelection(
    @SerialName("providerID") val providerId: String,
    @SerialName("modelID") val modelId: String
)

@Serializable
data class V2InboxItem(
    val id: String,
    @SerialName("sessionID") val sessionId: String,
    val type: String,
    val payload: JsonObject,
    val delivery: String,
    val time: TimeInfo,
)

@Serializable
data class OutputFormat(
    val type: String,
    val schema: String? = null
)

@Serializable
data class QuestionReplyBody(
    val answers: List<List<String>>
)

@Serializable
data class SearchMatch(
    val path: String,
    val lines: String,
    val lineNumber: Int,
    val absoluteOffset: Int
)

@Serializable
data class WorkspaceGitStatus(val path: String, @SerialName("added") val additions: Int = 0,
    @SerialName("removed") val deletions: Int = 0, val status: String)

@Serializable
data class FileContent(
    val type: String,
    val content: String,
    val encoding: String? = null,
    val mimeType: String? = null,
    val diff: String? = null,
)

@Serializable
data class FileNode(
    val name: String,
    val path: String,
    val type: String,
    val absolute: String? = null,
    val ignored: Boolean = false,
    val size: Long? = null,
    val modified: Long? = null
)

// ============ Permission/Question Request DTOs ============

@Serializable
data class PermissionRequest(
    val id: String,
    @SerialName("sessionID") val sessionId: String,
    val permission: String,
    val patterns: List<String> = emptyList(),
    val metadata: Map<String, JsonElement>? = null,
    val always: List<String> = emptyList(),
    val tool: ToolRef? = null
)

@Serializable
data class McpStatus(
    val status: String,
    val error: String? = null,
    val title: String? = null,
    @SerialName("integrationID") val integrationId: String? = null,
)

@Serializable
data class McpAuthStart(
    val authorizationUrl: String,
    val oauthState: String? = null,
)

@Serializable
data class QuestionRequest(
    val id: String,
    @SerialName("sessionID") val sessionId: String,
    val questions: List<QuestionInfo>,
    val tool: ToolRef? = null,
    val requiresWebUi: Boolean = false,
    @kotlinx.serialization.Transient
    val nativeForm: JsonObject? = null,
)

@Serializable
data class QuestionInfo(
    val question: String,
    val header: String,
    val options: List<QuestionOption>,
    val multiple: Boolean = false,
    val custom: Boolean = true,
    val key: String? = null
)

@Serializable
data class QuestionOption(
    val label: String,
    val description: String,
    val value: String? = null
)

// ============ Provider DTOs ============

@Serializable
data class ProvidersResponse(
    val providers: List<ProviderInfo>,
    val default: Map<String, String> = emptyMap()
)

@Serializable
data class ProviderCatalogResponse(
    val all: List<ProviderInfo>,
    val default: Map<String, String> = emptyMap(),
    val connected: List<String> = emptyList()
)

@Serializable
data class ProviderAuthMethod(
    val type: String,
    val label: String
)

@Serializable
data class ProviderOauthAuthorization(
    val url: String = "",
    val method: String = "none",
    val instructions: String = ""
)

internal class ProviderAuthException(
    val statusCode: Int,
    message: String,
) : Exception(message)

internal fun providerAuthErrorMessage(
    json: Json,
    statusCode: Int,
    body: String,
    fallback: String,
): String {
    val parsed = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject
    val data = parsed?.get("data") as? JsonObject
    val error = parsed?.get("error") as? JsonObject
    val errors = parsed?.get("errors") as? JsonArray
    val detail = sequenceOf(
        data?.get("message"),
        error?.get("message"),
        parsed?.get("message"),
        errors?.firstOrNull()?.let { it as? JsonObject }?.get("message"),
    ).mapNotNull { element ->
        runCatching { element?.jsonPrimitive?.contentOrNull }.getOrNull()
    }.firstOrNull { it.isNotBlank() }
        ?: body.takeIf { it.isNotBlank() && !it.trimStart().startsWith("<") }

    val conciseDetail = detail
        ?.lineSequence()
        ?.firstOrNull { it.isNotBlank() }
        ?.trim()
        ?.removePrefix("Error: ")
        ?.take(240)
    return if (conciseDetail.isNullOrBlank()) {
        "$fallback (HTTP $statusCode)"
    } else {
        "$conciseDetail (HTTP $statusCode)"
    }
}

@Serializable
data class ServerConfigResponse(
    @SerialName("disabled_providers") val disabledProviders: List<String> = emptyList(),
    @SerialName("enabled_providers") val enabledProviders: List<String>? = null,
    val model: String? = null,
    @SerialName("small_model") val smallModel: String? = null,
    @SerialName("default_agent") val defaultAgent: String? = null,
    val readOnly: Boolean = false,
    val modelVariant: String? = null,
)

@Serializable
data class ServerConfigPatch(
    @SerialName("disabled_providers") val disabledProviders: List<String>? = null,
    val model: String? = null,
    @SerialName("small_model") val smallModel: String? = null,
    @SerialName("default_agent") val defaultAgent: String? = null
)

@Serializable
data class ProviderInfo(
    val id: String,
    val name: String,
    val source: String = "",
    val env: List<String> = emptyList(),
    val key: String? = null,
    val options: Map<String, JsonElement> = emptyMap(),
    val models: Map<String, ProviderModel> = emptyMap(),
    @SerialName("integrationID") val integrationId: String? = null,
)

@Serializable
data class ProviderModel(
    val id: String,
    @SerialName("providerID") val providerId: String = "",
    val name: String,
    val family: String? = null,
    val status: String = "active",
    val capabilities: ModelCapabilities? = null,
    val cost: ModelCost? = null,
    val limit: ModelLimit? = null,
    val variants: Map<String, JsonElement>? = null
)

@Serializable
data class ModelCapabilities(
    val temperature: Boolean = false,
    val reasoning: Boolean = false,
    val attachment: Boolean = false,
    val toolcall: Boolean = false
)

@Serializable
data class ModelCost(
    val input: Double = 0.0,
    val output: Double = 0.0,
    val cache: CacheCost? = null
) {
    @Serializable
    data class CacheCost(
        val read: Double = 0.0,
        val write: Double = 0.0
    )
}

@Serializable
data class ModelLimit(
    val context: Int = 0,
    val input: Int? = null,
    val output: Int = 0
)

// ============ Agent DTOs ============

@Serializable
data class AgentInfo(
    val name: String,
    val description: String? = null,
    val mode: String = "primary", // "primary", "subagent", "all"
    val hidden: Boolean = false,
    val color: String? = null,
    val model: ModelSelection? = null,
)

// ============ Command DTOs ============

@Serializable
data class CommandInfo(
    val name: String,
    val description: String? = null,
    val source: String? = null, // "command", "mcp", "skill"
    val hints: List<String> = emptyList()
)

// ============ Server Paths ============

@Serializable
data class ServerPaths(
    val home: String = "",
    val state: String = "",
    val config: String = "",
    val worktree: String = "",
    val directory: String = ""
)
