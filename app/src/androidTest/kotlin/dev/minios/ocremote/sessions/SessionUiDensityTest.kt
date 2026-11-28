package dev.minios.ocremote.sessions

import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.NativeHardwareKeys
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.SessionCategory
import dev.minios.ocremote.ui.screens.chat.TerminalRenameDialog
import dev.minios.ocremote.ui.screens.chat.TerminalRenameRequest
import dev.minios.ocremote.ui.screens.sessions.OpenProjectPickerLayout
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

    @Test fun shortProjectPickerScrollsToResultsWithoutCoveringThemWithActions() {
        var selected = 0
        var dismissed = 0
        var creating = 0
        compose.setContent {
            MaterialTheme {
                OpenProjectPickerLayout(
                    modifier = Modifier.size(280.dp, 144.dp),
                    listState = rememberLazyListState(),
                    onDismiss = { dismissed++ },
                    onCreateFolder = { creating++ },
                    search = { Box(Modifier.fillMaxWidth().height(56.dp)) { Text("Fixture search") } },
                    breadcrumb = { Box(Modifier.fillMaxWidth().height(48.dp)) { Text("Fixture breadcrumb") } },
                ) {
                    item { TextButton(onClick = { selected++ }) { Text("Fixture directory") } }
                }
            }
        }
        val results = compose.onNodeWithTag("openProjectResults")
        val close = compose.onNodeWithContentDescription(label(R.string.close))
        val create = compose.onNodeWithContentDescription(label(R.string.sessions_create_folder))
        val before = close.assertIsDisplayed().getUnclippedBoundsInRoot()
        results.performScrollToNode(hasText("Fixture directory"))
        compose.onNodeWithText("Fixture directory").assertIsDisplayed().performClick()
        assertTrue(before.top >= results.getUnclippedBoundsInRoot().bottom)
        assertEquals(before, close.getUnclippedBoundsInRoot())
        create.assertIsDisplayed().performClick()
        close.performClick()
        compose.runOnIdle { assertEquals(listOf(1, 1, 1), listOf(selected, dismissed, creating)) }
    }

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
        var dismissals = 0
        var onRenameSuccess: (() -> Unit)? = null
        val request = TerminalRenameRequest("Original") { title, done -> writes += title; onRenameSuccess = done }
        compose.setContent {
            MaterialTheme {
                TerminalRenameDialog(request, PersistentTerminalUiState(working = working.value), connected = true) { dismissals++ }
            }
        }
        val save = compose.onNodeWithText(label(R.string.server_save))
        val reset = compose.onNodeWithText(label(R.string.persistent_title_reset))
        val cancel = compose.onNodeWithText(label(R.string.cancel))
        val keys = NativeHardwareKeys(compose, dialog = true)
        compose.onNode(hasSetTextAction() and hasText(label(R.string.persistent_name))).performTextReplacement("New title")
        compose.runOnIdle { working.value = true }
        reset.assertIsNotEnabled()
        save.assertIsNotEnabled()
        cancel.assertIsNotEnabled()
        keys.hideIme()
        keys.send(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN)
        keys.send(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_UP)
        compose.runOnIdle { assertEquals(0, dismissals); assertTrue(writes.isEmpty()) }
        compose.runOnIdle { working.value = false }
        reset.performClick()
        save.performClick()
        cancel.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(null, "New title"), writes); assertEquals(1, dismissals); working.value = true }
        cancel.assertIsNotEnabled()
        // Acknowledged rename closes before the manager clears `working`.
        compose.runOnIdle { requireNotNull(onRenameSuccess).invoke(); assertEquals(2, dismissals) }
    }
}
