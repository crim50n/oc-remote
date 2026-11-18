package dev.minios.ocremote.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.ui.components.*
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Actual common indicators. No sockets, audio or server operations. */
class IndicatorFamiliesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun relatedMotionHasDistinctTaskConnectionAndLoadingFormsAcrossThemes() {
        compose.mainClock.autoAdvance = false
        val theme = mutableIntStateOf(0)
        compose.setContent { OpenCodeTheme(darkTheme = theme.intValue != 0, amoledDark = theme.intValue == 2) { Surface {
            Column(Modifier.width(320.dp).padding(20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Text("Работа агента / задачи")
                Box(Modifier.size(32.dp).testTag("task")) { ActivityIndicator(Modifier.fillMaxSize()) }
                Text("Подключение")
                Box(Modifier.size(32.dp).testTag("connection")) { ConnectionIndicator(Modifier.fillMaxSize()) }
                Text("Загрузка данных")
                Box(Modifier.size(32.dp).testTag("loading")) { LoadingIndicator(Modifier.fillMaxSize()) }
                LoadingLine()
                LinearProgressIndicator(progress = { 0.47f }, modifier = Modifier.fillMaxWidth().testTag("measured"))
                ServerConnectionBanner(connecting = true, onConnect = { error("Not clicked") })
            }
        } } }
        fun samples(tag: String): List<Int> {
            val image = compose.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().asAndroidBitmap()
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            return pixels.toList()
        }
        for (mode in 0..2) {
            compose.runOnIdle { theme.intValue = mode }
            compose.mainClock.advanceTimeBy(800); compose.waitForIdle()
            val work = samples("task"); val connection = samples("connection"); val loading = samples("loading")
            assertNotEquals("Connection is not the work waveform", work, connection)
            assertNotEquals("Loading is not connection", connection, loading)
            val measured = samples("measured")
            compose.mainClock.advanceTimeBy(700); compose.waitForIdle()
            assertNotEquals(work, samples("task"))
            assertNotEquals(connection, samples("connection"))
            assertNotEquals(loading, samples("loading"))
            assertEquals("Measured progress never uses a fictitious sweep", measured, samples("measured"))
            val dir = File(compose.activity.cacheDir, "ui-unification").also { it.mkdirs() }
            File(dir, "indicators-$mode.png").outputStream().use {
                compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }
}
