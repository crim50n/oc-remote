package dev.minios.ocremote.files

import android.text.format.Formatter
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.FileNode
import dev.minios.ocremote.ui.screens.files.WorkspaceFileList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class WorkspaceFileListTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun compactRowsKeepFileMetadataAndSearchPathsAndDisableOpeningOffline() {
        val folder = FileNode("src", "src", "directory")
        val file = FileNode("generated.kt", "src/generated.kt", "file", size = 2_048, ignored = true)
        val connected = mutableStateOf(true)
        val showPath = mutableStateOf(false)
        val opened = mutableListOf<FileNode>()
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1f)) {
                MaterialTheme {
                    WorkspaceFileList(
                        nodes = listOf(folder, file),
                        grid = false,
                        connected = connected.value,
                        showPath = showPath.value,
                        onOpen = { opened += it },
                        thumbnail = { null },
                    )
                }
            }
        }

        entry(folder).assertHeightIsEqualTo(48.dp).performClick()
        val fileEntry = entry(file)
        val size = Formatter.formatShortFileSize(context, 2_048)
        fileEntry.assertHeightIsAtLeast(48.dp)
            .assertTextContains(size)
            .assert(SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                context.getString(R.string.workspace_ignored),
            ))
            .performClick()
        compose.onNodeWithText(file.path).assertDoesNotExist()
        compose.runOnIdle { showPath.value = true }
        fileEntry.assertTextContains(file.path).assertTextContains(size)

        compose.runOnIdle { connected.value = false }
        entry(folder).assertIsNotEnabled().performTouchInput { click() }
        fileEntry.assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(folder, file), opened) }
    }

    @Test fun gridFitsMoreColumnsWhenSpaceIsAvailable() {
        val folder = FileNode("assets", "assets", "directory")
        val image = FileNode("logo.png", "assets/logo.png", "file")
        val width = mutableStateOf(208.dp)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 1f)) {
                MaterialTheme {
                    Box(Modifier.width(width.value)) {
                        WorkspaceFileList(
                            nodes = listOf(folder, image),
                            grid = true,
                            connected = true,
                            showPath = false,
                            onOpen = {},
                            thumbnail = { null },
                        )
                    }
                }
            }
        }

        assertTrue(entry(folder).getUnclippedBoundsInRoot().bottom < entry(image).getUnclippedBoundsInRoot().top)
        compose.runOnIdle { width.value = 264.dp }
        assertEquals(entry(folder).getUnclippedBoundsInRoot().top, entry(image).getUnclippedBoundsInRoot().top)
    }

    private fun entry(node: FileNode) = compose.onNode(hasText(node.name) and hasClickAction())
}
