package dev.minios.ocremote.voice

import android.graphics.Bitmap
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.filters.SdkSuppress
import dev.chrisbanes.haze.HazeState
import dev.minios.ocremote.ui.screens.server.VoiceCallOrb
import dev.minios.ocremote.ui.screens.server.VoiceFloatingOrb
import dev.minios.ocremote.ui.screens.server.VoiceOrbBackdrop
import dev.minios.ocremote.ui.screens.server.VoiceOrbPlacement
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.VoiceUiState
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/** A hardware-rendered, moving backdrop; no call, microphone, server or account. */
class VoiceOrbAcrylicTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun floatingOrbBlursTheLiveAppAndKeepsItsCircleWhileDragging() {
        val visible = mutableStateOf(false)
        val reversed = mutableStateOf(false)
        val height = mutableStateOf(420.dp)
        val fits = mutableStateOf(false)
        val placement = VoiceOrbPlacement().apply { bind("acrylic-test") }
        var opens = 0
        var pageTaps = 0
        var hasBackdrop = false
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenCodeTheme(darkTheme = false) {
                Box(Modifier.size(320.dp, height.value).testTag(SCENE)) {
                    VoiceOrbBackdrop(visible.value && fits.value, content = {
                        Pattern(reversed.value, split = true, modifier = Modifier.clickable { pageTaps++ })
                    }) { backdrop ->
                        SideEffect { hasBackdrop = backdrop != null }
                        if (visible.value) VoiceFloatingOrb(
                            VoiceUiState(phase = VoicePhase.ACTIVE), placement, null, { opens++ }, backdrop = backdrop,
                            onFitsChanged = { fits.value = it },
                        )
                    }
                }
            }
        }

        settle()
        compose.onNodeWithTag(FLOATING).assertDoesNotExist()
        val unblurred = frame()
        update { visible.value = true }
        val right = bounds(FLOATING)
        val acrylic = frame("floating-light-right.png")
        assertTrue("The source needs visibly sharp edges", unblurred.maxRedStep(right) > 140)
        assertTrue("Real blur must suppress the stripe edges, not merely tint them", acrylic.maxRedStep(right) < 28)
        val corner = right.topLeft + Offset(right.width * 0.06f, right.height * 0.06f)
        assertEquals("The corner must show only the page", unblurred.pixel(corner), acrylic.pixel(corner))

        val target = right.center - Offset(right.width * 1.9f, 0f)
        compose.onNodeWithTag(SCENE).performTouchInput { down(right.center); moveTo(target, 350); up() }
        settle()
        val left = bounds(FLOATING)
        val dragged = frame("floating-light-left.png")
        assertEquals(target.x, left.center.x, 3f)
        assertTrue("The moved lens must sample red on the left, not keep its old blue backdrop",
            dragged.bodyHue(left) - acrylic.bodyHue(right) > 12f)

        update { reversed.value = true }
        val changed = frame("floating-light-backdrop-changed.png")
        assertTrue("Changing the page beneath a stationary orb must update its acrylic",
            dragged.bodyHue(left) - changed.bodyHue(left) > 12f)

        compose.onNodeWithTag(SCENE).performTouchInput {
            click(left.topLeft + Offset(left.width * 0.06f, left.height * 0.06f))
            click(left.center)
        }
        compose.runOnIdle {
            assertEquals("A drag must not also open the controls", 1, opens)
            assertEquals("The corner still belongs to the underlying page", 1, pageTaps)
        }
        update { height.value = 170.dp }
        compose.onNodeWithTag(FLOATING).assertDoesNotExist()
        compose.runOnIdle { assertEquals(false, hasBackdrop) }
        update { height.value = 420.dp }
        compose.onNodeWithTag(FLOATING).assertExists()
        compose.runOnIdle { assertEquals(true, hasBackdrop) }
    }

    @Test
    fun compactOrbOnlyUsesALocalBackdropAndNeverBlursInAmoled() {
        val amoled = mutableStateOf(false)
        val reversed = mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenCodeTheme(darkTheme = true, amoledDark = amoled.value) {
                Box(Modifier.size(280.dp, 160.dp).testTag(SCENE)) {
                    VoiceOrbBackdrop(visible = true, content = { Pattern(reversed.value, split = false) }) { backdrop ->
                        val missingSource = remember { HazeState() }
                        Row(
                            Modifier.align(Alignment.Center).padding(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            for ((tag, source) in listOf(LOCAL to backdrop, MISSING to missingSource, OPAQUE to null)) {
                                Box(Modifier.size(56.dp).testTag(tag)) {
                                    VoiceCallOrb(VoicePhase.ACTIVE, false, Modifier.fillMaxSize(), backdrop = source)
                                }
                            }
                        }
                    }
                }
            }
        }

        settle()
        val darkRed = frame("compact-dark-local-missing-opaque.png")
        update { reversed.value = true }
        val darkBlue = frame()
        val localDifference = darkRed.bodyHue(bounds(LOCAL)) - darkBlue.bodyHue(bounds(LOCAL))
        if (Build.VERSION.SDK_INT >= 31) {
            assertTrue("A real same-window compact backdrop must influence the lens", localDifference > 12f)
        } else {
            assertTrue("Older Android must not show content through the dial", abs(localDifference) < 2f)
        }
        assertOpaque(darkRed, darkBlue, MISSING)
        assertOpaque(darkRed, darkBlue, OPAQUE)

        update { amoled.value = true }
        val amoledBlue = frame("compact-amoled-opaque.png")
        update { reversed.value = false }
        val amoledRed = frame()
        listOf(LOCAL, MISSING, OPAQUE).forEach { assertOpaque(amoledBlue, amoledRed, it) }
    }

    @Composable
    private fun Pattern(reversed: Boolean, split: Boolean, modifier: Modifier = Modifier) {
        val red = Color(0xFFB00025)
        val blue = Color(0xFF0036D0)
        val first = if (reversed) blue else red
        val second = if (reversed) red else blue
        Canvas(Modifier.fillMaxSize().then(modifier)) {
            drawRect(first)
            if (split) drawRect(second, Offset(size.width / 2f, 0f), Size(size.width / 2f, size.height))
            val stripe = 4.dp.roundToPx().coerceAtLeast(1)
            for (x in 0 until size.width.toInt() step stripe * 2) {
                drawRect(Color.White, Offset(x.toFloat(), 0f), Size(stripe.toFloat(), size.height))
            }
        }
    }

    private fun update(block: () -> Unit) {
        compose.runOnIdle(block)
        settle()
    }

    private fun settle() {
        compose.mainClock.advanceTimeBy(120)
        compose.waitForIdle()
    }

    private fun frame(name: String? = null): Bitmap {
        val bitmap = compose.onNodeWithTag(SCENE).captureToImage().asAndroidBitmap()
        if (name != null) {
            val directory = File(compose.activity.cacheDir, "voice-orb-acrylic").also { it.mkdirs() }
            File(directory, name).outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        return bitmap
    }

    private fun bounds(tag: String): Rect {
        val scene = compose.onNodeWithTag(SCENE).fetchSemanticsNode().boundsInRoot
        return compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
            .boundsInRoot.translate(-scene.topLeft)
    }

    private fun Bitmap.pixel(point: Offset): Int = getPixel(point.x.roundToInt(), point.y.roundToInt())

    // This band is below the center glyph but inside the activity orbit.
    private fun Bitmap.bodyBand(bounds: Rect): List<Int> {
        val y = (bounds.top + bounds.height * 0.74f).roundToInt()
        val start = (bounds.left + bounds.width * 0.28f).roundToInt()
        val end = (bounds.left + bounds.width * 0.72f).roundToInt()
        return (start..end).map { getPixel(it, y) }
    }

    private fun Bitmap.bodyHue(bounds: Rect): Float =
        bodyBand(bounds).map { android.graphics.Color.red(it) - android.graphics.Color.blue(it) }.average().toFloat()

    private fun Bitmap.maxRedStep(bounds: Rect): Int =
        bodyBand(bounds).map(android.graphics.Color::red).zipWithNext { a, b -> abs(a - b) }.max()

    private fun assertOpaque(first: Bitmap, second: Bitmap, tag: String) {
        val rect = bounds(tag)
        assertEquals("$tag must not show the changing source through its body", first.bodyBand(rect), second.bodyBand(rect))
    }

    private companion object {
        const val SCENE = "voiceAcrylicScene"
        const val FLOATING = "voiceInAppOverlay"
        const val LOCAL = "compactLocalBackdrop"
        const val MISSING = "compactMissingSource"
        const val OPAQUE = "compactNoBackdrop"
    }
}
