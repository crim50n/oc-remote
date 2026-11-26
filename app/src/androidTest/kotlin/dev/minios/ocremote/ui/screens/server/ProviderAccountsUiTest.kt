package dev.minios.ocremote.ui.screens.server

import android.graphics.Bitmap
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.IntegrationConnection
import dev.minios.ocremote.domain.model.IntegrationConnectionStatus
import dev.minios.ocremote.domain.model.McpOAuthMethod
import dev.minios.ocremote.domain.model.ServerCredential
import dev.minios.ocremote.domain.model.ServerIntegration
import dev.minios.ocremote.testing.RussianFixtureActivity
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.io.File

class ProviderAccountsUiTest {
    @get:Rule val compose = createAndroidComposeRule<RussianFixtureActivity>()

    private val id = "fixture-copilot-login"
    private val name = "GitHub Copilot"
    private val primary = ServerCredential("cred_fixture_primary", id, "OAuth", true, ServerCredential.Kind("oauth"))
    private val backup = ServerCredential("cred_fixture_backup", id, "Рабочий аккаунт", false, ServerCredential.Kind("oauth"))
    private val source = "file:///fixture/plugins/copilot/index.js"
    private val signInUrl = "https://fixture.invalid/reconnect"
    private val calls = mutableListOf<String>()
    private val context get() = compose.activity

