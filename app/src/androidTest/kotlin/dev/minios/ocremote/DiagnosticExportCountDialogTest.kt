package dev.minios.ocremote

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.ui.screens.settings.DiagnosticExportLimitDialog
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DiagnosticExportCountDialogTest {
    @get:Rule val compose = createComposeRule()
    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    @Test fun customCountAndPresetsUseSameValidatedSave() {
        val saved = mutableListOf<Int>()
        compose.setContent { MaterialTheme { DiagnosticExportLimitDialog(100, saved::add, {}) } }
        val input = compose.onNode(hasSetTextAction())
        input.performTextReplacement("234")
        compose.onNodeWithText(label(R.string.server_save)).performClick()
        compose.runOnIdle { assertEquals(listOf(234), saved) }
        input.performTextReplacement("0")
        compose.onNodeWithText(label(R.string.server_save)).assertIsNotEnabled()
        input.performTextReplacement("1001")
        compose.onNodeWithText(label(R.string.server_save)).assertIsNotEnabled()
        compose.onNodeWithText("500").performClick()
        compose.onNodeWithText(label(R.string.server_save)).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(234, 500), saved) }
    }

    @Test fun cancellationDoesNotSaveEditedCount() {
        var saved = false
        var dismissed = false
        compose.setContent { MaterialTheme { DiagnosticExportLimitDialog(137, { saved = true }, { dismissed = true }) } }
        compose.onNode(hasSetTextAction()).assertTextContains("137").performTextReplacement("42")
        compose.onNodeWithText(label(R.string.cancel)).performClick()
        compose.runOnIdle { assertTrue(dismissed); assertFalse(saved) }
    }
}
