package dev.minios.ocremote.voice

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.platform.app.InstrumentationRegistry
import android.graphics.Bitmap
import java.io.File
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.screens.server.VoiceCompactCallPanel
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.VoiceUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Synthetic state only: no microphone, network, transport, or real call is started. */
class VoiceCompactCallPanelTest {
    @get:Rule val compose = createComposeRule()

    @Test fun viewedSessionChangesWithoutRecreatingCallControlsOrResettingTimer() {
        val name = mutableStateOf("First session")
        var muted = 0
        var ended = 0
        var opened = 0
        var collapsed = 0
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(360.dp, 480.dp)) {
                    VoiceCompactCallPanel(
                        state = VoiceUiState(phase = VoicePhase.ACTIVE),
                        title = name.value,
                        status = "Listening",
                        elapsedSeconds = 125,
                        onMute = { muted++ },
                        onEnd = { ended++ },
                        onOpen = { opened++ },
                        onCollapse = { collapsed++ },
                    )
                }
            }
        }
        compose.onNodeWithTag("voiceCompactCallPanel").assertIsDisplayed()
        val screenshot = compose.onNodeWithTag("voiceCompactCallPanel").captureToImage().asAndroidBitmap()
        val destination = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "voice-compact-call-panel.png")
        destination.outputStream().use { stream ->
            assert(screenshot.compress(Bitmap.CompressFormat.PNG, 100, stream))
        }
        compose.onNodeWithTag("voiceCompactSessionTitle", useUnmergedTree = true).assertTextEquals("First session")
        compose.onNodeWithText("02:05").assertExists()
        compose.onNodeWithTag("voiceCompactMute").assertIsEnabled().performClick()
        compose.runOnIdle { name.value = "Second session" }
        compose.onNodeWithTag("voiceCompactSessionTitle", useUnmergedTree = true).assertTextEquals("Second session")
        compose.onNodeWithText("02:05").assertExists()
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        compose.onNodeWithTag("voiceCompactCollapse").performClick()
        compose.onNodeWithTag("voiceCompactEnd").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, muted)
            assertEquals(1, ended)
            assertEquals(1, opened)
            assertEquals(1, collapsed)
        }
    }

    @Test fun aStoppingCallCannotBeMutedOrEndedAgain() {
        var attempts = 0
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(360.dp, 480.dp)) {
                    VoiceCompactCallPanel(
                        state = VoiceUiState(phase = VoicePhase.STOPPING, muted = true),
                        title = "Original session",
                        status = "Ending",
                        elapsedSeconds = 42,
                        onMute = { attempts++ },
                        onEnd = { attempts++ },
                        onOpen = {},
                        onCollapse = {},
                    )
                }
            }
        }
        compose.onNodeWithTag("voiceCompactMute").assertIsNotEnabled()
        compose.onNodeWithTag("voiceCompactEnd").assertIsNotEnabled()
        compose.onNodeWithText("00:42").assertExists()
        compose.runOnIdle { assertEquals(0, attempts) }
    }

    @Test fun windowDismissalsMoveButCallControlsKeepTheirRoleAndPosition() {
        val desktop = mutableStateOf(false)
        val phase = mutableStateOf(VoicePhase.IDLE)
        val calls = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSettingsDesktopLayout provides desktop.value) {
                    Box(Modifier.size(360.dp, 480.dp)) {
                        VoiceCompactCallPanel(
                            state = VoiceUiState(phase = phase.value),
                            title = "Fixture session",
                            status = "Listening",
                            elapsedSeconds = 0,
                            onMute = { calls += "mute" },
                            onEnd = { calls += "end" },
                            onOpen = {},
                            onCollapse = { calls += "hide" },
                            onClose = { calls += "close" },
                            onStart = { calls += "start" },
                            canStart = true,
                        ) {
                            Text("Call content")
                        }
                    }
                }
            }
        }
        val close = compose.onNodeWithTag("voiceCompactClose")
        val hide = compose.onNodeWithTag("voiceCompactCollapse")
        val controls = compose.onNodeWithTag("voiceCallControls").getUnclippedBoundsInRoot()
        val content = compose.onNodeWithText("Call content").getUnclippedBoundsInRoot()
        assertTrue(controls.bottom <= content.top)
        assertTrue(close.assertIsDisplayed().getUnclippedBoundsInRoot().top >= content.bottom)
        assertTrue(hide.assertIsDisplayed().getUnclippedBoundsInRoot().top >= content.bottom)
        close.performClick()
        hide.performClick()
        compose.onNodeWithTag("voiceCompactEnd").assertIsEnabled().performClick()

        compose.runOnIdle { desktop.value = true }
        assertEquals(controls, compose.onNodeWithTag("voiceCallControls").getUnclippedBoundsInRoot())
        assertTrue(close.assertIsDisplayed().getUnclippedBoundsInRoot().bottom <= controls.top)
        assertTrue(hide.assertIsDisplayed().getUnclippedBoundsInRoot().bottom <= controls.top)
        compose.runOnIdle { phase.value = VoicePhase.ACTIVE }
        close.assertDoesNotExist()
        compose.onNodeWithTag("voiceCompactMute").assertIsEnabled().performClick()
        compose.onNodeWithTag("voiceCompactEnd").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("close", "hide", "start", "mute", "end"), calls) }
    }
}
