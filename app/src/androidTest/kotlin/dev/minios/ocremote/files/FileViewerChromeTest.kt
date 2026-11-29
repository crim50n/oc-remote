package dev.minios.ocremote.files

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.screens.files.FileViewMode
import dev.minios.ocremote.ui.screens.files.FileViewerChrome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class FileViewerChromeTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fileActions = listOf(
        R.string.workspace_edit_file, R.string.workspace_open_in_another_app, R.string.workspace_download_file,
    )

    @Test fun longFilenameAt280DpAndLargeFontCanBeRevealedAndMirrorsControls() {
        val name = "Report-OC-Remote-Android-2026-11-21-full-debug-workspace-file-viewer-accessibility-final.txt"
        val rtl = mutableStateOf(false)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, 1.6f),
                LocalLayoutDirection provides if (rtl.value) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                DesktopChromeFixture {
                    Column(Modifier.width(280.dp)) {
                        FileViewerChrome(name, false, FileViewMode.SOURCE, false, false, false,
                            onWordWrap = {}, onMode = {}, onBack = {}, onFolder = {}, onEdit = {},
                            onOpenExternally = {}, onDownload = {}, moreMenu = {})
                    }
                }
            }
        }
        fun checkRows(rtlLayout: Boolean) {
            val title = compose.onNodeWithContentDescription(name).assertIsDisplayed()
            val shownTitle = title.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            assertTrue(shownTitle, shownTitle.startsWith("Rep") && shownTitle.contains("…") && shownTitle.endsWith(".txt"))
            title.assertHasClickAction()
            val titleBounds = title.getUnclippedBoundsInRoot()
            val back = button(R.string.back).assertIsDisplayed().getUnclippedBoundsInRoot()
            val eye = button(R.string.workspace_view_mode).assertIsDisplayed().getUnclippedBoundsInRoot()
            val more = button(R.string.more_options).assertIsDisplayed().getUnclippedBoundsInRoot()
            val titleRow = listOf(back, titleBounds, eye, more)
            titleRow.zipWithNext().forEach { (a, b) ->
                assertTrue(if (rtlLayout) b.right <= a.left else a.right <= b.left)
            }
            assertEquals(back.top, eye.top)
            assertEquals(eye.top, more.top)
            button(R.string.workspace_parent_directory).assertDoesNotExist()
            val slots = fileActions.map { button(it).assertIsDisplayed().getUnclippedBoundsInRoot() }
            assertTrue(maxOf(titleBounds.bottom, back.bottom) <= slots.first().top)
            (listOf(back, eye, more) + slots).forEach {
                val width = it.right - it.left
                val height = it.bottom - it.top
                assertTrue("$width x $height", width >= 47.5.dp && height >= 47.5.dp)
            }
            slots.zipWithNext().forEach { (a, b) ->
                assertEquals(a.top, b.top)
                assertTrue(if (rtlLayout) b.right <= a.left else a.right <= b.left)
            }
        }
        checkRows(false)
        compose.runOnIdle { rtl.value = true }
        checkRows(true)
        compose.onNodeWithContentDescription(name).performClick()
        val dialog = hasAnyAncestor(isDialog())
        compose.onNode(hasText(name) and dialog).assertIsDisplayed()
        val dialogText = compose.onAllNodes(dialog and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text))
            .fetchSemanticsNodes().flatMap { it.config[SemanticsProperties.Text] }.map { it.text }
        assertEquals(setOf(name, context.getString(R.string.close)), dialogText.toSet())
        compose.onNode(hasText(context.getString(R.string.close)) and dialog).performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test fun titleWrapsWhenNeededWithoutMovingTheActionStrip() {
        val name = mutableStateOf("LICENSE")
        val apk = "OC-Remote-full-debug-androidTest.apk"
        compose.setContent {
            DesktopChromeFixture {
                Column(Modifier.width(280.dp)) {
                    FileViewerChrome(name.value,
                        false, FileViewMode.SOURCE, false, false, false,
                        onWordWrap = if (name.value == apk) null else ({}), onMode = {}, onBack = {}, onFolder = {},
                        onEdit = null, onOpenExternally = {}, onDownload = {}, moreMenu = {})
                }
            }
        }
        fun assertTitle(expected: String, lines: Int) {
            val result = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(expected).assertIsDisplayed().assertHasNoClickAction()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(result)) }
            assertEquals(lines, result.single().lineCount)
            assertTrue(!result.single().hasVisualOverflow)
        }
        val persistentControls = listOf(R.string.back, R.string.more_options) + fileActions
        val slots = persistentControls.map { button(it).assertIsDisplayed().getUnclippedBoundsInRoot() }
        assertTitle("LICENSE", 1)
        button(R.string.workspace_view_mode).assertIsDisplayed().assertIsEnabled()
        compose.runOnIdle { name.value = apk }
        assertTitle(apk, 2)
        assertEquals(slots, persistentControls.map { button(it).assertIsDisplayed().getUnclippedBoundsInRoot() })
        button(R.string.workspace_view_mode).assertDoesNotExist()
    }

    @Test fun phoneHasNoHeaderStripAndEyeOnlyAppearsWithViewOptions() {
        val wrapAvailable = mutableStateOf(false)
        val previewAvailable = mutableStateOf(false)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, 1f),
                LocalLayoutDirection provides LayoutDirection.Ltr,
                LocalSettingsDesktopLayout provides false,
            ) {
                MaterialTheme {
                    Column(Modifier.width(280.dp)) {
                        FileViewerChrome("README.md", true, FileViewMode.SOURCE, previewAvailable.value, false, false,
                            onWordWrap = if (wrapAvailable.value) ({}) else null, onMode = {}, onBack = {},
                            onFolder = {}, onEdit = {}, onOpenExternally = {}, onDownload = {}, moreMenu = {})
                    }
                }
            }
        }
        val back = button(R.string.back).assertIsDisplayed().getUnclippedBoundsInRoot()
        val more = button(R.string.more_options).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(back.top, more.top)
        val progressTop = loadingEdge().assertIsDisplayed().getUnclippedBoundsInRoot().top
        assertTrue("Loading feedback should sit directly below the header", progressTop - back.bottom in 0.dp..12.dp)
        (fileActions + R.string.workspace_parent_directory).forEach { button(it).assertDoesNotExist() }

        val eye = button(R.string.workspace_view_mode)
        eye.assertDoesNotExist()
        fun assertEyeBesideMore() {
            val bounds = eye.assertIsDisplayed().assertIsEnabled().getUnclippedBoundsInRoot()
            assertEquals(more.top, bounds.top)
            assertTrue(bounds.right <= more.left)
            assertEquals(more, button(R.string.more_options).getUnclippedBoundsInRoot())
            assertEquals(progressTop, loadingEdge().getUnclippedBoundsInRoot().top)
        }
        compose.runOnIdle { wrapAvailable.value = true }
        assertEyeBesideMore()
        compose.runOnIdle {
            wrapAvailable.value = false
            previewAvailable.value = true
        }
        assertEyeBesideMore()
        compose.runOnIdle { previewAvailable.value = false }
        eye.assertDoesNotExist()
    }

    @Test fun abbreviatedFilenameKeepsGraphemeBoundariesInRtl() {
        val name = "تقرير-אב-" + "👩🏽‍💻".repeat(32) + "-جد.pdf"
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                DesktopChromeFixture {
                    Column(Modifier.width(280.dp)) {
                        FileViewerChrome(name, false, FileViewMode.SOURCE, false, false, false,
                            onWordWrap = {}, onMode = {}, onBack = {}, onFolder = {}, onEdit = null,
                            onOpenExternally = {}, onDownload = {}, moreMenu = {})
                    }
                }
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithContentDescription(name).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val shown = layouts.single().layoutInput.text.text
        assertTrue(shown, shown.contains('…') && shown.endsWith(".pdf"))
        val head = shown.substringBefore('…')
        val tail = shown.substringAfter('…')
        val boundaries = android.icu.text.BreakIterator.getCharacterInstance().apply { setText(name) }
        assertTrue(name.startsWith(head) && boundaries.isBoundary(head.length))
        assertTrue(name.endsWith(tail) && boundaries.isBoundary(name.length - tail.length))
    }

    @Test fun menuSelectionAndProgressKeepSlotsAndDispatchExistingActions() {
        val wrap = mutableStateOf(false)
        val loading = mutableStateOf(false)
        val mode = mutableStateOf(FileViewMode.PREVIEW)
        val actionsCalled = mutableListOf<String>()
        compose.setContent {
            DesktopChromeFixture {
                FileViewerChrome("readme.md", loading.value, mode.value, true, true, wrap.value,
                    onWordWrap = { wrap.value = !wrap.value; actionsCalled += "wrap" },
                    onMode = { mode.value = it; actionsCalled += it.name },
                    onBack = { actionsCalled += "back" },
                    onFolder = { actionsCalled += "folder" },
                    onEdit = if (!loading.value) ({ actionsCalled += "edit" }) else null,
                    onOpenExternally = if (!loading.value) ({ actionsCalled += "open" }) else null,
                    onDownload = if (!loading.value) ({ actionsCalled += "download" }) else null,
                ) {
                    AppDropdownMenuItem(text = { Text(context.getString(R.string.downloads_title)) },
                        onClick = { actionsCalled += "downloads" })
                }
            }
        }
        val positions = fileActions.map { button(it).getUnclippedBoundsInRoot() }
        button(R.string.workspace_view_mode).performClick()
        text(R.string.workspace_word_wrap).assertIsOff().performClick()
        button(R.string.workspace_view_mode).performClick()
        text(R.string.workspace_word_wrap).assertIsOn()
        text(R.string.workspace_show_source).assertDoesNotExist()
        text(R.string.workspace_show_preview).assertIsOn().performClick()
        button(R.string.workspace_view_mode).performClick()
        text(R.string.workspace_show_preview).assertIsOff()
        text(R.string.workspace_show_diff).performClick()
        button(R.string.workspace_view_mode).performClick()
        text(R.string.workspace_show_diff).assertIsOn()
        text(R.string.workspace_show_preview).performClick()
        compose.runOnIdle { loading.value = true }
        val progress = loadingEdge().assertIsDisplayed()
        assertTrue(progress.getUnclippedBoundsInRoot().top >= positions.last().bottom)
        assertEquals(positions, fileActions.map { button(it).getUnclippedBoundsInRoot() })
        fileActions.forEach { button(it).assertIsDisplayed().assertIsNotEnabled() }
        compose.runOnIdle { loading.value = false }
        progress.assertDoesNotExist()
        assertEquals(positions, fileActions.map { button(it).getUnclippedBoundsInRoot() })
        button(R.string.workspace_parent_directory).assertDoesNotExist()
        val parent = text(R.string.workspace_parent_directory)
        parent.assertDoesNotExist()
        button(R.string.more_options).performClick()
        parent.assertIsDisplayed().assertIsEnabled().performClick()
        parent.assertDoesNotExist()
        button(R.string.workspace_edit_file).performClick()
        button(R.string.workspace_open_in_another_app).performClick()
        button(R.string.workspace_download_file).performClick()
        button(R.string.more_options).performClick()
        text(R.string.downloads_title).performClick()
        button(R.string.back).performClick()
        compose.runOnIdle {
            assertEquals(listOf("wrap", "SOURCE", "DIFF", "PREVIEW", "folder", "edit", "open", "download", "downloads", "back"),
                actionsCalled)
        }
    }

    private fun button(id: Int) = compose.onNodeWithContentDescription(context.getString(id))
    private fun text(id: Int) = compose.onNodeWithText(context.getString(id))
    private fun loadingEdge() = compose.onNode(SemanticsMatcher.expectValue(
        SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate,
    ))

    @Composable
    private fun DesktopChromeFixture(content: @Composable () -> Unit) {
        CompositionLocalProvider(LocalSettingsDesktopLayout provides true) {
            MaterialTheme(content = content)
        }
    }
}
