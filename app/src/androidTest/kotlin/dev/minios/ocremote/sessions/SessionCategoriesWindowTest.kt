package dev.minios.ocremote.sessions

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.SessionCategory
import dev.minios.ocremote.ui.screens.settings.SessionCategoriesDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SessionCategoriesWindowTest {
    @get:Rule val compose = createComposeRule()

    @Test fun closeAndAddStayPinnedWhileBackAndCancelOnlyLeaveTheEditor() {
        val visible = mutableStateOf(true)
        val categories = List(30) { SessionCategory("id-$it", "Fixture category $it", "blue", "tag") }
        val saved = mutableListOf<Pair<String?, String>>()
        compose.setContent {
            MaterialTheme {
                if (visible.value) SessionCategoriesDialog(
                    categories,
                    onSave = { id, name, _, _ -> saved += id to name },
                    onDelete = {},
                    onDismiss = { visible.value = false },
                )
            }
        }
        val close = compose.onNodeWithContentDescription(label(R.string.close))
        val add = action(R.string.settings_category_add)
        val initialClose = close.assertIsDisplayed().getUnclippedBoundsInRoot()
        val initialAdd = add.assertIsDisplayed().getUnclippedBoundsInRoot()
        val lastCategory = compose.onNodeWithText(categories.last().name)
        lastCategory.performScrollTo().assertIsDisplayed()
        assertEquals(initialClose, close.getUnclippedBoundsInRoot())
        assertEquals(initialAdd, add.getUnclippedBoundsInRoot())

        lastCategory.performClick()
        close.assertDoesNotExist()
        action(R.string.cancel).assertIsDisplayed()
        action(R.string.settings_category_save).assertIsDisplayed()
        Espresso.pressBack()
        close.assertIsDisplayed()
        add.performClick()
        val name = compose.onNodeWithText(label(R.string.settings_category_name))
        name.performTextReplacement("Discard me")
        action(R.string.cancel).assertIsDisplayed().performClick()
        close.assertIsDisplayed()
        compose.runOnIdle { assertTrue(saved.isEmpty()) }

        add.performClick()
        action(R.string.settings_category_save).assertIsNotEnabled()
        name.performTextReplacement("New category")
        action(R.string.settings_category_save).performClick()
        close.assertIsDisplayed().performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(null to "New category"), saved) }
    }

    private fun action(id: Int) = compose.onNode(hasText(label(id)) and hasClickAction())
    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)
}
