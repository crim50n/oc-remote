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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.ui.components.AppSnackbarHost
import dev.minios.ocremote.ui.components.LocalAmoledTheme
import dev.minios.ocremote.ui.components.TransferProgressBar
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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

    @Test fun activeProgressSurfaceTracksTheAppliedAccentWithoutRetainingTheBaseContainer() {
        val accent = mutableStateOf(AppAccentColor.TEAL)
        var container = Color.Unspecified
        compose.setContent {
            OpenCodeTheme(darkTheme = true, palette = AppPalette.CLASSIC, accentColor = accent.value) {
                val applied = MaterialTheme.colorScheme.primaryContainer
                SideEffect { container = applied }
                Box(Modifier.width(300.dp).testTag("panel")) {
                    TransferProgressBar(percent = 50, bytes = 1024)
                }
            }
        }
        fun panelColor(): Int {
            val pixels = compose.onNodeWithTag("panel").captureToImage().toPixelMap()
            return pixels[pixels.width / 100, pixels.height / 2].toArgb()
        }
        val teal = panelColor()
        assertEquals(container.toArgb(), teal)
        compose.runOnIdle { accent.value = AppAccentColor.ROSE }
        val rose = panelColor()
        assertEquals(container.toArgb(), rose)
        assertNotEquals(teal, rose)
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
