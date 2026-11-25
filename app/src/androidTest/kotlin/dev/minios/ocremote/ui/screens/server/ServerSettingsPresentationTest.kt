package dev.minios.ocremote.ui.screens.server

import android.content.ClipboardManager
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.ClientMcpState
import dev.minios.ocremote.domain.model.ConsoleOrganization
import dev.minios.ocremote.domain.model.ServerPlugin
import dev.minios.ocremote.domain.model.ServerShellOption
import dev.minios.ocremote.domain.model.ServerShellSettings
import dev.minios.ocremote.domain.model.ServerSkill
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Locale

class ServerSettingsPresentationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val ru = Locale.forLanguageTag("ru-RU")
    private val context get() = compose.activity.createConfigurationContext(
        Configuration(compose.activity.resources.configuration).apply { setLocale(ru) },
    )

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
        node(R.string.mcp_resources_title).performClick()
        description(R.string.provider_accounts_actions, "Документация").performClick()
        node(R.string.server_mcp_disconnect).performClick()
        description(R.string.websearch_search).performTextReplacement("fixture_github")
        text("Документация").assertDoesNotExist()
        description(R.string.provider_accounts_actions, "GitHub").performClick()
        node(R.string.local_runtime_error_details).performClick()
        text("fixture_int_204").assertIsDisplayed()
        description(R.string.close).performClick()
        description(R.string.provider_accounts_actions, "GitHub").performClick()
        node(R.string.mcp_runtime_remove).performClick()
        compose.runOnIdle { online.value = false }
        compose.onAllNodesWithText(label(R.string.mcp_runtime_remove)).filter(hasClickAction()).onFirst().assertIsNotEnabled()
        node(R.string.cancel).performClick()
        node(R.string.server_mcp_authenticate).assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(listOf("auth:mcp_fixture_github", "resources", "disconnect:mcp_fixture_docs",
                "prepare:mcp_fixture_github", "cancel"), calls)
            online.value = true
        }
        description(R.string.provider_accounts_actions, "GitHub").performClick()
        node(R.string.mcp_runtime_remove).performClick()
        compose.onAllNodesWithText(label(R.string.mcp_runtime_remove)).filter(hasClickAction()).onFirst().performClick()
        compose.runOnIdle { assertEquals("remove:mcp_fixture_github", calls.last()) }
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
        text("Zsh").performClick()
        text("/opt/shells/zsh").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(working = true) }
        node(R.string.server_save).assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(working = false) }
        node(R.string.server_save).performClick()
        text("Команда").performClick()
        node(R.string.cancel).performClick()
        node(R.string.server_shell_default).performClick()
        node(R.string.server_save).performClick()
        text("Команда").performClick()
        node(R.string.server_save).performClick()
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
            ServerExtensionsDialog(state.value, online.value, {}, {},
                { newDirectory -> state.value = state.value.copy(directory = newDirectory) },
                { catalog -> state.value = state.value.copy(catalog = catalog) },
                { skill -> state.value = state.value.copy(selectedSkill = skill) }, {},
                { calls += "check" }, { calls += "update:${it.source.target}" })
        }
        assertEquals("Навыки и плагины", label(R.string.extensions_title))
        text(review.sourcePath).assertDoesNotExist()
        capture("skills-plugins")
        description(R.string.websearch_search).performTextReplacement("review/SKILL")
        text(review.name).assertIsDisplayed()
        text("Заметки к релизу").assertDoesNotExist()
        text(review.name).performClick()
        text(review.content).assertIsDisplayed()
        text(review.sourcePath).assertDoesNotExist()
        node(R.string.local_runtime_error_details).performClick()
        text(review.sourcePath).assertIsDisplayed()
        description(R.string.back).performClick()
        node(R.string.plugins_title).performClick()
        text("opencode-status").assertIsDisplayed()
        text("Не удалось загрузить плагин.").assertIsDisplayed()
        text(plugin.id!!).assertDoesNotExist()
        capture("plugins")
        description(R.string.provider_accounts_details, "opencode-status").performClick()
        text(plugin.id, substring = true).assertIsDisplayed()
        description(R.string.more_options).performClick()
        node(R.string.about_check_updates).performClick()
        node(R.string.plugins_update).performClick()
        compose.runOnIdle { online.value = false }
        node(R.string.plugins_update).assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf("check", "update:npm:opencode-status"), calls) }
    }

    private fun render(content: @Composable () -> Unit) {
        compose.setContent {
            val host = LocalContext.current
            val config = LocalConfiguration.current
            val translated = remember(host, config) { host.createConfigurationContext(Configuration(config).apply { setLocale(ru) }) }
            CompositionLocalProvider(
                LocalContext provides translated,
                LocalConfiguration provides translated.resources.configuration,
            ) {
                val amoled = InstrumentationRegistry.getArguments().getString("verifyAmoled") == "true"
                OpenCodeTheme(darkTheme = amoled, amoledDark = amoled) {
                    Surface(Modifier.fillMaxSize()) { content() }
                }
            }
        }
    }

    private fun label(id: Int, vararg args: String) = context.getString(id, *args)
    private fun node(id: Int) = text(label(id))
    private fun text(value: String, substring: Boolean = false) = compose.onNodeWithText(value, substring)
    private fun description(id: Int, vararg args: String) = compose.onNodeWithContentDescription(label(id, *args))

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
