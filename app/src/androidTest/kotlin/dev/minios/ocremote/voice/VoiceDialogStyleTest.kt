package dev.minios.ocremote.voice

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.ui.components.LocalAmoledTheme
import dev.minios.ocremote.ui.screens.server.*
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Locale

/** Production UI, synthetic state only: no account, key, network or microphone operations. */
class VoiceDialogStyleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var originalConfiguration: Configuration? = null

    // Dialog windows get their Android resources from the Activity, as in MainActivity.
    // Composition-local-only overrides do not localize a new platform dialog window.
    @Suppress("DEPRECATION")
    @Before fun setActivityLocale() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val resources = compose.activity.resources
            originalConfiguration = Configuration(resources.configuration)
            val localized = Configuration(resources.configuration).apply { setLocale(Locale.forLanguageTag("ru")) }
            resources.updateConfiguration(localized, resources.displayMetrics)
        }
    }

    @Suppress("DEPRECATION")
    @After fun restoreActivityLocale() {
        originalConfiguration?.let { previous ->
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                compose.activity.resources.updateConfiguration(previous, compose.activity.resources.displayMetrics)
            }
        }
    }
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val configuration get() = Configuration(context.resources.configuration).apply {
        setLocale(Locale.forLanguageTag("ru"))
    }
    private val russian get() = context.createConfigurationContext(configuration)
    private fun label(id: Int) = russian.getString(id)
    private fun inDialog(text: String, unmerged: Boolean = false) = compose.onNode(
        hasText(text) and hasAnyAncestor(hasTestTag("voiceSettingsDialog")), useUnmergedTree = unmerged)
    private fun capture(name: String) {
        val dialog = compose.onAllNodesWithTag("voiceSettingsDialog")
        val node = if (dialog.fetchSemanticsNodes().isNotEmpty()) dialog[0] else compose.onRoot()
        val bitmap = node.captureToImage().asAndroidBitmap()
        val directory = File(context.cacheDir, "voice-dialog-style").also { it.mkdirs() }
        File(directory, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun layout(node: SemanticsNodeInteraction): TextLayoutResult {
        val values = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(values) }
        return values.single()
    }
    @Composable private fun Frame(mode: Int = 0, scale: Float = 1f, content: @Composable () -> Unit) {
        val config = configuration
        CompositionLocalProvider(LocalContext provides context.createConfigurationContext(config),
            LocalConfiguration provides config,
            LocalDensity provides Density(LocalDensity.current.density, scale),
            LocalAmoledTheme provides (mode == 2)) {
            MaterialTheme(colorScheme = if (mode == 0) lightColorScheme() else darkColorScheme()) {
                Surface(Modifier.fillMaxSize(), color = if (mode == 2) Color.Black else MaterialTheme.colorScheme.background) {
                    content()
                }
            }
        }
    }
    private val selection = VoiceReasoningSelection(source = VoiceReasoningSource.PHONE_SUBSCRIPTION,
        subscriptionAccount = "first", subscriptionModels = mapOf("first" to "model-first", "second" to "model-second"),
        serverProvider = "original-provider", serverModel = "original-server-model")
    private val accountTitle = "account.with.a.long.name@example.invalid · first"
    private fun accountState() = PhoneSubscriptionState(accounts = listOf(
        PhoneSubscriptionAccountLabel("first", accountTitle, true, true),
        PhoneSubscriptionAccountLabel("second", "Второй аккаунт · second", true, true)),
        catalogAccount = "first", models = listOf(PhoneSubscriptionModel("model-first", "GPT-6.1-Sol")))

    @Test fun sourcePickerUsesAppHeadingAndSelectionInLightDarkAndAmoled() {
        val mode = mutableIntStateOf(0)
        val selected = mutableStateOf("chatgpt")
        var changes = 0
        val source = label(R.string.voice_subscription_source)
        val server = label(R.string.voice_reasoning_server)
        compose.setContent { Frame(mode.intValue, 1.3f) { Column(Modifier.padding(16.dp)) {
            VoiceSourceChoice(label(R.string.voice_reasoning_source_label), selected.value,
                listOf("server" to server,
                    "api" to label(R.string.voice_reasoning_phone), "chatgpt" to source), true,
                { selected.value = it; changes++ })
        } } }
        compose.onNodeWithText(source).performClick()
        for (theme in 0..2) {
            compose.runOnIdle { mode.intValue = theme }
            val title = compose.onNodeWithTag("voiceSettingsDialogTitle", useUnmergedTree = true)
            title.assertIsDisplayed()
            assertEquals(16.sp, layout(title).layoutInput.style.fontSize)
            assertFalse(layout(title).hasVisualOverflow)
            inDialog(source).performScrollTo().assertIsSelected()
            compose.onNodeWithTag("voiceSettingsDialogActions").assertIsDisplayed()
            capture("source-${listOf("light", "dark", "amoled")[theme]}.png")
        }
        inDialog(server).performScrollTo().performClick()
        compose.runOnIdle { assertEquals("server", selected.value); assertEquals(1, changes) }
        compose.onNodeWithTag("voiceSettingsDialog").assertDoesNotExist()
    }

    @Test fun accountRowsAlignWithAddActionAndKeepAccountAndModelIdentities() {
        val current = mutableStateOf(selection)
        var changes = 0
        var signIns = 0
        compose.setContent { Frame { Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
            VoiceSubscriptionSetup(current.value, accountState(), true,
                { current.value = it; changes++ }, { signIns++ }, {}, {}, {}, {})
        } } }
        compose.onNodeWithText(accountTitle).performScrollTo().performClick()
        inDialog(accountTitle).assertIsSelected()
        val account = inDialog(accountTitle, unmerged = true)
        val add = inDialog(label(R.string.voice_subscription_add_account), unmerged = true)
        account.performScrollTo().assertIsDisplayed()
        val left = account.getUnclippedBoundsInRoot().left
        add.performScrollTo().assertIsDisplayed()
        assertEquals(left, add.getUnclippedBoundsInRoot().left)
        assertFalse(layout(account).hasVisualOverflow)
        assertFalse(layout(add).hasVisualOverflow)
        capture("accounts-light.png")
        inDialog("Второй аккаунт · second").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("second", current.value.subscriptionAccount)
            assertEquals("model-second", current.value.subscriptionModel)
            assertEquals(selection.serverModel, current.value.serverModel)
            assertEquals(1, changes); assertEquals(0, signIns)
        }
    }

    @Test fun refreshUsageAndLogoutHaveTheSameTextEdgeAtLargeRussianFont() {
        compose.setContent { Frame(1, 1.3f) { Column(Modifier.widthIn(max = 320.dp).padding(16.dp)
            .verticalScroll(rememberScrollState())) {
            VoiceSubscriptionSetup(selection, accountState(), true, {}, {}, {}, {}, {}, {})
        } } }
        val texts = listOf(R.string.voice_reasoning_refresh, R.string.voice_subscription_manage_usage,
            R.string.voice_subscription_sign_out)
        val lefts = texts.map { id ->
            val node = compose.onNodeWithText(label(id), useUnmergedTree = true)
            node.performScrollTo().assertIsDisplayed()
            assertFalse(layout(node).hasVisualOverflow)
            node.getUnclippedBoundsInRoot().left
        }
        assertEquals(1, lefts.distinct().size)
        capture("actions-dark.png")
    }

    @Test fun voiceModelPickerKeepsRejectedModelsDisabledAndReturnsExactAvailableId() {
        var selected: String? = null
        val state = VoiceUiState(loaded = true, selected = "gpt-live-1", models = listOf(
            VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true),
            VoiceModel("gpt-realtime-2.1", "openai", listOf("webrtc"), true)),
            modelCallStatus = mapOf("gpt-live-1" to VoiceModelCallStatus.ACCESS_DENIED))
        compose.setContent { Frame(1) { Column(Modifier.padding(16.dp)) { VoiceModelPicker(state, { selected = it }) } } }
        compose.onNodeWithText("gpt-live-1").performClick()
        inDialog("gpt-live-1").assertIsSelected().assertIsNotEnabled()
        // The picker starts with primary routes; other catalog entries are an explicit choice.
        inDialog(label(R.string.voice_model_other_candidates)).performScrollTo().performClick()
        inDialog("gpt-live-1").assertIsSelected().assertIsNotEnabled()
        inDialog("gpt-realtime-2.1").performScrollTo().assertIsEnabled()
        capture("models-dark.png")
        inDialog("gpt-realtime-2.1").performClick()
        compose.runOnIdle { assertEquals("gpt-realtime-2.1", selected) }
    }

    @Test fun proxyFormUsesAppShellAndPinnedActionsWithoutChangingSavedConfigOnCancel() {
        var saves = 0
        compose.setContent { Frame { Column(Modifier.padding(16.dp)) {
            VoiceProxySettings(VoiceProxyStatus(loaded = true), true,
                { VoiceProxyConfiguration(true, "http://test:fixture@proxy.invalid:3128") }, { saves++; true })
        } } }
        compose.onNodeWithText(label(R.string.voice_proxy_system)).performClick()
        compose.waitUntil { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 2 }
        val title = compose.onNodeWithTag("voiceSettingsDialogTitle", useUnmergedTree = true)
        assertEquals(16.sp, layout(title).layoutInput.style.fontSize)
        compose.onNodeWithText(label(R.string.server_save)).assertIsDisplayed().assertIsEnabled()
        capture("proxy-light.png")
        inDialog(label(R.string.cancel)).performClick()
        compose.onNodeWithTag("voiceSettingsDialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, saves) }
    }

    @Test fun logoutConfirmationStaysScopedAndDoesNotActWhenDismissed() {
        var signOuts = 0
        compose.setContent { Frame { Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
            VoiceSubscriptionSetup(selection, accountState(), true, {}, {}, {}, { signOuts++ }, {}, {})
        } } }
        compose.onNodeWithText(label(R.string.voice_subscription_sign_out)).performScrollTo().performClick()
        compose.onNodeWithTag("voiceSettingsDialogTitle").assertIsDisplayed()
        inDialog(label(R.string.voice_subscription_sign_out_confirm)).assertExists()
        capture("logout-light.png")
        inDialog(label(R.string.cancel)).performClick()
        compose.runOnIdle { assertEquals(0, signOuts) }
    }

    @Test fun longPickerKeepsFooterVisibleAndScrollsToAnOffscreenChoice() {
        var chosen = -1
        compose.setContent { Frame(1, 1.3f) {
            VoiceChoiceDialog("Выберите текстовую модель", {}) {
                items(40) { i ->
                    VoiceChoiceRow("Модель $i с длинным описанием", selected = i == 0, enabled = true) { chosen = i }
                }
            }
        } }
        compose.onNodeWithTag("voiceSettingsDialogActions").assertIsDisplayed()
        compose.onNodeWithTag("voiceSettingsChoices").performScrollToIndex(39)
        inDialog("Модель 39 с длинным описанием").assertIsDisplayed().performClick()
        compose.onNodeWithTag("voiceSettingsDialogTitle").assertIsDisplayed()
        compose.onNodeWithTag("voiceSettingsDialogActions").assertIsDisplayed()
        compose.runOnIdle { assertEquals(39, chosen) }
        capture("long-list-dark.png")
    }
}
