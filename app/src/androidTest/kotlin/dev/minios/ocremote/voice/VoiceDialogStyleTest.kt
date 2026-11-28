package dev.minios.ocremote.voice

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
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
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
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
    @Test fun liveModelPickerUsesAppHeadingAndSelectionInLightDarkAndAmoled() {
        val mode = mutableIntStateOf(0)
        val initial = "gpt-live-1"
        val alternative = "gpt-live-1.1"
        val state = VoiceUiState(loaded = true, selected = initial, models = listOf(
            VoiceModel(initial, "openai", listOf("webrtc"), true),
            VoiceModel(alternative, "openai", listOf("webrtc"), true)),
            credentialSource = VoiceCredentialSource.PHONE_OPENAI_KEY, credentialReady = true)
        val chosen = mutableListOf<String>()
        compose.setContent { Frame(mode.intValue, 1.3f) {
            VoiceSetupSurface(state, VoiceSetupState(preferencesLoaded = true),
                VoicePhoneAccessState(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true),
                onClose = {}, onModel = { chosen.add(it) }, onRefresh = {},
                onKey = { it.fill('\u0000') }, onDeleteKey = {}, onDone = {})
        } }
        compose.onNodeWithText(initial).performScrollTo().performClick()
        for (theme in 0..2) {
            compose.runOnIdle { mode.intValue = theme }
            val title = compose.onNodeWithTag("voiceSettingsDialogTitle", useUnmergedTree = true)
            title.assertIsDisplayed()
            assertEquals(16.sp, layout(title).layoutInput.style.fontSize)
            assertFalse(layout(title).hasVisualOverflow)
            inDialog(initial).performScrollTo().assertIsSelected()
            compose.onNodeWithTag("voiceSettingsDialogActions").assertIsDisplayed()
            capture("active-models-${listOf("light", "dark", "amoled")[theme]}.png")
        }
        inDialog(alternative).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(alternative), chosen) }
        compose.onNodeWithTag("voiceSettingsDialog").assertDoesNotExist()
    }

    @Test fun voiceSetupPhoneFooterPinsRefreshDoneAndCloseWithoutChangingDesktopBack() {
        var desktop by mutableStateOf(false)
        var editable by mutableStateOf(true)
        val actions = mutableListOf<String>()
        compose.setContent {
            Frame(scale = 1.3f) {
                CompositionLocalProvider(LocalSettingsDesktopLayout provides desktop) {
                    Box(Modifier.size(320.dp, 300.dp)) {
                        VoiceSetupSurface(
                            VoiceUiState(),
                            VoiceSetupState(preferencesLoaded = true),
                            VoicePhoneAccessState(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true),
                            onClose = { actions += "close" },
                            onModel = {},
                            onRefresh = { actions += "refresh" },
                            onKey = { it.fill('\u0000') },
                            onDeleteKey = {},
                            onDone = { actions += "done" },
                            lockConfiguration = !editable,
                            doneEnabled = editable,
                        )
                    }
                }
            }
        }
        val body = compose.onNode(hasScrollAction())
        val refresh = compose.onNodeWithTag("voiceSetupRefresh").assertIsDisplayed().assertIsEnabled()
        val done = compose.onNodeWithTag("voiceSetupDone").assertIsDisplayed().assertIsEnabled()
        val close = compose.onNodeWithContentDescription(label(R.string.close)).assertIsDisplayed()
        val back = compose.onNodeWithContentDescription(label(R.string.back))
        back.assertDoesNotExist()
        val initial = listOf(refresh, done, close).map { it.getUnclippedBoundsInRoot() }
        assertTrue(initial.all { it.top >= body.getUnclippedBoundsInRoot().bottom })
        compose.onNodeWithText(label(R.string.voice_network_section)).performScrollTo()
        assertEquals(initial, listOf(refresh, done, close).map { it.getUnclippedBoundsInRoot() })
        refresh.performClick()
        done.performClick()
        compose.runOnIdle { editable = false }
        refresh.assertIsNotEnabled()
        done.assertIsNotEnabled()
        close.assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf("refresh", "done", "close"), actions)
            desktop = true
        }
        close.assertDoesNotExist()
        assertTrue(back.assertIsDisplayed().getUnclippedBoundsInRoot().bottom <= body.getUnclippedBoundsInRoot().top)
        refresh.performScrollTo().assertIsDisplayed().assertIsNotEnabled()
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

    @Test fun longPickerKeepsFooterVisibleAndScrollsToAnOffscreenChoice() {
        var chosen = -1
        compose.setContent { Frame(1, 1.3f) {
            VoiceChoiceDialog(label(R.string.voice_select_model), {}) {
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

    @Test fun pickerUsesParentDesktopModeForItsSingleAccessibleClose() {
        var desktop by mutableStateOf(false)
        var visible by mutableStateOf(true)
        var selections = 0
        compose.setContent {
            Frame {
                // A narrow picker stays in desktop mode when the parent says so.
                CompositionLocalProvider(LocalSettingsDesktopLayout provides desktop) {
                    if (visible) VoiceChoiceDialog(label(R.string.voice_select_model), { visible = false }) {
                        items(40) { VoiceChoiceRow("Model $it", selected = false, enabled = true) { selections++ } }
                    }
                }
            }
        }
        val closeMatcher = hasContentDescription(label(R.string.close)) and
            hasAnyAncestor(hasTestTag("voiceSettingsDialog"))
        val close = compose.onNode(closeMatcher)
        compose.onAllNodes(closeMatcher).assertCountEquals(1)
        close.assert(hasAnyAncestor(hasTestTag("voiceSettingsDialogActions"))).assertIsDisplayed()
        compose.onNodeWithTag("voiceSettingsChoices").performScrollToIndex(39)
        close.assertIsDisplayed().performClick()
        compose.onNodeWithTag("voiceSettingsDialog").assertDoesNotExist()
        compose.runOnIdle { desktop = true; visible = true }
        compose.onAllNodes(closeMatcher).assertCountEquals(1)
        compose.onNodeWithTag("voiceSettingsDialogActions").assertDoesNotExist()
        val closeBounds = close.assertIsDisplayed().getUnclippedBoundsInRoot()
        val choicesBounds = compose.onNodeWithTag("voiceSettingsChoices").getUnclippedBoundsInRoot()
        assertTrue(closeBounds.bottom <= choicesBounds.top)
        close.performClick()
        compose.onNodeWithTag("voiceSettingsDialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, selections) }
    }
}
