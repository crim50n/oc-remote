package dev.minios.ocremote.voice

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceAudioLevels
import dev.minios.ocremote.ui.screens.server.VoiceCallOrb
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** Synthetic telemetry at floating and compact sizes; no microphone, network, or account. */
class VoiceOrbModesAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private data class Example(val label: Int, val assistant: Float = 0f, val muted: Boolean = false, val standby: Boolean = false)

    @Test fun primaryStatesAreReadableAtBothSizesAndAllThemes() {
        val theme = mutableIntStateOf(0)
        val examples = listOf(
            Example(R.string.voice_listening_short),
            Example(R.string.voice_speaking_short, assistant = 0.78f),
            Example(R.string.voice_muted, muted = true),
            Example(R.string.voice_standby_short, standby = true),
        )
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenCodeTheme(darkTheme = theme.intValue != 0, amoledDark = theme.intValue == 2) {
                Column(Modifier.background(MaterialTheme.colorScheme.surface).padding(8.dp).testTag("voiceModeMatrix"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (side in listOf(88, 56)) {
                        for (row in examples.withIndex().toList().chunked(if (side == 88) 2 else 4)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                row.forEach { (index, example) ->
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Box(Modifier.size(side.dp).testTag("dial-$side-$index")) {
                                            VoiceCallOrb(VoicePhase.ACTIVE, example.muted, Modifier.fillMaxSize(),
                                                levels = VoiceAudioLevels(assistant = example.assistant), standby = example.standby)
                                        }
                                        if (side == 88) Text(stringResource(example.label),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurface, maxLines = 2,
                                            modifier = Modifier.size(width = side.dp, height = 36.dp))
                                    }
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            "Mic" to VoiceAudioLevels(user = 0.65f),
                            "Assistant" to VoiceAudioLevels(assistant = 0.65f),
                            "Both" to VoiceAudioLevels(user = 0.65f, assistant = 0.65f),
                        ).forEach { (label, levels) ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                VoiceCallOrb(VoicePhase.ACTIVE, false, Modifier.size(88.dp), levels = levels)
                                Text(label, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }

        val output = File(compose.activity.cacheDir, "voice-activity-visual").also { it.mkdirs() }
        listOf("light", "dark", "amoled").forEachIndexed { index, name ->
            compose.runOnIdle { theme.intValue = index }
            compose.mainClock.advanceTimeBy(420)
            compose.waitForIdle()
            val image = compose.onNodeWithTag("voiceModeMatrix").captureToImage().asAndroidBitmap()
            File(output, "state-matrix-$name.png").outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            val silentTags = listOf(88, 56).flatMap { side -> listOf("dial-$side-2", "dial-$side-3") }
            val firstFrames = silentTags.associateWith { orbFrame(it) }
            compose.mainClock.advanceTimeBy(330)
            compose.waitForIdle()
            for (tag in silentTags) {
                assertTrue("$name: $tag keeps ambient motion even with no measured audio",
                    !orbFrame(tag).sameAs(firstFrames.getValue(tag)))
            }
            for (side in listOf(88, 56)) {
                val shapes = examples.indices.map { glyphMask("dial-$side-$it") }
                assertTrue("$name at $side dp: every glyph must contrast with its orb",
                    shapes.all { mask -> mask.count { it } >= 14 })
                assertEquals("$name at $side dp: listening, speaking and mute have distinct glyphs",
                    3, shapes.take(3).toSet().size)
                // Different tints can push partially covered edge pixels across the ink threshold.
                val standby = shapes[3]
                fun overlap(other: List<Boolean>): Float =
                    standby.indices.count { standby[it] && other[it] }.toFloat() /
                        standby.indices.count { standby[it] || other[it] }
                val micOverlap = overlap(shapes[0])
                assertTrue("$name at $side dp: standby keeps the microphone glyph (overlap $micOverlap)",
                    micOverlap >= 0.70f && micOverlap > overlap(shapes[1]) && micOverlap > overlap(shapes[2]))
            }
        }
    }

    private fun orbFrame(tag: String): Bitmap =
        compose.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().asAndroidBitmap()

    @Test fun shortPausesKeepTheWaveformInsteadOfFlashingTheMicrophone() {
        val level = mutableStateOf(0f)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenCodeTheme(darkTheme = true) {
                Box(Modifier.size(88.dp).testTag("pause-orb")) {
                    VoiceCallOrb(VoicePhase.ACTIVE, false, Modifier.fillMaxSize(),
                        levels = VoiceAudioLevels(assistant = level.value))
                }
            }
        }
        val mic = glyphMask("pause-orb")
        compose.runOnIdle { level.value = 0.8f }
        compose.mainClock.advanceTimeBy(350)
        assertTrue(glyphMask("pause-orb") != mic)
        compose.runOnIdle { level.value = 0f }
        compose.mainClock.advanceTimeBy(350)
        assertTrue("A short pause must not show the microphone", glyphMask("pause-orb") != mic)
        compose.mainClock.advanceTimeBy(380)
        assertEquals("Sustained silence restores the microphone", mic, glyphMask("pause-orb"))
    }

    private fun glyphMask(tag: String): List<Boolean> {
        val pixels = compose.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().toPixelMap()
        val body = pixels[pixels.width / 4, pixels.height / 2].luminance()
        return buildList {
            // Stay well inside the orbit: this checks the ink of each central glyph, not the ring/tint.
            for (y in 17..33) for (x in 17..33) {
                add(abs(pixels[pixels.width * x / 50, pixels.height * y / 50].luminance() - body) >= 0.24f)
            }
        }
    }
}
