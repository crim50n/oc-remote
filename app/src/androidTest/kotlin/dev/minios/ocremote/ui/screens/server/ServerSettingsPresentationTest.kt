package dev.minios.ocremote.ui.screens.server

import android.content.ClipboardManager
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.ClientMcpState
import dev.minios.ocremote.domain.model.ConsoleOrganization
import dev.minios.ocremote.domain.model.ServerPlugin
import dev.minios.ocremote.domain.model.ServerShellOption
import dev.minios.ocremote.domain.model.ServerShellSettings
import dev.minios.ocremote.domain.model.ServerSkill
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.testing.RussianFixtureActivity
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.LocalSettingsTabNavigation
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class ServerSettingsPresentationTest {
    @get:Rule val compose = createAndroidComposeRule<RussianFixtureActivity>()

    @Test fun modelsKeepVisibilityDefaultAndSearchByHiddenIdentifiers() {
        val state = mutableStateOf(ServerSettingsUiState(
            isLoading = false, hasLoadedProviders = true, selectedModel = "openai/fixture-gpt-main",
            selectedSmallModel = "google/fixture-flash",
            groups = listOf(
                ModelGroup("openai", "OpenAI", listOf(
                    ModelToggle("fixture-gpt-main", "GPT‑5.2", true),
                    ModelToggle("fixture-gpt-mini", "GPT‑5 mini", false),
                    ModelToggle("fixture-gpt-code", "GPT‑5.2 Codex", true),
                )),
                ModelGroup("anthropic", "Anthropic", listOf(
                    ModelToggle("fixture-sonnet", "Claude Sonnet 4.6", true),
                    ModelToggle("fixture-haiku", "Claude Haiku 4.5", false),
                )),
                ModelGroup("google", "Google", listOf(
                    ModelToggle("fixture-flash", "Gemini 3 Flash", true),
                    ModelToggle("fixture-pro", "Gemini 3 Pro", true),
                )),
            ),
        ))
        val online = mutableStateOf(true)
        val calls = mutableListOf<Triple<String, String, Boolean>>()
        render {
            ModelFilterContent(state.value, online.value, false, {}, {}, {}) { provider, model, visible ->
                calls += Triple(provider, model, visible)
                state.value = state.value.copy(groups = state.value.groups.map { group ->
                    if (group.providerId == provider) group.copy(models = group.models.map {
                        if (it.modelId == model) it.copy(visible = visible) else it
                    }) else group
                })
            }
        }
        assertEquals("Модели", label(R.string.server_settings_models))
        node(R.string.server_settings_defaults).assertIsDisplayed()
        node(R.string.server_settings_small_model).assertIsDisplayed()
        text("fixture-gpt-mini", substring = true).assertDoesNotExist()
        text("GPT‑5 mini").assertIsOff()
        capture("models")
        description(R.string.provider_accounts_details, "OpenAI").assertDoesNotExist()
        description(R.string.server_settings_copy_model_name, "GPT‑5 mini").assertIsDisplayed().performClick()
        compose.runOnIdle {
            val clipboard = requireNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
            assertEquals("GPT‑5 mini", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertEquals(emptyList<Triple<String, String, Boolean>>(), calls)
        }
        text("GPT‑5 mini").assertIsOff()
        description(R.string.server_settings_search_placeholder).performTextReplacement("fixture-gpt-mini")
        text("GPT‑5 mini").assertIsDisplayed()
        text("GPT‑5.2").assertDoesNotExist()
        compose.runOnIdle { online.value = false }
        text("GPT‑5 mini").performClick().assertIsOn()
        compose.runOnIdle { assertEquals(listOf(Triple("openai", "fixture-gpt-mini", true)), calls) }
    }

    @Test fun partialCatalogueFailureKeepsModelsSearchAndRetryUsable() {
        val error = "Fixture account request failed"
        val groups = listOf(ModelGroup("openai", "OpenAI", listOf(ModelToggle("fixture", "Fixture model", true))))
        val state = mutableStateOf(ServerSettingsUiState(isLoading = true, groups = groups))
        var retries = 0
        render {
            ModelFilterContent(state.value, true, false, {}, {}, { retries++ }) { _, _, _ -> }
        }
        text("Fixture model").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(isLoading = false, hasLoadedProviders = true, error = error) }
        text(error).assertIsDisplayed()
        text("Fixture model").assertIsDisplayed()
        node(R.string.retry).assertIsEnabled().performClick()
        description(R.string.server_settings_search_placeholder).performTextReplacement("unmatched")
        node(R.string.websearch_results_empty).assertIsDisplayed()
        text(error).assertIsDisplayed()
        text("Fixture model").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, retries)
            state.value = state.value.copy(groups = emptyList())
        }
        node(R.string.websearch_results_empty).assertDoesNotExist()
        text(error).assertIsDisplayed()
        node(R.string.retry).assertIsEnabled()
    }

    @Test fun mcpKeepsAuthErrorsAndConfirmedRemovalWithOfflineGuard() {
        val state = mutableStateOf(ServerMcpUiState(isLoading = false, v2 = true, servers = listOf(
            McpServerItem("mcp_fixture_docs", "connected", title = "Документация"),
            McpServerItem("mcp_fixture_github", "needs_auth", title = "GitHub", integrationId = "fixture_int_204"),
            McpServerItem("mcp_fixture_tracker", "failed", "Сервис временно недоступен.", "Трекер задач"),
            McpServerItem("mcp_fixture_files", "disabled", title = "Файлы проекта"),
        )))
        val online = mutableStateOf(true)
        val calls = mutableListOf<String>()
        render {
            McpSettingsContent(
                state.value, ClientMcpState(), true, online.value, false,
                onBack = {}, onReconnect = {}, onRefresh = { calls += "refresh" },
                onDirectory = { state.value = state.value.copy(directory = it); calls += "scope:$it" },
                onAdd = { calls += "add" }, onResources = { calls += "resources" },
                onConnect = { calls += "connect:$it" }, onDisconnect = { calls += "disconnect:$it" },
                onAuthenticate = { calls += "auth:$it" }, onPrepareRemoval = { calls += "prepare:$it"; true },
                onCancelRemoval = { calls += "cancel" }, onRemove = { calls += "remove:$it" },
                onEnableBridge = { calls += "bridge" }, onDisableBridge = {},
            )
        }
        assertEquals("Серверы MCP", label(R.string.server_mcp_title))
        node(R.string.server_mcp_status_needs_auth).assertIsDisplayed()
        text("Сервис временно недоступен.").assertIsDisplayed()
        text("mcp_fixture", substring = true).assertDoesNotExist()
        capture("mcp")
        node(R.string.server_mcp_authenticate).performClick()
        description(R.string.more_options).performClick()
        menuItem(R.string.mcp_resources_title).performClick()
        description(R.string.provider_accounts_actions, "Документация").performClick()
        menuItem(R.string.server_mcp_disconnect).performClick()
        val search = description(R.string.websearch_search)
        search.performTextReplacement("fixture_github")
        text("Документация").assertDoesNotExist()
        search.performImeAction()
        description(R.string.provider_accounts_actions, "GitHub").performClick()
        menuItem(R.string.local_runtime_error_details).performClick()
        compose.onNode(hasText("fixture_int_204") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        val closeDetails = hasContentDescription(label(R.string.close)) and hasAnyAncestor(isDialog())
        compose.onNode(closeDetails).performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(closeDetails).fetchSemanticsNodes().isEmpty() }
        description(R.string.provider_accounts_actions, "GitHub").performClick()
        menuItem(R.string.mcp_runtime_remove).performClick()
        compose.runOnIdle { online.value = false }
        dialogButton(R.string.mcp_runtime_remove).assertIsNotEnabled()
        dialogButton(R.string.cancel).performClick()
        node(R.string.server_mcp_authenticate).assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(listOf("auth:mcp_fixture_github", "resources", "disconnect:mcp_fixture_docs",
                "prepare:mcp_fixture_github", "cancel"), calls)
            online.value = true
        }
        description(R.string.provider_accounts_actions, "GitHub").performClick()
        menuItem(R.string.mcp_runtime_remove).performClick()
        dialogButton(R.string.mcp_runtime_remove).performClick()
        compose.runOnIdle { assertEquals("remove:mcp_fixture_github", calls.last()) }
    }

    @Test fun mcpConnectionAndCommandUseDifferentStatusesForTheSameEntry() {
        val name = "Fixture MCP"
        val state = mutableStateOf(ServerMcpUiState(
            servers = listOf(McpServerItem(name, "disabled")),
            isLoading = false,
        ))
        val connected = mutableStateOf(true)
        val connecting = mutableStateOf(false)
        render {
            McpSettingsContent(
                state.value, ClientMcpState(), false, connected.value, connecting.value,
                onBack = {}, onReconnect = {}, onRefresh = {}, onDirectory = {}, onAdd = null, onResources = {},
                onConnect = {}, onDisconnect = {}, onAuthenticate = {}, onPrepareRemoval = { false },
                onCancelRemoval = {}, onRemove = {}, onEnableBridge = {}, onDisableBridge = {},
            )
        }
        val command = text(label(R.string.mcp_command_running, name))
        node(R.string.server_mcp_status_disabled).assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.copy(loadingName = name, connectingName = name)
        }
        compose.onAllNodesWithText(label(R.string.home_connecting)).assertCountEquals(1)
        command.assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(connectingName = null) }
        command.assertIsDisplayed()
        node(R.string.home_connecting).assertDoesNotExist()
        compose.runOnIdle {
            state.value = state.value.copy(loadingName = null, servers = listOf(McpServerItem(name, "pending")))
        }
        command.assertDoesNotExist()
        compose.onAllNodesWithText(label(R.string.home_connecting)).assertCountEquals(1)
        compose.runOnIdle { connected.value = false; connecting.value = true }
        compose.onAllNodesWithText(label(R.string.home_connecting)).assertCountEquals(1) // Global banner only.
        command.assertDoesNotExist()
    }

    @Test fun chatMcpScopeIsReadOnlyAndKeepsBackInDesktopTabs() {
        val directory = "/projects/current-checkout"
        var backs = 0
        render {
            CompositionLocalProvider(LocalSettingsTabNavigation provides true) {
                McpSettingsContent(
                    state = ServerMcpUiState(
                        isLoading = false,
                        directory = directory,
                        v2 = true,
                        servers = listOf(McpServerItem("docs", "connected"), McpServerItem("android-bridge", "connected")),
                    ),
                    clientBridge = ClientMcpState(enabled = true, name = "android-bridge", directory = "/other"),
                    additionalApiFeatures = true,
                    connected = true,
                    connecting = false,
                    onBack = { backs++ },
                    onReconnect = {},
                    onRefresh = {},
                    onDirectory = null,
                    onAdd = null,
                    onResources = {},
                    onConnect = {},
                    onDisconnect = {},
                    onAuthenticate = {},
                    onPrepareRemoval = { false },
                    onCancelRemoval = {},
                    onRemove = {},
                    onEnableBridge = {},
                    onDisableBridge = {},
                )
            }
        }
        text("current-checkout").performClick()
        text(directory).assertIsDisplayed()
        node(R.string.websearch_directory).assertDoesNotExist()
        node(R.string.client_mcp_title).assertDoesNotExist()
        text("android-bridge").assertDoesNotExist()
        text("docs").assertIsDisplayed()
        description(R.string.back).performClick()
        compose.runOnIdle { assertEquals(1, backs) }
    }

    @Test fun environmentKeepsCurrentShellAndRequiresGuardedConfirmation() {
        val personal = ConsoleOrganization("acct_fixture_1", "demo@example.invalid", "", "org_fixture_1", "Личная", true)
        val working = ConsoleOrganization("acct_fixture_2", "demo@example.invalid", "", "org_fixture_2", "Команда", false)
        val state = mutableStateOf(ServerEnvironmentUiState(v2 = false, organizations = listOf(personal, working),
            shells = ServerShellSettings(listOf(
                ServerShellOption("/usr/bin/bash", "Bash", true),
                ServerShellOption("/opt/shells/zsh", "Zsh", true),
                ServerShellOption("/usr/bin/fish", "Fish", false),
            ), "/usr/bin/bash")))
        val calls = mutableListOf<String>()
        render {
            ServerEnvironmentDialog(state.value, true, {}, { calls += "refresh" },
                { calls += "shell:$it" }, { calls += "org:${it.orgId}" })
        }
        assertEquals("Окружение сервера", label(R.string.server_environment_title))
        text("Bash").assertIsSelected()
        text("Личная").assertIsSelected()
        text("Fish").assertIsNotEnabled()
        text("/opt/shells/zsh", substring = true).assertDoesNotExist()
        capture("environment")
        text("Zsh").performScrollTo().performClick()
        text("/opt/shells/zsh").performScrollTo().assertIsDisplayed()
        val save = dialogButton(R.string.server_save)
        compose.runOnIdle { state.value = state.value.copy(working = true) }
        save.assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(working = false) }
        save.performClick()
        text("Команда").performScrollTo().performClick()
        dialogButton(R.string.cancel).assertIsDisplayed().performClick()
        node(R.string.server_shell_default).performScrollTo().performClick()
        save.performClick()
        text("Команда").performScrollTo().performClick()
        save.performClick()
        compose.runOnIdle { assertEquals(listOf("shell:/opt/shells/zsh", "shell:null", "org:org_fixture_2"), calls) }
    }

    @Test fun extensionsSearchDetailsAndPluginUpdatesStayScoped() {
        val review = ServerSkill("Проверка изменений", "Проверьте diff и перечислите риски.",
            "skill_fixture_review", "Проверка кода перед слиянием.", "/workspace/fixture/.opencode/skills/review/SKILL.md")
        val plugin = ServerPlugin("plugin_fixture_status", ServerPlugin.Source("package", "npm:opencode-status",
            "1.4.0", "/workspace/fixture/plugins/status", outdated = true), ServerPlugin.Features(server = true),
            ServerPlugin.State("active"))
        val state = mutableStateOf(ServerExtensionsUiState(v2 = true, loaded = true,
            skills = listOf(review,
                ServerSkill("Заметки к релизу", "fixture", description = "Соберите заметки из истории изменений."),
                ServerSkill("Документация", "fixture", description = "Сверьте примеры с текущим API."),
            ),
            plugins = listOf(plugin, ServerPlugin("plugin_fixture_docs",
                ServerPlugin.Source("package", "npm:opencode-docs", "2.1.3"), ServerPlugin.Features(gui = true),
                ServerPlugin.State("failed", "Не удалось загрузить плагин.")),
            )))
        val online = mutableStateOf(true)
        val calls = mutableListOf<String>()
        render {
            ServerExtensionsPage(
                state.value, online.value, connecting = false, onConnect = {},
                onBack = { calls += "navigateBack" }, showTopBar = true,
                actions = ServerExtensionsActions(
                    onRefresh = {},
                    onDirectory = { state.value = state.value.copy(directory = it) },
                    onCatalog = { state.value = state.value.copy(catalog = it) },
                    onSelect = { state.value = state.value.copy(selectedSkill = it) },
                    onActivate = { calls += "activate" },
                    onCheckUpdates = { calls += "check" },
                    onUpdate = { calls += "update:${it.source.target}" },
                ),
            )
        }
        assertEquals("Навыки и плагины", label(R.string.extensions_title))
        node(R.string.extensions_title).assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        description(R.string.close).assertDoesNotExist()
        text(review.sourcePath).assertDoesNotExist()
        capture("skills-plugins")
        val search = description(R.string.websearch_search)
        search.performTextReplacement("review/SKILL")
        text(review.name).assertIsDisplayed()
        text("Заметки к релизу").assertDoesNotExist()
        search.performImeAction()
        text(review.name).performClick()
        text(review.content).assertIsDisplayed()
        text(review.sourcePath).assertDoesNotExist()
        node(R.string.skills_activate).assertDoesNotExist()
        description(R.string.close).assertDoesNotExist()
        node(R.string.local_runtime_error_details).performClick()
        text(review.sourcePath).assertIsDisplayed()
        description(R.string.back).performClick()
        search.assertTextContains("review/SKILL")
        text("Заметки к релизу").assertDoesNotExist()
        node(R.string.plugins_title).performClick()
        text("opencode-status").assertIsDisplayed()
        text("Не удалось загрузить плагин.").assertIsDisplayed()
        text(plugin.id!!).assertDoesNotExist()
        capture("plugins")
        description(R.string.provider_accounts_details, "opencode-status").performClick()
        text(plugin.id, substring = true).assertIsDisplayed()
        description(R.string.more_options).performClick()
        menuItem(R.string.about_check_updates).performClick()
        node(R.string.plugins_update).performClick()
        compose.runOnIdle { online.value = false }
        node(R.string.plugins_update).assertIsNotEnabled()
        node(R.string.skills_title).performClick()
        search.assertTextContains("review/SKILL")
        description(R.string.back).performClick()
        compose.runOnIdle { assertEquals(listOf("check", "update:npm:opencode-status", "navigateBack"), calls) }
    }

    @Test fun hostedExtensionsUseBackOnlyForSkillDetailAndKeepV1OfflineConnect() {
        val skill = ServerSkill("Offline fixture skill", "Fixture skill instructions.")
        val state = mutableStateOf(ServerExtensionsUiState(loaded = true, skills = listOf(skill)))
        var hostBack = 0
        var connects = 0
        render {
            BackHandler { hostBack++ }
            CompositionLocalProvider(LocalSettingsTabNavigation provides true) {
                ServerExtensionsPage(
                    state.value, connected = false, connecting = false, onConnect = { connects++ },
                    onBack = { error("The hosted list must not render page Back") }, showTopBar = false,
                    actions = ServerExtensionsActions(
                        onRefresh = { error("Offline refresh must be disabled") },
                        onDirectory = {},
                        onCatalog = { error("V1 must not expose catalog switching") },
                        onSelect = { state.value = state.value.copy(selectedSkill = it) },
                        onActivate = { error("The server catalog does not activate skills") },
                        onCheckUpdates = {},
                        onUpdate = {},
                    ),
                )
            }
        }
        description(R.string.back).assertDoesNotExist()
        description(R.string.close).assertDoesNotExist()
        node(R.string.skills_title).assertDoesNotExist()
        node(R.string.plugins_title).assertDoesNotExist()
        description(R.string.usage_refresh).assertIsNotEnabled()
        node(R.string.connect).assertIsDisplayed().performClick()
        text(skill.name).performClick()
        text(skill.content).assertIsDisplayed()
        compose.onAllNodesWithContentDescription(label(R.string.back)).assertCountEquals(1)
        compose.onAllNodesWithContentDescription(label(R.string.usage_refresh)).assertCountEquals(1)
        description(R.string.close).assertDoesNotExist()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        text(skill.content).assertDoesNotExist()
        description(R.string.back).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, hostBack)
            compose.activity.onBackPressedDispatcher.onBackPressed()
            assertEquals(1, hostBack)
            assertEquals(1, connects)
        }
    }

    @Test fun contextualExtensionsPinPhoneCloseAndGuardBackDuringActivation() {
        contextualExtensions(desktop = false)
    }

    @Test fun contextualExtensionsKeepOneDesktopHeaderClose() {
        contextualExtensions(desktop = true)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun shortPhoneExtensionsCanSearchAndReachResultsWithoutLosingFocusOrFooter() {
        val height = mutableStateOf(280.dp)
        var refreshes = 0
        var selected: ServerSkill? = null
        val state = ServerExtensionsUiState(
            visible = true, v2 = true, loaded = true, directory = "/project",
            session = Session("session-fixture", directory = "/project", time = Session.Time(1L, 1L)),
            skills = listOf(ServerSkill("Unrelated fixture", "Does not match")) +
                List(20) { ServerSkill("Target skill $it", "Searchable result") },
        )
        render {
            CompositionLocalProvider(LocalSettingsDesktopLayout provides false) {
                // Only the synthetic keyboard-resized height, not this device's IME, sets the viewport.
                InterceptPlatformTextInput(interceptor = { _, _ -> awaitCancellation() }) {
                    ServerExtensionsOverlay(
                        state, connected = true,
                        actions = ServerExtensionsActions(
                            onRefresh = { refreshes++ },
                            onDirectory = {},
                            onCatalog = {},
                            onSelect = { selected = it },
                            onActivate = {},
                            onCheckUpdates = {},
                            onUpdate = {},
                        ),
                        onClose = {},
                        modifier = Modifier.heightIn(max = height.value),
                    )
                }
            }
        }
        val list = compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
        val search = compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))
        list.performScrollToNode(hasSetTextAction())
        search.performSemanticsAction(SemanticsActions.RequestFocus)
        search.assertIsFocused().performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("Target skill")) }

        // About 200 dp above the keyboard minus the dialog's ordinary outer margin.
        compose.runOnIdle { height.value = 168.dp }
        val close = description(R.string.close).assertIsDisplayed()
        val refresh = description(R.string.usage_refresh).assertIsDisplayed().assertIsEnabled()
        val footer = listOf(close, refresh).map { it.getUnclippedBoundsInRoot() }
        list.performScrollToNode(hasText("Target skill 19"))
        text("Target skill 19").assertIsDisplayed().performClick()
        assertEquals(footer, listOf(close, refresh).map { it.assertIsDisplayed().getUnclippedBoundsInRoot() })
        refresh.performClick()
        compose.runOnIdle {
            assertEquals("Target skill 19", selected?.name)
            assertEquals(1, refreshes)
        }

        list.performScrollToIndex(1)
        search.assertIsDisplayed().assertIsFocused().assertTextContains("Target skill")
    }

    private fun contextualExtensions(desktop: Boolean) {
        val skill = ServerSkill("Context fixture skill", "Instructions for the contextual fixture.", id = "fixture")
        val state = mutableStateOf(ServerExtensionsUiState(
            visible = true, v2 = true, loaded = true,
            session = Session("session-fixture", directory = "/project", time = Session.Time(1L, 1L)),
            directory = "/project",
            skills = listOf(skill) + List(30) { ServerSkill("Skill $it", "Fixture") },
        ))
        var activations = 0
        var refreshes = 0
        var returnsToList = 0
        render {
            CompositionLocalProvider(LocalSettingsDesktopLayout provides desktop) {
                if (state.value.visible) ServerExtensionsOverlay(
                    state.value, connected = true,
                    actions = ServerExtensionsActions(
                        onRefresh = { refreshes++ },
                        onDirectory = { error("Chat cannot change the session's directory") },
                        onCatalog = {},
                        onSelect = { selected ->
                            if (selected == null) returnsToList++
                            state.value = state.value.copy(selectedSkill = selected)
                        },
                        onActivate = { activations++; state.value = state.value.copy(working = true) },
                        onCheckUpdates = {},
                        onUpdate = {},
                    ),
                    onClose = { state.value = state.value.copy(visible = false) },
                )
            }
        }
        val close = description(R.string.close).assertIsDisplayed()
        val refresh = description(R.string.usage_refresh).assertIsDisplayed().assertIsEnabled()
        compose.onAllNodesWithContentDescription(label(R.string.close)).assertCountEquals(1)
        compose.onAllNodesWithContentDescription(label(R.string.usage_refresh)).assertCountEquals(1)
        val list = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
        val closeBounds = close.getUnclippedBoundsInRoot()
        val refreshBounds = refresh.getUnclippedBoundsInRoot()
        val listBounds = list.getUnclippedBoundsInRoot()
        assertTrue(if (desktop) closeBounds.bottom <= listBounds.top else closeBounds.top >= listBounds.bottom)
        assertTrue(if (desktop) refreshBounds.bottom <= listBounds.top else refreshBounds.top >= listBounds.bottom)
        list.performScrollToIndex(30)
        assertEquals(closeBounds, close.assertIsDisplayed().getUnclippedBoundsInRoot())
        assertEquals(refreshBounds, refresh.assertIsDisplayed().getUnclippedBoundsInRoot())
        refresh.performClick()
        list.performScrollToNode(hasText(skill.name))
        text(skill.name).performClick()
        val back = description(R.string.back).assertIsEnabled()
        node(R.string.skills_activate).performClick()
        refresh.assertIsNotEnabled()
        back.assertIsNotEnabled()
        pressBack()
        text(skill.content).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, activations)
            assertEquals(1, refreshes)
            assertEquals(0, returnsToList)
            state.value = state.value.copy(working = false)
        }
        // runOnIdle changes the fixture, but the dialog can still have its old guarded callback.
        back.assertIsEnabled()
        pressBack()
        compose.onNode(hasText(skill.name) and hasClickAction()).assertIsDisplayed()
        text(skill.content).assertDoesNotExist()
        back.assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, returnsToList) }
        text(skill.name).performClick()
        back.assertIsEnabled().performClick()
        text(skill.content).assertDoesNotExist()
        compose.runOnIdle { assertEquals(2, returnsToList) }
        close.performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    private fun render(content: @Composable () -> Unit) {
        compose.setContent {
            val amoled = InstrumentationRegistry.getArguments().getString("verifyAmoled") == "true"
            OpenCodeTheme(darkTheme = amoled, amoledDark = amoled) {
                Surface(Modifier.fillMaxSize()) { content() }
            }
        }
    }

    private fun label(id: Int, vararg args: String) = compose.activity.getString(id, *args)
    private fun node(id: Int) = text(label(id))
    private fun text(value: String, substring: Boolean = false) = compose.onNodeWithText(value, substring)
    private fun description(id: Int, vararg args: String) = compose.onNodeWithContentDescription(label(id, *args))
    private fun menuItem(id: Int) =
        compose.onNode(hasText(label(id)) and hasAnyAncestor(isPopup())).performScrollTo()
    private fun dialogButton(id: Int) =
        compose.onNode(hasText(label(id)) and hasClickAction() and hasAnyAncestor(isDialog()))

    private fun capture(destination: String) {
        if (InstrumentationRegistry.getArguments().getString("captureServerSettings") != "true") return
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val file = File(instrumentation.targetContext.cacheDir, "server-settings-ru-$destination.png")
            file.outputStream().use { check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            screenshot.recycle()
        }
    }
}