    @Test fun compactRussianListAndMenusDispatchOnlyTheChosenAccount() {
        render(providers())
        assertEquals("Провайдеры", context.getString(R.string.server_settings_providers))
        node(R.string.server_settings_providers).assertIsDisplayed()
        compose.onAllNodesWithText(name).assertCountEquals(1)
        compose.onAllNodesWithText("OAuth", ignoreCase = true).assertCountEquals(1)
        node(R.string.provider_accounts_active).assertIsDisplayed()
        compose.onNodeWithText(source, substring = true).assertDoesNotExist()
        node(R.string.provider_accounts_selection_hint).assertDoesNotExist()
        node(R.string.session_rename_button).assertDoesNotExist()
        node(R.string.delete).assertDoesNotExist()
        node(R.string.credentials_activate).assertDoesNotExist()
        capture("providers-v2-ru-list.png")

        openAccountMenu(primary)
        menuItem(R.string.session_rename_button).assertIsDisplayed()
        menuNode(R.string.credentials_activate).assertDoesNotExist()
        menuItem(R.string.session_rename_button).performClick()
        compose.runOnIdle { assertEquals(listOf("rename:${primary.id}"), calls) }

        openAccountMenu(backup)
        menuItem(R.string.credentials_activate).assertIsDisplayed()
        menuItem(R.string.session_rename_button).assertIsDisplayed()
        menuItem(R.string.delete).assertIsDisplayed()
        capture("providers-v2-ru-menu.png")
        menuItem(R.string.credentials_activate).performClick()
        openAccountMenu(backup)
        menuItem(R.string.delete).performClick()
        compose.onAllNodesWithText(context.getString(R.string.provider_accounts_add)).onFirst()
            .assertIsEnabled().performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(context.getString(R.string.integration_sources_title)))
        node(R.string.integration_sources_title).assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf("rename:${primary.id}", "use:${backup.id}", "delete:${backup.id}", "add:$id", "sources"), calls)
        }
    }

    @Test fun routesDiagnosticsAndBothReconnectPathsRemainReachable() {
        render(providers(extended = true))
        node(R.string.provider_accounts_routes).assertIsDisplayed()
        node(R.string.provider_accounts_environment).assertIsDisplayed()
        compose.onAllNodesWithText(context.getString(R.string.provider_accounts_needs_auth)).assertCountEquals(2)
        compose.onNodeWithText("Copilot Enterprise").assertDoesNotExist()
        compose.onNodeWithText("Detached route").assertIsDisplayed()
        compose.onNodeWithText(source, substring = true).assertDoesNotExist()
        capture("providers-v2-ru-reconnect.png")

        description(R.string.provider_accounts_details, name).performClick()
        assertDetailsCloseVisible()
        dialogText("Copilot Enterprise").performScrollTo().assertIsDisplayed()
        dialogText(source, substring = true).performScrollTo().assertIsDisplayed()
        dialogText(context.getString(R.string.provider_accounts_shared)).performScrollTo().assertIsDisplayed()
        dialogText(context.getString(R.string.provider_accounts_selection_hint)).performScrollTo().assertIsDisplayed()
        capture("providers-v2-ru-details.png")
        closeDetails()

        description(R.string.provider_accounts_details, "Detached route").performClick()
        dialogText("fixture-detached", substring = true).performScrollTo().assertIsDisplayed()
        closeDetails()

        openAccountMenu(backup)
        menuItem(R.string.provider_accounts_sign_in).performClick()
        description(R.string.provider_accounts_sign_in).performClick()
        compose.runOnIdle { assertEquals(listOf("add:$id", "status:$signInUrl"), calls) }
    }

    @Test fun searchPreservesRouteAndAccountMatchesAndBusyGuardsBlockMutations() {
        val state = mutableStateOf(providers(extended = true))
        val connected = mutableStateOf(true)
        render(state.value, liveState = state, connected = connected)
        val search = description(R.string.websearch_search)
        search.performTextReplacement("fixture_backup")
        compose.onNodeWithText(name).assertIsDisplayed()
        compose.onNodeWithText("Detached route").assertDoesNotExist()
        search.performTextReplacement("fixture/standalone")
        compose.onNodeWithText("Detached route").assertIsDisplayed()
        compose.onNodeWithText(name).assertDoesNotExist()
        search.performTextReplacement("enterprise")
        compose.onNodeWithText(name).assertIsDisplayed()
        search.performImeAction()
        description(R.string.chat_clear).performClick()

        openAccountMenu(backup)
        menuItem(R.string.credentials_activate).assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(isSaving = true) }
        node(R.string.provider_accounts_add).assertIsNotEnabled()
        overflow(backup).assertIsNotEnabled()
        description(R.string.provider_accounts_sign_in).assertIsNotEnabled()
        node(R.string.integration_sources_title).assertIsNotEnabled()
        description(R.string.provider_accounts_details, name).assertIsEnabled()
        node(R.string.credentials_activate).assertDoesNotExist()

        compose.runOnIdle { state.value = state.value.copy(isSaving = false, isLoading = true) }
        node(R.string.provider_accounts_add).assertIsNotEnabled()
        overflow(primary).assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(isLoading = false, accountScope = null) }
        overflow(primary).assertIsNotEnabled()
        compose.runOnIdle {
            state.value = state.value.copy(accountScope = ProviderAccountScope(1, 1))
            connected.value = false
        }
        overflow(primary).assertIsNotEnabled()
        node(R.string.provider_accounts_add).assertIsNotEnabled()
        compose.runOnIdle { assertEquals(emptyList<String>(), calls) }
    }

    private fun providers(extended: Boolean = false): ServerSettingsUiState {
        val copilot = ProviderToggle("github-copilot", name, source, integrationId = id, enabled = true)
        val extra = ProviderToggle(
            "fixture-copilot-enterprise", "Copilot Enterprise", "fixture/enterprise", enabled = true, integrationId = id,
        )
        val detached = ProviderToggle("fixture-detached", "Detached route", "fixture/standalone", enabled = true)
        val routes = if (extended) listOf(copilot, extra, detached) else listOf(copilot)
        val connections = if (!extended) emptyList() else listOf(
            IntegrationConnection(
                type = "env", name = "FIXTURE_TOKEN",
                status = IntegrationConnectionStatus("needs_auth", "Обновите данные для входа из переменных среды.", signInUrl),
            ),
            IntegrationConnection(
                type = "credential", id = backup.id,
                status = IntegrationConnectionStatus("needs_auth", "Войдите в аккаунт снова."),
            ),
        )
        val oauth = listOf(McpOAuthMethod("login", "OAuth", type = "oauth"))
        val integrations = buildList {
            add(ServerIntegration(id, name, oauth, connections = connections))
            if (!extended) {
                add(ServerIntegration("anthropic", "Anthropic", oauth))
                add(ServerIntegration("google", "Google", oauth))
                add(ServerIntegration("openai", "OpenAI", oauth))
            }
        }
        return ServerSettingsUiState(
            providers = routes,
            usesIntegrationCatalog = true,
            accountGroups = providerAccountGroups(routes, integrations, listOf(primary, backup)),
            accountScope = ProviderAccountScope(1, 1),
            isLoading = false,
            hasLoadedProviders = true,
        )
    }

    private fun render(
        initial: ServerSettingsUiState,
        liveState: MutableState<ServerSettingsUiState> = mutableStateOf(initial),
        connected: MutableState<Boolean> = mutableStateOf(true),
    ) {
        compose.setContent {
            val query = remember { mutableStateOf("") }
            val state = liveState.value
            OpenCodeTheme(
                darkTheme = true,
                amoledDark = InstrumentationRegistry.getArguments().getString("verifyAmoled") == "true",
            ) {
                ServerProvidersList(
                    onNavigateBack = {},
                    isServerConnected = connected.value,
                    isServerConnecting = false,
                    onConnectServer = {},
                    onRefresh = {},
                    refreshEnabled = true,
                    useCompactSearch = true,
                    query = query.value,
                    onQueryChange = { query.value = it },
                ) {
                    providerAccountItems(
                        state, query.value, connected.value,
                        onAdd = { calls += "add:$it" },
                        onActivate = { calls += "use:${it.id}" },
                        onRename = { calls += "rename:${it.id}" },
                        onRemove = { calls += "delete:${it.id}" },
                        onOpenStatus = { calls += "status:$it" },
                        onAdvancedSources = { calls += "sources" },
                    )
                }
            }
        }
    }

    private fun node(id: Int) = compose.onNodeWithText(context.getString(id))

    private fun description(id: Int, vararg args: String) =
        compose.onNodeWithContentDescription(context.getString(id, *args))

    private fun overflow(account: ServerCredential) = description(R.string.provider_accounts_actions, account.label)

    private fun openAccountMenu(account: ServerCredential) {
        overflow(account).performScrollTo().assertIsDisplayed().performClick()
        // Shared menu semantics can be present before its entrance has finished placing the rows.
        compose.mainClock.advanceTimeBy(350)
    }

    private fun menuNode(id: Int) =
        compose.onNode(hasText(context.getString(id)) and hasAnyAncestor(isPopup()))

    private fun menuItem(id: Int) = menuNode(id).performScrollTo()

    private fun dialogText(value: String, substring: Boolean = false) =
        compose.onNode(hasText(value, substring = substring) and hasAnyAncestor(isDialog()))

    private fun detailsClose() =
        compose.onNode(hasContentDescription(context.getString(R.string.close)) and hasClickAction() and hasAnyAncestor(isDialog()))

    private fun assertDetailsCloseVisible() {
        if (!detailsClose().isDisplayed()) {
            throw AssertionError("Provider details Close must stay visible:\n${compose.onAllNodes(isDialog()).printToString()}")
        }
    }

    private fun closeDetails() {
        assertDetailsCloseVisible()
        detailsClose().performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("captureProvidersUi") != "true") return
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.cacheDir, name).outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }
}
