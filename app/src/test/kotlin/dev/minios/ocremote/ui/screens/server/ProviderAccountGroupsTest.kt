package dev.minios.ocremote.ui.screens.server

import dev.minios.ocremote.domain.model.IntegrationConnection
import dev.minios.ocremote.domain.model.IntegrationConnectionStatus
import dev.minios.ocremote.domain.model.McpOAuthMethod
import dev.minios.ocremote.domain.model.ServerCredential
import dev.minios.ocremote.domain.model.ServerIntegration
import org.junit.Assert.*
import org.junit.Test

class ProviderAccountGroupsTest {
    private fun account(id: String, integration: String, active: Boolean = false) =
        ServerCredential(id, integration, id, active, ServerCredential.Kind("oauth"))

    @Test fun explicitSharedIntegrationIsShownOnceWithEveryAccountAndEnvironmentConnection() {
        val providers = listOf(
            ProviderToggle("alias-a", "A", enabled = true, integrationId = "real-login"),
            ProviderToggle("alias-b", "B", enabled = true, integrationId = "real-login"),
        )
        val status = IntegrationConnectionStatus("needs_auth", "SSO required", "https://sso.example")
        val integration = ServerIntegration("real-login", "Different display name",
            listOf(McpOAuthMethod("login", "Sign in", type = "oauth")),
            connections = listOf(IntegrationConnection("credential", id = "active", status = status),
                IntegrationConnection("env", name = "PUBLIC_KEY")))
        val accounts = listOf(account("inactive", "real-login"), account("active", "real-login", active = true))
        val group = providerAccountGroups(providers, listOf(integration), accounts).single()
        assertEquals("real-login", group.integrationId)
        assertEquals("Different display name", group.name)
        assertEquals(listOf("alias-a", "alias-b"), group.providers.map { it.providerId })
        assertEquals(listOf("active", "inactive"), group.accounts.map { it.id })
        assertEquals("PUBLIC_KEY", group.environment.single().name)
        assertEquals(status, group.integration!!.connections.first().status)
        assertTrue(group.canAdd)
    }

    @Test fun everyUnmatchedCredentialRemainsAccessibleIncludingMcpAndRemovedSources() {
        val mcp = ServerIntegration("mcp-login", "MCP login", emptyList(), source = "mcp")
        val accounts = listOf(account("missing", "removed"), account("mcp-account", "mcp-login"))
        val groups = providerAccountGroups(emptyList(), listOf(mcp), accounts)
        assertEquals(setOf("missing", "mcp-account"), groups.flatMap { it.accounts }.map { it.id }.toSet())
        assertNull(groups.single { it.integrationId == "removed" }.integration)
        assertTrue(groups.none { it.canAdd })
        assertEquals("MCP login", groups.single { it.integrationId == "mcp-login" }.name)
    }

    @Test fun unusedMcpRegistryIsNotDuplicatedAndAvailableProviderSourcesRemainDiscoverable() {
        val groups = providerAccountGroups(emptyList(), listOf(
            ServerIntegration("mcp", "MCP", listOf(McpOAuthMethod("login", "Sign in", type = "oauth")), source = "mcp"),
            ServerIntegration("available", "Available", listOf(McpOAuthMethod("", "Key", type = "key"))),
            ServerIntegration("env", "Environment", emptyList(), connections = listOf(IntegrationConnection("env", name = "KEY"))),
        ), emptyList())
        assertEquals(setOf("available", "env"), groups.map { it.integrationId }.toSet())
        assertTrue(groups.single { it.integrationId == "available" }.canAdd)
        assertFalse(groups.single { it.integrationId == "env" }.canAdd)
    }

    @Test fun credentialIdentityIsNotGuessedFromProviderNamesOrDuplicatedInput() {
        val providers = listOf(ProviderToggle("wrong-id", "Same name", enabled = true, integrationId = "explicit"))
        val accounts = listOf(account("saved", "other"), account("saved", "other"))
        val groups = providerAccountGroups(providers, emptyList(), accounts)
        assertTrue(groups.single { it.integrationId == "explicit" }.accounts.isEmpty())
        assertEquals(1, groups.single { it.integrationId == "other" }.accounts.size)
    }
}
