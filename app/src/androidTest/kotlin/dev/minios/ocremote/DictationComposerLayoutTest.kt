package dev.minios.ocremote

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.ui.screens.chat.DictationComposerSlot
import dev.minios.ocremote.ui.screens.chat.DictationPhase
import dev.minios.ocremote.ui.screens.chat.DictationRecordingBar
import dev.minios.ocremote.ui.screens.chat.DictationState
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Production measurement/recording composables with a real text field; no recorder or permission use. */
class DictationComposerLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private class Fixture {
        var phase by mutableStateOf(DictationPhase.IDLE)
        var draft by mutableStateOf(TextFieldValue(""))
        var fontScale by mutableFloatStateOf(1f)
        var width by mutableStateOf(360.dp)
        var cancels = 0
        var stops = 0
        var edits = 0
        var actions = 0
    }
    private val phases = listOf(DictationPhase.PERMISSION, DictationPhase.PREPARING,
        DictationPhase.MODEL_PREPARING, DictationPhase.LISTENING, DictationPhase.FINISHING)

    private fun content(f: Fixture) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, f.fontScale)) {
                OpenCodeTheme {
                    Column(Modifier.width(f.width)) {
                        Row(Modifier.fillMaxWidth().testTag("composerRow"),
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            val recording = f.phase != DictationPhase.IDLE
                            DictationComposerSlot(recording, Modifier.weight(1f).testTag("composerSlot"),
                                recordingBar = {
                                    DictationRecordingBar(DictationState(phase = f.phase, audioLevel = 0.6f),
                                        onCancel = { f.cancels++; f.phase = DictationPhase.IDLE },
                                        onStop = { f.stops++ }, showStop = false)
                                }) {
                                BasicTextField(f.draft, { f.edits++; f.draft = it }, enabled = !recording,
                                    modifier = Modifier.fillMaxWidth().testTag("dictationEditor")
                                        .padding(start = 16.dp, end = 48.dp, top = 10.dp, bottom = 10.dp)
                                        .heightIn(min = 24.dp),
                                    textStyle = MaterialTheme.typography.bodyLarge,
                                    maxLines = 2)
                            }
                            IconButton({ f.actions++ }, Modifier.size(48.dp).testTag("composerAction")) {
                                Text("Mic")
                            }
                        }
                        Text("Following content", Modifier.testTag("followingContent"))
                    }
                }
            }
        }
        settle()
    }
    private fun settle() { compose.mainClock.advanceTimeBy(350); compose.waitForIdle() }
    private fun bounds(tag: String): Rect = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
    private fun sameBounds(expected: Rect, actual: Rect) {
        assertEquals(expected.left, actual.left, 1f)
        assertEquals(expected.top, actual.top, 1f)
        assertEquals(expected.right, actual.right, 1f)
        assertEquals(expected.bottom, actual.bottom, 1f)
    }
    private fun capture(name: String) {
        val directory = File(compose.activity.cacheDir, "dictation-composer-layout").also { it.mkdirs() }
        File(directory, name).outputStream().use {
            assertTrue(compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun emptyComposerKeepsItsBoundsInEveryPhaseAndCancelRestoresEditing() {
        val f = Fixture()
        content(f)
        val field = bounds("composerSlot")
        val row = bounds("composerRow")
        val following = bounds("followingContent")
        for (phase in phases) {
            compose.runOnIdle { f.phase = phase }
            settle()
            sameBounds(field, bounds("composerSlot"))
            sameBounds(field, bounds("dictationRecordingBar"))
            sameBounds(row, bounds("composerRow"))
            sameBounds(following, bounds("followingContent"))
            compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.dictation_cancel)).performClick()
        settle()
        sameBounds(field, bounds("composerSlot"))
        sameBounds(row, bounds("composerRow"))
        compose.onNodeWithTag("dictationEditor").assertIsEnabled()
        compose.runOnIdle {
            assertEquals(1, f.cancels)
            assertEquals(0, f.stops)
            assertEquals(0, f.edits)
            assertEquals(0, f.actions)
        }
        capture("empty-composer-restored.png")
    }

    @Test fun multilineDraftAndLargeFontKeepTheirNaturalHeightDuringRecording() {
        val f = Fixture().apply { draft = TextFieldValue("First line\nSecond line") }
        content(f)
        var priorHeight = 0f
        for (scale in listOf(1f, 1.5f, 2f)) {
            compose.runOnIdle { f.phase = DictationPhase.IDLE; f.fontScale = scale }
            settle()
            val field = bounds("composerSlot")
            assertTrue(field.height > priorHeight)
            priorHeight = field.height
            for (phase in phases) {
                compose.runOnIdle { f.phase = phase }
                settle()
                sameBounds(field, bounds("composerSlot"))
                sameBounds(field, bounds("dictationRecordingBar"))
                val wave = bounds("dictationWaveform")
                assertTrue(wave.top >= field.top && wave.bottom <= field.bottom)
            }
            compose.runOnIdle { f.phase = DictationPhase.IDLE }
            settle()
            sameBounds(field, bounds("composerSlot"))
        }
        capture("multiline-large-font.png")
    }

    @Test fun windowAndFontChangesDuringRecordingRemeasureTheEditorWithoutAStaleHeight() {
        val f = Fixture().apply { draft = TextFieldValue("A short draft") }
        content(f)
        val original = bounds("composerSlot")
        compose.runOnIdle { f.phase = DictationPhase.LISTENING }
        settle()
        sameBounds(original, bounds("composerSlot"))
        compose.runOnIdle { f.width = 220.dp; f.fontScale = 2f }
        settle()
        val resized = bounds("composerSlot")
        assertTrue(resized.height > original.height)
        sameBounds(resized, bounds("dictationRecordingBar"))
        compose.runOnIdle { f.phase = DictationPhase.FINISHING }
        settle()
        sameBounds(resized, bounds("composerSlot"))
        compose.runOnIdle { f.phase = DictationPhase.IDLE }
        settle()
        sameBounds(resized, bounds("composerSlot"))
        compose.runOnIdle { f.width = 360.dp; f.fontScale = 1f }
        settle()
        sameBounds(original, bounds("composerSlot"))
        capture("resized-composer-restored.png")
    }
}
