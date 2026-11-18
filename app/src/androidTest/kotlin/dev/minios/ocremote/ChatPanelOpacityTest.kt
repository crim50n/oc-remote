package dev.minios.ocremote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.minios.ocremote.ui.components.LocalAmoledTheme
import dev.minios.ocremote.ui.components.chatPanelBackground
import dev.minios.ocremote.ui.screens.chat.CollapsingChatPanel
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

class ChatPanelOpacityTest {
    @get:Rule val compose = createComposeRule()

    @Test fun missingHazeSourceIsOpaqueAndExistingCollapseFadesWholePanel() {
        val collapse = mutableFloatStateOf(0f)
        val surface = Color(0xFFEEEEEE)
        compose.setContent {
            CompositionLocalProvider(LocalAmoledTheme provides false) {
                MaterialTheme(colorScheme = lightColorScheme(surface = surface)) {
                    val haze = remember { HazeState() } // Deliberately no source layer.
                    Box(Modifier.size(100.dp).background(Color.Red).testTag("scene")) {
                        CollapsingChatPanel(collapse.floatValue, top = true, chatPanelBackground(haze)) {
                            Box(Modifier.fillMaxWidth().height(100.dp))
                        }
                    }
                }
            }
        }
        fun pixel() = compose.onNodeWithTag("scene").captureToImage().toPixelMap().let { it[it.width / 2, it.height / 4] }
        val opaque = pixel()
        assertTrue("Fallback must hide the red backdrop: $opaque", abs(opaque.green - surface.green) < 0.02f)
        compose.runOnIdle { collapse.floatValue = 0.5f }
        val fading = pixel()
        assertTrue("Existing whole-panel fade must reveal the backdrop: $fading", fading.green < opaque.green - 0.2f)
    }
}
