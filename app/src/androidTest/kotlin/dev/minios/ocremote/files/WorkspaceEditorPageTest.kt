package dev.minios.ocremote.files

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.screens.files.*
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException

/** Real editor/controller in the activity window. Writes are held in memory, never sent to a server. */
class WorkspaceEditorPageTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val target = WorkspaceFileEditTarget(WorkspaceFileEditLocation("server", 1, "/repo", null), "/repo/PROJECTS.md")
    private val context = WorkspaceFileEditContext(target.location, 1)
    private val preview = WorkspaceFileEditPreview(target, 1, "PROJECTS.md", "# Original\nText")

    private fun screenshot(name: String) {
        val dir = File(compose.activity.cacheDir, "ui-unification").also { it.mkdirs() }
        File(dir, name).outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun pageSavesExactDraftOnceAndOnlyReturnsAfterAcknowledgement() {
        val release = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        var publications = 0
        lateinit var controller: WorkspaceFileEditorController
        compose.setContent {
            val scope = rememberCoroutineScope()
            controller = remember { WorkspaceFileEditorController(scope, { context }, { preview }, { true },
                write = { _, text -> writes += text; release.await() }, publishSavedPreview = { publications++ }, logFailure = { throw it }) }
            val state by controller.state.collectAsState()
            LaunchedEffect(Unit) { controller.open() }
            LaunchedEffect(state.draft?.savedSubmission) { controller.closeSavedEditor() }
            OpenCodeTheme {
                if (state.draft != null) WorkspaceFileEditorSurface(state, true,
                    onWordWrap = {}, onEdit = controller::edit, onRecover = controller::recoverDraft,
                    onSave = controller::save, onClose = controller::close)
                else Text("FILE_PREVIEW")
            }
        }
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithTag("workspaceEditorPage").assertIsDisplayed()
        compose.onNodeWithText("FILE_PREVIEW").assertDoesNotExist()
        val exact = "# Проекты\n/fixture-workspace/projects/\nline 3"
        compose.onNodeWithTag("workspaceEditorText").performTextReplacement(exact)
        compose.onNodeWithTag("workspaceEditorSave").performClick()
        compose.onNodeWithTag("workspaceEditorSave").assertIsNotEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(exact), writes); assertEquals(0, publications) }
        compose.onNodeWithTag("workspaceEditorPage").assertIsDisplayed()
        compose.runOnIdle { release.complete(Unit) }
        compose.onNodeWithText("FILE_PREVIEW").assertIsDisplayed()
        compose.onNodeWithTag("workspaceEditorPage").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, publications); assertEquals(1, writes.size) }
    }

    @Test fun failedSaveAndBackKeepDraftWhileRetryIsExplicitAndOfflineSaveIsDisabled() {
        var fail = true
        var errors = 0
        var writes = 0
        val connected = mutableStateOf(true)
        lateinit var controller: WorkspaceFileEditorController
        compose.setContent {
            val scope = rememberCoroutineScope()
            controller = remember { WorkspaceFileEditorController(scope, { context.takeIf { connected.value } },
                { preview }, { true }, write = { _, _ -> writes++; if (fail) throw IOException("fixture") },
                publishSavedPreview = {}, logFailure = { errors++ }) }
            val state by controller.state.collectAsState()
            LaunchedEffect(Unit) { controller.open() }
            OpenCodeTheme(darkTheme = true) {
                if (state.draft != null) WorkspaceFileEditorSurface(state, connected.value,
                    onWordWrap = {}, onEdit = controller::edit, onRecover = controller::recoverDraft,
                    onSave = controller::save, onClose = controller::close)
                else Text("FILE_PREVIEW")
            }
        }
        compose.onNodeWithTag("workspaceEditorText").performTextReplacement("Unsent draft")
        compose.onNodeWithTag("workspaceEditorSave").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.workspace_file_save_failed)).assertIsDisplayed()
        compose.onNodeWithTag("workspaceEditorText").assertTextEquals("Unsent draft")
        compose.runOnIdle { assertEquals(1, errors); assertEquals(1, writes); connected.value = false }
        compose.onNodeWithTag("workspaceEditorSave").assertIsNotEnabled()
        compose.onNodeWithTag("workspaceEditorText").performTextReplacement("Offline draft")
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.back)).performClick()
        compose.onNodeWithText("FILE_PREVIEW").assertIsDisplayed()
        compose.runOnIdle { connected.value = true; controller.open() }
        compose.onNodeWithTag("workspaceEditorText").assertTextEquals("Offline draft")
        compose.runOnIdle { fail = false }
        compose.onNodeWithTag("workspaceEditorSave").performClick()
        compose.runOnIdle { assertEquals(2, writes); assertEquals(WorkspaceFileSaveStatus.SUCCESS, controller.state.value.draft?.saveStatus) }
    }

    @Test fun shortMainWindowKeepsSaveReachableAndTheCaretInTheEditorViewport() {
        val mode = mutableIntStateOf(0)
        val connected = mutableStateOf(true)
        val wrap = mutableStateOf(true)
        val desktop = mutableStateOf(false)
        lateinit var controller: WorkspaceFileEditorController
        compose.setContent {
            val scope = rememberCoroutineScope()
            controller = remember { WorkspaceFileEditorController(scope, { context }, { preview }, { true },
                write = { _, _ -> error("No save requested") }, publishSavedPreview = {}, logFailure = {}) }
            val state by controller.state.collectAsState()
            LaunchedEffect(Unit) { controller.open() }
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, 1.3f),
                LocalSettingsDesktopLayout provides desktop.value,
            ) {
                OpenCodeTheme(darkTheme = mode.intValue != 0, amoledDark = mode.intValue == 2) {
                    Box(Modifier.size(320.dp, 440.dp).testTag("editorWindow")) {
                        WorkspaceFileEditorSurface(state, connected.value, wordWrap = wrap.value,
                            onWordWrap = { wrap.value = it }, onEdit = controller::edit, onRecover = controller::recoverDraft,
                            onSave = controller::save, onClose = controller::close)
                    }
                }
            }
        }
        val text = (1..180).joinToString("\n") { "Строка $it: /fixture-workspace/projects/example" }
        compose.onNodeWithTag("workspaceEditorText").performTextReplacement(text)
        compose.onNodeWithTag("workspaceEditorText").performTextInput("\nLAST LINE")
        for (theme in 0..2) {
            compose.runOnIdle { mode.intValue = theme }
            compose.onNode(isDialog()).assertDoesNotExist()
            val fieldNode = compose.onNodeWithTag("workspaceEditorText")
            val window = compose.onNodeWithTag("editorWindow").fetchSemanticsNode().boundsInRoot
            // Raw text bounds legitimately extend above the viewport after scrolling 180 lines.
            // Check the clipped viewport AND the actual final caret, not the unscrolled document.
            val input = fieldNode.fetchSemanticsNode().boundsInRoot
            val save = compose.onNodeWithTag("workspaceEditorSave").fetchSemanticsNode().boundsInRoot
            screenshot("editor-theme-$theme.png")
            assertTrue("Phone Save must stay below the viewport: $save / $input", save.top >= input.bottom)
            assertTrue("Save stays inside the page: $save / $window", save.bottom <= window.bottom)
            assertTrue("Viewport stays inside the page: $input / $window", input.bottom <= window.bottom)
            val layouts = mutableListOf<TextLayoutResult>()
            fieldNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val caret = layouts.single().getCursorRect(layouts.single().layoutInput.text.length)
            val raw = fieldNode.getUnclippedBoundsInRoot()
            val density = compose.activity.resources.displayMetrics.density
            val caretTop = raw.top.value * density + caret.top
            val caretBottom = raw.top.value * density + caret.bottom
            assertTrue("Final caret must be visible: $caretTop..$caretBottom / $input",
                caretTop >= input.top - 2f && caretBottom <= input.bottom + 2f)
            compose.onNodeWithTag("workspaceEditorSave").assertIsDisplayed().assertIsEnabled()
        }
        compose.runOnIdle { assertEquals(text + "\nLAST LINE", controller.state.value.draft?.text) }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.workspace_word_wrap)).performClick()
        compose.onNodeWithTag("workspaceEditorText").performTextInput(" + ".repeat(120))
        compose.onNodeWithTag("workspaceEditorSave").assertIsDisplayed()
        compose.runOnIdle { desktop.value = true }
        val desktopSave = compose.onNodeWithTag("workspaceEditorSave").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val desktopInput = compose.onNodeWithTag("workspaceEditorText").fetchSemanticsNode().boundsInRoot
        assertTrue("Desktop Save remains in the toolbar", desktopSave.bottom <= desktopInput.top)
        compose.onAllNodesWithTag("workspaceEditorSave").assertCountEquals(1)
        compose.runOnIdle { assertTrue(controller.state.value.draft!!.text.endsWith(" + ".repeat(120))) }
    }
}
