package dev.minios.ocremote.chat

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.screens.chat.ImagePreviewDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatImagePreviewPlacementTest {
    @get:Rule val compose = createComposeRule()

    @Test fun phoneActionsReserveAFooterOutsideTheImage() = exerciseViewer(desktop = false)

    @Test fun desktopActionsRemainAtTheTopOfTheViewer() = exerciseViewer(desktop = true)

    private fun exerciseViewer(desktop: Boolean) {
        val visible = mutableStateOf(true)
        val canSave = mutableStateOf(true)
        val image = ColorDrawable(Color.MAGENTA)
        var saves = 0
        var closes = 0
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSettingsDesktopLayout provides desktop) {
                    if (visible.value) ImagePreviewDialog(
                        imageModel = image,
                        contentDescription = "Fixture image",
                        onDismiss = { closes++; visible.value = false },
                        onSave = if (canSave.value) ({ saves++ }) else null,
                    )
                }
            }
        }
        val closeMatcher = hasContentDescription(label(R.string.close))
        val close = compose.onNode(closeMatcher).assertIsDisplayed()
        val save = compose.onNodeWithContentDescription(label(R.string.chat_save_image)).assertIsDisplayed()
        val viewport = compose.onNodeWithContentDescription("Fixture image").getUnclippedBoundsInRoot()
        compose.onAllNodes(closeMatcher).assertCountEquals(1)
        for (action in listOf(close, save)) {
            val bounds = action.getUnclippedBoundsInRoot()
            if (desktop) assertTrue(bounds.bottom < (viewport.top + viewport.bottom) / 2f)
            else assertTrue(bounds.top >= viewport.bottom)
        }

        save.performClick()
        close.assertIsDisplayed()
        compose.runOnIdle { canSave.value = false }
        save.assertDoesNotExist()
        close.assertIsDisplayed().performClick()
        close.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, saves)
            assertEquals(1, closes)
        }
    }

    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)
}
