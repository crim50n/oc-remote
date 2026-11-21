package dev.minios.ocremote

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.mikepenz.markdown.m3.Markdown
import dev.minios.ocremote.ui.components.rememberInteractiveMarkdownLinks
import dev.minios.ocremote.ui.screens.chat.MarkdownContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class MarkdownFileLinkTest {
    @get:Rule val compose = createComposeRule()

    @Test fun inlineApkPathOpensAsServerFile() {
        val path = "app/build/outputs/apk/debug/app-debug.apk"
        var opened: String? = null
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) { opened = uri }
                }) {
                    SelectionContainer {
                        Markdown("APK: `$path`", annotator = rememberInteractiveMarkdownLinks())
                    }
                }
            }
        }
        compose.onNodeWithText(path, substring = true).performClick()
        compose.runOnIdle { assertEquals(path, opened) }
    }

    @Test fun fileLinksUseCurrentDestinationInsideSelectableMarkdown() {
        val markdown = mutableStateOf("[Report](file:///tmp/first.pdf)")
        val opened = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) { opened += uri }
                }) {
                    SelectionContainer {
                        Markdown(markdown.value, annotator = rememberInteractiveMarkdownLinks())
                    }
                }
            }
        }
        compose.onNodeWithText("Report").performClick()
        compose.runOnIdle { markdown.value = "[Report](file:///tmp/second.pdf#L12)" }
        compose.onNodeWithText("Report").performClick()
        compose.runOnIdle {
            assertEquals(listOf("file:///tmp/first.pdf", "file:///tmp/second.pdf#L12"), opened)
        }
    }

    @Test fun unscopedAnswersKeepServerPathsPlainAndWebLinksInteractive() {
        val allowServerFiles = mutableStateOf(false)
        val opened = mutableListOf<String>()
        val source = "`src/Main.kt`\n\n[Source](file:///tmp/Main.kt)\n\n[Reference][file]\n\n" +
            "<file:///tmp/auto.kt>\n\n[Docs](https://example.com/docs)\n\n[file]: file:///tmp/Referenced.kt"
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) { opened += uri }
                }) {
                    MarkdownContent(source, MaterialTheme.colorScheme.onSurface, isUser = false,
                        allowServerFileLinks = allowServerFiles.value)
                }
            }
        }
        // The standard inline-code renderer pads the visible code span with spaces.
        compose.onNodeWithText("src/Main.kt", substring = true).performTouchInput { click() }
        compose.onNodeWithText("Source").performTouchInput { click() }
        compose.onNodeWithText("Reference").performTouchInput { click() }
        compose.onNodeWithText("file:///tmp/auto.kt").performTouchInput { click() }
        compose.runOnIdle { assertEquals(emptyList<String>(), opened) }
        compose.onNodeWithText("Docs").performClick()
        compose.runOnIdle {
            assertEquals(listOf("https://example.com/docs"), opened)
            allowServerFiles.value = true
        }
        compose.onNodeWithText("Source").performClick()
        compose.runOnIdle { assertEquals(listOf("https://example.com/docs", "file:///tmp/Main.kt"), opened) }
    }
}
