package dev.minios.ocremote

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.chrisbanes.haze.HazeState
import dev.minios.ocremote.ui.components.LocalAmoledTheme
import dev.minios.ocremote.ui.components.chatPanelBackground
import dev.minios.ocremote.ui.components.chatPanelShadow
import dev.minios.ocremote.ui.screens.chat.CollapsingChatPanel
import dev.minios.ocremote.ui.screens.chat.ChatBottomPanel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import kotlin.math.abs

/** Relative image/geometry checks, independent of exact theme RGB values or device density. */
@RunWith(Parameterized::class)
class ChatPanelShadowTest(private val theme: String) {
    @get:Rule val compose = createComposeRule()

    @Test fun topShadowIsPreservedAndPanelElevationDoesNotReserveLayoutSpace() {
        val visibility = mutableFloatStateOf(0f)
        show(visibility)
        val before = image()
        val header = compose.onNodeWithTag("top").fetchSemanticsNode().boundsInRoot
        val composer = compose.onNodeWithTag("bottom").fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { visibility.floatValue = 1f }
        val after = image()
        assertEquals(header, compose.onNodeWithTag("top").fetchSemanticsNode().boundsInRoot)
        assertEquals(composer, compose.onNodeWithTag("bottom").fetchSemanticsNode().boundsInRoot)
        // Keep this 48dp-panel scene comparable to the pre-correction captures.
        val pixels = after.toPixelMap()
        val baseline = before.toPixelMap()
        val scale = pixels.height / 240f
        val x = pixels.width / 2
        fun delta(y: Int): Float = colorDistance(pixels[x, y], baseline[x, y])
        val top = (48 * scale).toInt()
        val bottom = (192 * scale).toInt()
        val depth = (10 * scale).toInt()
        assertTrue("Top shadow must be visible", delta(top + 1) > 0.005f)
        assertTrue("Top must fade away from its edge", delta(top + 1) > delta(top + depth - 2))
        assertTrue("Message area beyond shadow stays unchanged", delta(top + depth + 2) < 0.005f)
        // A hard 1dp separator at either panel edge would contrast with the flat panel interior.
        assertTrue("No hard header separator", colorDistance(pixels[x, top - 2], pixels[x, top / 2]) < 0.02f)
        assertTrue("No hard composer separator", colorDistance(pixels[x, bottom + 1], pixels[x, bottom + top / 2]) < 0.02f)
        save(after, "visible")
    }

