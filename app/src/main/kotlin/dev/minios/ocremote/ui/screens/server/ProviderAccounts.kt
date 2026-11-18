package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.domain.model.IntegrationConnection
import dev.minios.ocremote.domain.model.ServerCredential
import dev.minios.ocremote.domain.model.ServerIntegration

/** Captured by UI actions, not reconstructed from the current server when a dialog submits. */
data class ProviderAccountScope(val connectionGeneration: Long, val configurationRevision: Long)

data class ProviderAccountGroup(
    val integrationId: String,
    val name: String,
    val providers: List<ProviderToggle>,
    val integration: ServerIntegration?,
    val accounts: List<ServerCredential>,
    val environment: List<IntegrationConnection>,
) {
    val canAdd: Boolean get() = integration?.methods?.any {
        it.type in setOf("key", "oauth", "external", "command")
    } == true
}

/** One owner per integration, including credentials whose provider/source is no longer installed.
 * Never infer a credential's integration from a display name or duplicate shared accounts per alias.
 */
internal fun providerAccountGroups(
    providers: List<ProviderToggle>,
    integrations: List<ServerIntegration>,
    credentials: List<ServerCredential>,
): List<ProviderAccountGroup> {
    val byIntegration = providers.filter { !it.integrationId.isNullOrBlank() }.groupBy { it.integrationId!! }
    val metadata = integrations.associateBy { it.id }
    val accounts = credentials.distinctBy { it.id }.groupBy { it.integrationId }
    val ids = byIntegration.keys + accounts.keys + integrations.filter {
        it.source != "mcp" && (it.connections.isNotEmpty() || it.methods.any { method ->
            method.type in setOf("key", "oauth", "external", "command")
        })
    }.map { it.id }
    return ids.map { id ->
        val aliases = byIntegration[id].orEmpty()
        val integration = metadata[id]
        ProviderAccountGroup(
            integrationId = id,
            name = integration?.name ?: aliases.joinToString(" / ") { it.providerName }.ifBlank { id },
            providers = aliases,
            integration = integration,
            accounts = accounts[id].orEmpty().sortedWith(compareByDescending<ServerCredential> { it.active }.thenBy { it.label.lowercase() }),
            environment = integration?.connections.orEmpty().filter { it.type == "env" },
        )
    }.sortedWith(compareByDescending<ProviderAccountGroup> { it.accounts.isNotEmpty() || it.environment.isNotEmpty() }
        .thenBy { it.name.lowercase() })
}
