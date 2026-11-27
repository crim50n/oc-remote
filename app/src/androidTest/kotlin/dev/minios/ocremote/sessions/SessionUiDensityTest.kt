package dev.minios.ocremote.sessions

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.input.ImeAction
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.NativeHardwareKeys
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.SessionCategory
import dev.minios.ocremote.ui.screens.chat.TerminalRenameDialog
import dev.minios.ocremote.ui.screens.chat.TerminalRenameRequest
import dev.minios.ocremote.ui.screens.sessions.SessionCategoryPickerDialog
import dev.minios.ocremote.ui.screens.sessions.SessionRenameDialog
import dev.minios.ocremote.ui.screens.terminal.PersistentTerminalUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SessionUiDensityTest {
    @get:Rule val compose = createComposeRule()
    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    @Test fun sessionCategoryExposesSelectionOnTheEntireClickableChoice() {
        val category = SessionCategory("fixture", "Fixture category", "blue", "tag")
        val selected = mutableStateOf<String?>(null)
        compose.setContent {
            MaterialTheme {
                SessionCategoryPickerDialog(
                    categories = listOf(category) + (1..24).map { SessionCategory("extra-$it", "Category $it", "blue", "tag") },
                    selectedCategoryId = selected.value,
                    onSelect = { selected.value = it },
                    onSaveCategory = { _, _, _, _ -> error("Unexpected edit") },
                    onDeleteCategory = { error("Unexpected deletion") },
                    onDismiss = {},
                )
            }
        }
        val radio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        val noCategory = compose.onNode(hasText(label(R.string.session_category_none)) and radio)
        val choice = compose.onNode(hasText(category.name) and radio)
        compose.onNodeWithText(label(R.string.settings_session_categories)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.cancel)).assertIsDisplayed()
        noCategory.assertIsSelected()
        choice.assertIsNotSelected().performClick().assertIsSelected()
        noCategory.assertIsNotSelected().performClick().assertIsSelected()
        choice.assertIsNotSelected()
    }

    @Test fun sessionRenamePreservesTheDraftAndRejectsBlankBeforeKeyboardSubmit() {
        val initial = mutableStateOf("Original")
        val connected = mutableStateOf(true)
        val renamed = mutableListOf<String>()
        compose.setContent {
            MaterialTheme { SessionRenameDialog(initial.value, connected.value, onDismiss = {}, onRename = renamed::add) }
        }
        val field = compose.onNode(hasImeAction(ImeAction.Done) and hasText(label(R.string.session_rename_title)))
        val action = compose.onNodeWithText(label(R.string.session_rename_button))
        val keyboard = NativeHardwareKeys(compose, dialog = true)
        keyboard.focus(field)
        field.performTextReplacement("   ")
        action.assertIsNotEnabled()
        field.performImeAction()
        compose.runOnIdle { assertTrue(renamed.isEmpty()) }
        field.performTextReplacement("Draft rename")
        compose.runOnIdle {
            initial.value = "Remote title update"
            connected.value = false
        }
        action.assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.cancel)).assertIsEnabled()
        // Deliver a late editor action even though the disabled field cannot establish a new input session.
        field.assertIsNotEnabled()
        val lateAction = field.fetchSemanticsNode().config.let {
            if (SemanticsActions.OnImeAction in it) it[SemanticsActions.OnImeAction].action else null
        }
        compose.runOnIdle { lateAction?.invoke() }
        compose.runOnIdle { assertTrue(renamed.isEmpty()); connected.value = true }
        // Send Done for committed text; the synthetic action does not finish an IME composing span.
        keyboard.focus(field.assertTextContains("Draft rename"))
        action.assertIsEnabled()
        field.performImeAction()
        compose.runOnIdle { assertEquals(listOf("Draft rename"), renamed) }
    }

    @Test fun terminalResetIsSeparateFromSavingTheDraftAndHonorsTheBusyGate() {
        val working = mutableStateOf(false)
        val writes = mutableListOf<String?>()
        val request = TerminalRenameRequest("Original") { title, _ -> writes += title }
        compose.setContent {
            MaterialTheme {
                TerminalRenameDialog(request, PersistentTerminalUiState(working = working.value), connected = true) {}
            }
        }
        val save = compose.onNodeWithText(label(R.string.server_save))
        val reset = compose.onNodeWithText(label(R.string.persistent_title_reset))
        compose.onNode(hasSetTextAction() and hasText(label(R.string.persistent_name))).performTextReplacement("New title")
        compose.runOnIdle { working.value = true }
        reset.assertIsNotEnabled()
        save.assertIsNotEnabled()
        compose.runOnIdle { working.value = false }
        reset.performClick()
        save.performClick()
        compose.runOnIdle { assertEquals(listOf(null, "New title"), writes) }
    }
}
