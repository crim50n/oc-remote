package dev.minios.ocremote.data.repository

import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

/** Local UI exposure only. Never use this preference as a server authorization or connection flag. */
enum class AdditionalApiFeature(val protocol: ServerProtocol? = ServerProtocol.V2) {
    SCHEDULES, ARTIFACTS, SESSION_DETAILS, SHELL_JOBS, SESSION_LOG,
    GENERATION, WEB_SEARCH, INTEGRATION_SOURCES, SAVED_PERMISSIONS, SESSION_IMPORT,
    CLIENT_MCP, MCP_RESOURCES,
    PROJECT_CANONICAL,
    MCP_RUNTIME(null), GUI_PROTOTYPE(null),
    LEGACY_DIAGNOSTICS(ServerProtocol.V1), RAW_PATCH(ServerProtocol.V1),
    CONSOLE_ORGANIZATIONS(ServerProtocol.V1),
}

fun additionalApiFeatureAllowed(enabled: Boolean, protocol: ServerProtocol?, feature: AdditionalApiFeature): Boolean =
    enabled && protocol != null && (feature.protocol == null || feature.protocol == protocol)

/** Every owner starts closed until DataStore has delivered its persisted value. No network side effects. */
fun SettingsRepository.observeAdditionalApiFeatures(scope: CoroutineScope): StateFlow<Boolean> =
    additionalApiFeatures.stateIn(scope, SharingStarted.Eagerly, false)

fun SettingsRepository.additionalApiFeatureGate(
    scope: CoroutineScope, connection: ServerConnection, feature: AdditionalApiFeature,
): () -> Boolean {
    val enabled = observeAdditionalApiFeatures(scope)
    return { additionalApiFeatureAllowed(enabled.value, ServerProtocolRegistry.knownProtocol(connection), feature) }
}