    @Test fun lowerShadowBelongsToWholeControlsAndComposerSurfaceRatherThanBoundaryStripe() {
        val elevated = mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalAmoledTheme provides (theme == "amoled")) {
                MaterialTheme(colorScheme = if (theme == "light") lightColorScheme() else darkColorScheme()) {
                    val haze = remember { HazeState() }
                    // Expose the surface perimeter on a contrasting message backdrop. In the app,
                    // viewport/IME edges can occlude it; this fixture must detect a seam-only fake.
                    Box(Modifier.size(300.dp, 240.dp).background(Color(0xFFB0B0B0)).testTag("scene")) {
                        ChatBottomPanel(
                            collapse = 0f,
                            elevated = elevated.value,
                            backgroundModifier = chatPanelBackground(haze),
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp).testTag("bottom"),
                        ) {
                            Column(Modifier.width(252.dp)) {
                                Box(Modifier.fillMaxWidth().height(32.dp).testTag("controls"))
                                Box(Modifier.fillMaxWidth().height(80.dp).testTag("composer"))
                            }
                        }
                    }
                }
            }
        }
        val before = image()
        val bounds = compose.onNodeWithTag("bottom").fetchSemanticsNode().boundsInRoot
        val controls = compose.onNodeWithTag("controls").fetchSemanticsNode().boundsInRoot
        val composer = compose.onNodeWithTag("composer").fetchSemanticsNode().boundsInRoot
        assertEquals(controls.top, bounds.top, 0.01f)
        assertEquals(composer.bottom, bounds.bottom, 0.01f)
        compose.runOnIdle { elevated.value = true }
        assertEquals(bounds, compose.onNodeWithTag("bottom").fetchSemanticsNode().boundsInRoot)
        val after = image()
        save(before, "whole-surface-flat")
        save(after, "whole-surface-elevated")
        val pixels = after.toPixelMap()
        val baseline = before.toPixelMap()
        val scale = pixels.height / 240f
        fun delta(x: Float, y: Float) = colorDistance(pixels[(x * scale).toInt(), (y * scale).toInt()],
            baseline[(x * scale).toInt(), (y * scale).toInt()])
        // Surface spans x=24..276, y=104..216. Both sections must cast side shadows,
        // and the lower contour must cast a shadow too. A 10dp gradient above y=104 fails.
        assertTrue("Agent/model controls must share the elevated outline", delta(23f, 120f) > 0.005f)
        assertTrue("Composer must share the same elevated outline", delta(23f, 176f) > 0.005f)
        assertTrue("Shadow must extend beneath the entire surface", delta(150f, 218f) > 0.005f)
        assertTrue("No stripe or shadow painted over the controls/composer seam", delta(150f, 136f) < 0.005f)
        assertTrue("No system-bar-like strip beyond the surface shadow", delta(150f, 239f) < 0.005f)
        // A real shadow may show faintly through translucent acrylic near the outer perimeter.
        // It must not add a line between the controls and composer inside that surface.
        assertTrue("No hard interior boundary", colorDistance(
            pixels[(150 * scale).toInt(), (135 * scale).toInt()],
            pixels[(150 * scale).toInt(), (137 * scale).toInt()],
        ) < 0.005f)
    }

    @Test fun collapsingPanelsReleaseTheirHeightAndFadeTheShadowWhileKeepingContentComposed() {
        val visibility = mutableFloatStateOf(1f)
        val collapse = mutableFloatStateOf(0f)
        var disposed = 0
        show(visibility, collapse, onDispose = { disposed++ })
        compose.onNodeWithTag("top").assertHeightIsEqualTo(48.dp)
        compose.onNodeWithTag("bottom").assertHeightIsEqualTo(48.dp)
        compose.runOnIdle { collapse.floatValue = 0.5f; visibility.floatValue = 0.5f }
        compose.onNodeWithTag("top").assertHeightIsEqualTo(24.dp)
        compose.onNodeWithTag("bottom").assertHeightIsEqualTo(24.dp)
        save(image(), "half")
        compose.runOnIdle { collapse.floatValue = 1f; visibility.floatValue = 0f }
        compose.onNodeWithTag("top").assertHeightIsEqualTo(0.dp)
        compose.onNodeWithTag("bottom").assertHeightIsEqualTo(0.dp)
        assertEquals("Reading mode must keep both workflow contents alive", 0, disposed)
        val collapsed = image()
        save(collapsed, "collapsed")
        val pixels = collapsed.toPixelMap()
        val middle = pixels[pixels.width / 2, pixels.height / 2]
        assertTrue("Collapsed header differs: $middle / ${pixels[pixels.width / 2, 1]}",
            colorDistance(middle, pixels[pixels.width / 2, 1]) < 0.005f)
        assertTrue("Collapsed composer differs: $middle / ${pixels[pixels.width / 2, pixels.height - 2]}",
            colorDistance(middle, pixels[pixels.width / 2, pixels.height - 2]) < 0.005f)
    }

    @Test fun outsideShadowDoesNotInterceptMessageAreaTouches() {
        var clicks = 0
        show(mutableFloatStateOf(1f), messageClick = { clicks++ })
        // Exercise the 10dp visual overdraw immediately outside each panel's layout bounds.
        compose.onNodeWithTag("scene").performTouchInput {
            click(androidx.compose.ui.geometry.Offset(center.x, height * 53f / 240f))
            click(androidx.compose.ui.geometry.Offset(center.x, height * 187f / 240f))
        }
        assertEquals(2, clicks)
    }

    private fun show(
        visibility: State<Float>,
        collapse: State<Float> = mutableFloatStateOf(0f),
        onDispose: () -> Unit = {},
        messageClick: () -> Unit = {},
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalAmoledTheme provides (theme == "amoled")) {
                MaterialTheme(colorScheme = if (theme == "light") lightColorScheme() else darkColorScheme()) {
                    val background = if (theme == "amoled") Color.Black else MaterialTheme.colorScheme.surface
                    val haze = remember { HazeState() }
                    Box(Modifier.size(300.dp, 240.dp).background(background).testTag("scene")) {
                        Box(Modifier.fillMaxSize().clickable(onClick = messageClick))
                        Box(Modifier.align(Alignment.TopCenter).chatPanelShadow(true, visibility.value).testTag("top")) {
                            CollapsingChatPanel(collapse.value, true, chatPanelBackground(haze)) {
                                DisposableEffect(Unit) { onDispose { onDispose() } }
                                Box(Modifier.fillMaxWidth().height(48.dp))
                            }
                        }
                        ChatBottomPanel(collapse.value, visibility.value > 0f, chatPanelBackground(haze),
                            Modifier.align(Alignment.BottomCenter).testTag("bottom")) {
                            DisposableEffect(Unit) { onDispose { onDispose() } }
                            Box(Modifier.fillMaxWidth().height(48.dp))
                        }
                    }
                }
            }
        }
    }

    private fun image() = compose.onNodeWithTag("scene").captureToImage()

    private fun save(image: ImageBitmap, suffix: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.getExternalFilesDir(null), "additional-api-validation").apply { check(mkdirs() || isDirectory) }
        File(directory, "chat-panel-$theme-$suffix.png").outputStream().use {
            check(image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private fun colorDistance(a: Color, b: Color) = maxOf(abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue))

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}") fun themes() = listOf("light", "dark", "amoled")
    }
}
