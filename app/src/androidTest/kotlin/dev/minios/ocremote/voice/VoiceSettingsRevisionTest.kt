package dev.minios.ocremote.voice

import android.graphics.Bitmap
import java.io.File
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.ui.screens.server.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class VoiceSettingsRevisionTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(id: Int) = context.getString(id)
    private fun capture(name: String) {
        val roots = compose.onAllNodes(isRoot())
        val image = roots[roots.fetchSemanticsNodes().lastIndex].captureToImage().asAndroidBitmap()
        val folder = File(context.cacheDir, "voice-settings-verification").also { it.mkdirs() }
        File(folder, name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private val voiceModel = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)
    private val voice = VoiceUiState(
        loaded = true, selected = voiceModel.model, models = listOf(voiceModel),
        credentialSource = VoiceCredentialSource.PHONE_OPENAI_KEY, credentialReady = true,
    )
    private val ready = VoicePhoneAccessState(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true)

    @Test fun keyDeleteConfirmationCannotSurviveSetupBecomingReadOnly() {
        val setup = mutableStateOf(VoiceSetupState(preferencesLoaded = true))
        var deletes = 0
        compose.setContent { MaterialTheme {
            VoiceSetupSurface(voice, setup.value, ready,
                onClose = {}, onModel = {}, onRefresh = {}, onKey = { it.fill('\u0000') },
                onDeleteKey = { deletes++ }, onDone = {})
        } }
        compose.onNodeWithText(text(R.string.voice_delete_key)).performScrollTo().performClick()
        val confirmation = compose.onNodeWithTag("voiceSettingsDialog")
        confirmation.assertIsDisplayed()
        compose.onNodeWithText(text(R.string.voice_delete_key_confirm)).assertIsDisplayed()
        compose.runOnIdle { setup.value = setup.value.copy(targetLoading = true) }
        confirmation.assertDoesNotExist()
        compose.runOnIdle { setup.value = setup.value.copy(targetLoading = false) }
        confirmation.assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, deletes) }
        compose.onNodeWithText(text(R.string.voice_delete_key)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.delete)).performClick()
        compose.runOnIdle { assertEquals(1, deletes) }
    }

    @Test fun refreshingTheActiveCatalogClosesThePickerAndDropsRemovedChoices() {
        val alternate = voiceModel.copy(model = "gpt-live-1.1")
        val state = mutableStateOf(voice.copy(models = listOf(voiceModel, alternate)))
        val setup = VoiceSetupState(preferencesLoaded = true, preferredModel = voiceModel.model)
        val chosen = mutableListOf<String>()
        compose.setContent { MaterialTheme {
            VoiceSetupSurface(state.value, setup, ready,
                onClose = {}, onModel = { chosen.add(it) }, onRefresh = {}, onKey = { it.fill('\u0000') },
                onDeleteKey = {}, onDone = {})
        } }
        val dialog = compose.onNodeWithTag("voiceSettingsDialog")
        val field = compose.onNodeWithText(voiceModel.model)
        field.performScrollTo().performClick()
        dialog.assertIsDisplayed()
        compose.onNodeWithText(alternate.model).assertIsDisplayed().assertIsEnabled()
        compose.runOnIdle { state.value = voice.copy(phase = VoicePhase.LOADING, loaded = false, models = emptyList()) }
        dialog.assertDoesNotExist()
        compose.onNodeWithTag("voiceSetupDone").assertIsNotEnabled()
        compose.runOnIdle { state.value = voice }
        dialog.assertDoesNotExist()
        field.performScrollTo().performClick()
        dialog.assertIsDisplayed()
        compose.onNodeWithText(alternate.model).assertDoesNotExist()
        compose.runOnIdle { assertTrue(chosen.isEmpty()) }
    }

    @Test fun proxyEditorValidatesBeforeSaveAndStoresOnlyExplicitSubmission() {
        var saved: VoiceProxyConfiguration? = null
        compose.setContent { MaterialTheme { Column {
            VoiceProxySettings(VoiceProxyStatus(loaded = true), true,
                { VoiceProxyConfiguration(true, "http://proxy.example:3128") }, { saved = it; true })
        } } }
        compose.onNodeWithText(text(R.string.voice_proxy_system)).performClick()
        compose.waitUntil { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 2 }
        val url = compose.onAllNodes(hasSetTextAction())[0]
        url.performTextReplacement("https://unsupported.example")
        compose.onNodeWithText(text(R.string.server_save)).assertIsNotEnabled()
        compose.runOnIdle { assertNull(saved) }
        url.performTextReplacement("http://proxy.example:3128")
        compose.onNodeWithText(text(R.string.server_save)).assertIsEnabled().performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals("http://proxy.example:3128", saved?.url); assertTrue(saved?.enabled == true) }
    }

    @Test fun proxySwitchRowIsClickableAndDoesNotSaveUntilConfirmed() {
        var saves = 0
        compose.setContent { MaterialTheme { Column {
            VoiceProxySettings(VoiceProxyStatus(loaded = true), true,
                { VoiceProxyConfiguration() }, { saves++; true })
        } } }
        compose.onNodeWithText(text(R.string.voice_proxy_system)).performClick()
        val row = compose.onNodeWithTag("voiceProxySwitch")
        row.assertIsEnabled().assertIsOff().assert(hasText(text(R.string.voice_proxy_enable)))
        row.performClick().assertIsOn()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(2)
        row.performClick().assertIsOff()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        compose.onNodeWithText(text(R.string.cancel)).performClick()
        compose.runOnIdle { assertEquals(0, saves) }
    }

    @Test fun liveSetupShowsAudioKeyAnswerDisplayAndNetworkSettings() {
        val launch = VoiceSessionLaunch("server", "ses_session", "/repo", null, 1, 1)
        val setup = VoiceSetupState(launch = launch, sessionTitle = "OC Remote", preferredModel = voiceModel.model,
            preferencesLoaded = true, proxy = VoiceProxyStatus(loaded = true))
        compose.setContent { MaterialTheme(colorScheme = darkColorScheme()) {
            VoiceSetupSurface(voice, setup, ready,
                onClose = {}, onModel = {}, onRefresh = {}, onKey = { input -> input.fill('\u0000') },
                onDeleteKey = {}, onDone = {})
        } }
        compose.onNodeWithText(text(R.string.voice_setup_title)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.voice_saved_selected)).performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText(text(R.string.voice_model_label)).assertCountEquals(1)
        capture("settings-voice.png")
        compose.onNodeWithText(text(R.string.settings_show_voice_backend_answers)).performScrollTo().assertIsDisplayed()
        capture("settings-assistant.png")
        compose.onNodeWithText(text(R.string.voice_proxy_title)).performScrollTo().assertIsDisplayed()
        capture("settings-network.png")
        compose.onNodeWithText(text(R.string.voice_setup_done)).assertIsDisplayed().assertIsEnabled()
    }
    @Test fun modelDialogShowsWrappedDescriptionsInFullHeightRows() {
        val candidate = "gpt-realtime-2.1"
        val state = VoiceUiState(loaded = true, selected = "gpt-live-1", models = listOf(
            VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true),
            VoiceModel(candidate, "openai", listOf("webrtc"), true)),
            modelCallStatus = mapOf(candidate to VoiceModelCallStatus.FAILED))
        var chosen: String? = null
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    VoiceModelPicker(state, { chosen = it })
                }
            }
        }
        compose.onNodeWithText("gpt-live-1").performClick()
        val choices = compose.onNodeWithTag("voiceSettingsChoices")
        val other = text(R.string.voice_model_other_candidates)
        choices.performScrollToNode(hasText(other))
        compose.onNodeWithText(other).performClick()
        choices.performScrollToNode(hasText(candidate))
        val row = compose.onNodeWithText(candidate).assertIsDisplayed().assertIsEnabled()
        val description = compose.onNodeWithText(text(R.string.voice_model_attempt_failed), useUnmergedTree = true)
            .assertIsDisplayed()
        val layout = mutableListOf<TextLayoutResult>()
        description.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layout)) }
        assertTrue("Model status should wrap at large font scale", layout.single().lineCount > 1)
        assertFalse("Wrapped model status must not be clipped", layout.single().hasVisualOverflow)
        assertTrue(description.getUnclippedBoundsInRoot().bottom < row.getUnclippedBoundsInRoot().bottom)
        val closeLabel = text(R.string.close)
        val close = compose.onNode(hasContentDescription(closeLabel) and
            hasAnyAncestor(hasTestTag("voiceSettingsDialog")))
        close.assertIsDisplayed().assert(hasAnyAncestor(hasTestTag("voiceSettingsDialogActions")))
        assertTrue("The accessible Close stays below the scrolling list",
            close.getUnclippedBoundsInRoot().top >= choices.getUnclippedBoundsInRoot().bottom)
        compose.onNodeWithText(closeLabel).assertDoesNotExist()
        capture("settings-model-dialog.png")
        row.performClick()
        compose.onNodeWithTag("voiceSettingsDialog").assertDoesNotExist()
        compose.runOnIdle { assertEquals(candidate, chosen) }
    }

    @Test fun authenticatedProxyAcceptsRuntimeCidrListAndShowsErrorsOnTheRightField() {
        var saved: VoiceProxyConfiguration? = null
        compose.setContent { MaterialTheme { Surface {
            VoiceProxySettings(VoiceProxyStatus(loaded = true), true,
                { VoiceProxyConfiguration(true, "http://fixture:secret@proxy.invalid:3128") },
                { saved = it.validated(); true })
        } } }
        compose.onNodeWithText(text(R.string.voice_proxy_system)).performClick()
        compose.waitUntil { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 2 }
        val fields = compose.onAllNodes(hasSetTextAction())
        val exact = "localhost,127.0.0.1,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16"
        fields[1].performTextReplacement("10.0.0.0/99")
        compose.onNodeWithText(text(R.string.voice_proxy_exclusions_invalid)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.voice_proxy_url_invalid)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.server_save)).assertIsNotEnabled()
        fields[1].performTextReplacement(exact)
        compose.onNodeWithText(text(R.string.voice_proxy_exclusions_invalid)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.server_save)).assertIsEnabled()
        capture("proxy-cidr-valid.png")
        compose.onNodeWithText(text(R.string.server_save)).performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(exact, saved?.noProxy); assertTrue(saved?.enabled == true) }
    }

}
