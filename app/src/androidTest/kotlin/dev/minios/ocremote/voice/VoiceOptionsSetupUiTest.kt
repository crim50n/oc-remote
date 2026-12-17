package dev.minios.ocremote.voice

import android.graphics.Bitmap

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.ui.screens.server.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Actual setup picker/toggle and preference codec, with no microphone, network or call. */
@RunWith(AndroidJUnit4::class)
class VoiceOptionsSetupUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val model = VoiceModel("gpt-live-1", "openai", listOf("webrtc"), true)
    private val idle = VoiceUiState(loaded = true, selected = model.model, models = listOf(model), credentialReady = true)
    private val phone = VoicePhoneAccessState(saved = VoiceSavedKeyStatus.AVAILABLE, useSaved = true)
    private fun setup(options: VoiceOptions = VoiceOptions()) = VoiceSetupState(
        preferencesLoaded = true, preferredModel = model.model, voiceOptions = options)
    private fun choice(label: String) = compose.onNode(hasText(label) and hasAnyAncestor(hasTestTag("voiceSettingsDialog")))

    @Test fun choosingLastVoiceAndStandbyTogglePersistAcrossSetupReentry() {
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        val preferences = VoicePreferences(store)
        val current = mutableStateOf(setup())
        val visible = mutableStateOf(true)
        compose.setContent { dev.minios.ocremote.ui.theme.OpenCodeTheme(
            darkTheme = true, palette = AppPalette.CLASSIC, accentColor = AppAccentColor.TEAL,
        ) {
            val scope = rememberCoroutineScope()
            if (visible.value) androidx.compose.material3.Surface(Modifier.fillMaxSize()) {
                VoiceSetupSurface(idle, current.value, phone,
                onClose = {}, onModel = {}, onRefresh = {}, onKey = { it.fill('\u0000') },
                onDeleteKey = {}, onDone = {},
                onVoice = { id -> scope.launch {
                    val options = current.value.voiceOptions.copy(voice = id)
                    preferences.options(options)
                    current.value = current.value.copy(voiceOptions = options)
                } },
                onStandbyEnabled = { enabled -> scope.launch {
                    val options = current.value.voiceOptions.copy(standbyEnabled = enabled)
                    preferences.options(options)
                    current.value = current.value.copy(voiceOptions = options)
                } },
                modifier = Modifier.width(360.dp).height(560.dp))
            }
        } }
        // The main setup shows only the selected voice; descriptions belong in the picker.
        compose.onAllNodes(hasText(compose.activity.getString(R.string.voice_sample_details_missing), substring = true))
            .assertCountEquals(0)
        compose.onNodeWithTag("voiceOutputVoiceField").performScrollTo().assert(hasText("Marin")).performClick()
        choice("Marin").assertIsSelected().assertIsDisplayed()
        captureVoiceLive11UiScreenshot(compose, "voice-picker.png")
        compose.onNodeWithTag("voiceSettingsChoices").performScrollToNode(hasText("Willow"))
        choice("Willow").assertIsDisplayed().performClick()
        compose.onNodeWithTag("voiceSettingsDialog").assertDoesNotExist()
        compose.onNodeWithTag("voiceOutputVoiceField").assert(hasText("Willow"))
        // Descriptions of the newly selected voice stay inside the chooser, not below the field.
        compose.onAllNodes(hasText(compose.activity.getString(R.string.voice_sample_irish), substring = true))
            .assertCountEquals(0)
        compose.onNodeWithTag("voiceAutoStandbySwitch").performScrollTo().assertIsOn().performClick().assertIsOff()
        compose.onNodeWithTag("voiceOutputVoiceField").assertIsDisplayed()
            .assert(hasText(compose.activity.getString(R.string.voice_output_voice_label)))
        captureVoiceLive11UiScreenshot(compose, "voice-options.png")
        val saved = runBlocking { preferences.read().options }
        assertEquals(VoiceOptions("willow", false, 30), saved)
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        compose.runOnIdle { current.value = setup(runBlocking { preferences.read().options }); visible.value = true }
        compose.onNodeWithTag("voiceOutputVoiceField").performScrollTo().assert(hasText("Willow")).performClick()
        choice("Willow").assertIsSelected()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.close)).performClick()
        compose.onNodeWithTag("voiceAutoStandbySwitch").performScrollTo().assertIsOff()
        compose.onNodeWithText(compose.activity.getString(R.string.voice_auto_standby_description, 30)).assertIsDisplayed()
    }

    @Test fun becomingActiveClosesThePickerAndPreventsChangingEitherStartupOption() {
        val state = mutableStateOf(idle)
        var selections = 0
        var toggles = 0
        compose.setContent { MaterialTheme {
            VoiceSetupSurface(state.value, setup(), phone,
                onClose = {}, onModel = {}, onRefresh = {}, onKey = { it.fill('\u0000') },
                onDeleteKey = {}, onDone = {}, onVoice = { selections++ }, onStandbyEnabled = { toggles++ },
                modifier = Modifier.width(360.dp).height(560.dp))
        } }
        compose.onNodeWithTag("voiceOutputVoiceField").performScrollTo().performClick()
        compose.onNodeWithTag("voiceSettingsDialog").assertExists()
        compose.runOnIdle { state.value = state.value.copy(phase = VoicePhase.ACTIVE) }
        compose.onNodeWithTag("voiceSettingsDialog").assertDoesNotExist()
        compose.onNodeWithTag("voiceOutputVoiceField").assertIsNotEnabled().performTouchInput { click(center) }
        compose.onNodeWithTag("voiceSettingsDialog").assertDoesNotExist()
        compose.onNodeWithTag("voiceAutoStandbySwitch").performScrollTo().assertIsNotEnabled().performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(0, selections); assertEquals(0, toggles) }
    }
}

/** Full native window capture with a finite deadline; never opens a call or requests permission. */
internal fun captureVoiceLive11UiScreenshot(compose: ComposeTestRule, name: String) {
    compose.waitForIdle()
    val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "voice-live11-ui-capture").apply { isDaemon = true }
    }
    val capture = worker.submit(Callable {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val directory = File(instrumentation.targetContext.cacheDir, "voice-live11-ui").also { it.mkdirs() }
            File(directory, name).outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    })
    try { capture.get(10, TimeUnit.SECONDS) }
    catch (error: ExecutionException) { throw (error.cause ?: error) }
    finally { capture.cancel(false); worker.shutdownNow() }
}
