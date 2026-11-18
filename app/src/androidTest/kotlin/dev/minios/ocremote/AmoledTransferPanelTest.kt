package dev.minios.ocremote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.ui.components.AppSnackbarHost
import dev.minios.ocremote.ui.components.LocalAmoledTheme
import dev.minios.ocremote.ui.components.TransferProgressBar
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AmoledTransferPanelTest {
    @get:Rule val compose = createComposeRule()

    @Test fun progressUsesBlackInsteadOfTheNormalThemeContainer() {
        compose.setContent {
            CompositionLocalProvider(LocalAmoledTheme provides true) {
                MaterialTheme(colorScheme = darkColorScheme(primaryContainer = Color.Magenta)) {
                    Box(Modifier.width(300.dp).testTag("panel")) {
                        TransferProgressBar(percent = 50, bytes = 1024)
                    }
                }
            }
        }
        val pixels = compose.onNodeWithTag("panel").captureToImage().toPixelMap()
        assertEquals(Color.Black, pixels[pixels.width / 100, pixels.height / 2])
    }

    @Test fun snackbarHasOneBlackSurfaceAndAnUnpaintedOuterMargin() {
        compose.setContent {
            CompositionLocalProvider(LocalAmoledTheme provides true) {
                MaterialTheme(colorScheme = darkColorScheme(surfaceContainerHigh = Color.Red)) {
                    val state = remember { SnackbarHostState() }
                    LaunchedEffect(Unit) { state.showSnackbar("Message", duration = SnackbarDuration.Indefinite) }
                    Box(Modifier.width(300.dp).background(Color.Magenta).testTag("snackbar")) {
                        AppSnackbarHost(state)
                    }
                }
            }
        }
        val pixels = compose.onNodeWithTag("snackbar").captureToImage().toPixelMap()
        // 20dp is inside the surface but before the text; 4dp belongs to its external margin.
        assertEquals(Color.Magenta, pixels[(pixels.width * 4 / 300), pixels.height / 2])
        assertEquals(Color.Black, pixels[(pixels.width * 20 / 300), pixels.height / 2])
    }
}
