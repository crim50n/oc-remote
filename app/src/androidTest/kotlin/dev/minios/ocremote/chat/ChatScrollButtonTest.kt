package dev.minios.ocremote.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.ui.components.LocalAmoledTheme
import dev.minios.ocremote.ui.screens.chat.ChatScrollToBottomButton
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatScrollButtonTest {
    @get:Rule val compose = createComposeRule()

    @Test fun noBackgroundShowsBetweenOutlineAndBlackFace() {
        compose.setContent {
            CompositionLocalProvider(LocalAmoledTheme provides true) {
                Box(Modifier.size(80.dp).background(Color.Magenta).testTag("backdrop"), Alignment.Center) {
                    ChatScrollToBottomButton(onClick = {})
                }
            }
        }
        val image = compose.onNodeWithTag("backdrop").captureToImage().asAndroidBitmap()
        try {
            val y = image.height / 2
            val backdrop = image.getPixel(0, y)
            val pixels = (0 until image.width * 2 / 5).map { image.getPixel(it, y) }.dropWhile { it == backdrop }
            assertTrue("Expected an outline followed by opaque black, with no gap",
                pixels.isNotEmpty() && pixels.first() != android.graphics.Color.BLACK &&
                    pixels.last() == android.graphics.Color.BLACK && backdrop !in pixels)
        } finally {
            image.recycle()
        }
    }
}
