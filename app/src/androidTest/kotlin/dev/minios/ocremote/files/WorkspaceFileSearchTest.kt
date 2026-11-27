package dev.minios.ocremote.files

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.screens.files.WorkspaceFileSearch
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class WorkspaceFileSearchTest {
    @get:Rule val compose = createComposeRule()

    @Test fun searchScopeSwitchesOneFieldWithoutClearingItsQueryAndHonorsCapabilities() {
        val query = mutableStateOf("")
        val contents = mutableStateOf(false)
        val supported = mutableStateOf(true)
        val connected = mutableStateOf(true)
        val scopeChanges = mutableListOf<Pair<Boolean, String>>()
        compose.setContent {
            MaterialTheme {
                WorkspaceFileSearch(
                    query = query.value,
                    onQueryChange = { query.value = it },
                    contentSearchSupported = supported.value,
                    searchContents = contents.value,
                    onContentSearch = {
                        scopeChanges += it to query.value
                        contents.value = it
                    },
                    connected = connected.value,
                )
            }
        }

        compose.onAllNodes(hasSetTextAction()).assertCountEquals(1)
        val scope = compose.onNodeWithContentDescription(label(R.string.workspace_search_scope))
        val names = compose.onNodeWithContentDescription(label(R.string.workspace_search_files))
        val content = compose.onNodeWithContentDescription(label(R.string.workspace_search_contents))
        names.performTextReplacement("sample")
        scope.assert(scopeIs(R.string.workspace_search_scope_names)).performClick()
        option(R.string.workspace_search_scope_names).assertIsSelected()
        option(R.string.workspace_search_scope_contents).assertIsNotSelected().performClick()
        content.assertTextContains("sample").performImeAction()
        scope.assert(scopeIs(R.string.workspace_search_scope_contents))
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(1)
        scope.performClick()
        option(R.string.workspace_search_scope_names).performClick()
        names.assertTextContains("sample")

        compose.runOnIdle { connected.value = false }
        scope.assertIsNotEnabled()
        names.assertIsNotEnabled()
        compose.runOnIdle {
            connected.value = true
            supported.value = false
            assertEquals(listOf(true to "sample", false to "sample"), scopeChanges)
        }
        scope.assertDoesNotExist()
        names.assertIsEnabled().assertTextContains("sample")
    }

    private fun option(id: Int) = compose.onNode(hasText(label(id)) and hasAnyAncestor(isPopup()))

    private fun scopeIs(id: Int) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label(id))

    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)
}
