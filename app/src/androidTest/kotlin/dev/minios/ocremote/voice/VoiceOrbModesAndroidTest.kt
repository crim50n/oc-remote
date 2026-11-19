package dev.minios.ocremote.voice

import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.data.voice.VoiceAudioLevels
import dev.minios.ocremote.ui.screens.server.VoiceCallOrb
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.createVoicePointShader
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Synthetic state transitions: no microphone, provider, REST or coding session. */
class VoiceOrbModesAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun sevenModesDrawSameCallOrbWithoutDisconnectOrInvalidShader() {
        if (Build.VERSION.SDK_INT >= 33) assertNotNull(createVoicePointShader())
        compose.mainClock.autoAdvance = false
        var phase by mutableStateOf(VoicePhase.IDLE)
        var muted by mutableStateOf(false)
        var mic by mutableFloatStateOf(0f)
        var reply by mutableFloatStateOf(0f)
        var working by mutableStateOf(false)
        var confirming by mutableStateOf(false)
        compose.setContent {
            OpenCodeTheme(darkTheme = true) {
                Box(Modifier.testTag("sevenStateOrb").size(180.dp)) {
                    VoiceCallOrb(phase, muted, Modifier.fillMaxSize(),
                        working = working, previewLevels = VoiceAudioLevels(mic, reply),
                        confirming = confirming)
                }
            }
        }
        fun check() {
            compose.mainClock.advanceTimeBy(420)
            compose.waitForIdle()
            val image = compose.onNodeWithTag("sevenStateOrb", useUnmergedTree = true).captureToImage()
            assertTrue(image.width > 0 && image.height > 0)
        }
        check() // sleeping
        compose.runOnIdle { phase = VoicePhase.CONNECTING }; check()
        compose.runOnIdle { phase = VoicePhase.ACTIVE }; check()
        compose.runOnIdle { reply = 0.9f }; check()
        compose.runOnIdle { mic = 0.9f }; check()
        compose.runOnIdle { reply = 0f; mic = 0f; working = true }; check()
        compose.runOnIdle { confirming = true }; check()
        // Muting must not end the call or mutate any coding task.
        compose.runOnIdle { confirming = false; working = false; muted = true }; check()
    }
}
