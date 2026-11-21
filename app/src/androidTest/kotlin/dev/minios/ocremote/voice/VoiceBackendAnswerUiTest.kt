package dev.minios.ocremote.voice

import android.graphics.Bitmap
import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.VoiceBackendAnswerDisplay
import dev.minios.ocremote.data.voice.VoiceTranscriptMessage
import dev.minios.ocremote.data.voice.VoiceTranscriptRole
import dev.minios.ocremote.ui.screens.server.VoiceCallSurface
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.VoiceSetupState
import dev.minios.ocremote.ui.screens.server.VoiceTranscriptMessages
import dev.minios.ocremote.ui.screens.server.VoiceUiState
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Locale

class VoiceBackendAnswerUiTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val labels get() = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
        setLocale(Locale.forLanguageTag("ru-RU"))
    })
    private val messages = listOf(
        VoiceTranscriptMessage(1, VoiceTranscriptRole.USER, "Проверь исходный код."),
        VoiceTranscriptMessage(2, VoiceTranscriptRole.ASSISTANT, "Код проверен. Замечаний нет."),
        VoiceTranscriptMessage(3, VoiceTranscriptRole.USER, "И проверь тесты."),
        VoiceTranscriptMessage(4, VoiceTranscriptRole.ASSISTANT, "Проверки пройдены."),
    )

    private fun answer(id: String, requestMessageId: Long?, text: String) = VoiceBackendAnswerDisplay(
        requestId = id, modelLabel = "GPT-6.1 Sol", requestText = when (id) {
            "second" -> "И проверь тесты."
            "unpaired" -> "Проверь конфигурацию сборки."
            else -> "Проверь исходный код."
        }, text = text, requestMessageId = requestMessageId,
    )

    @Composable
    private fun RussianVoiceTheme(dark: Boolean, fontScale: Float = 1f, content: @Composable () -> Unit) {
        val host = LocalContext.current
        val configuration = LocalConfiguration.current
        val localized = remember(host, configuration) {
            host.createConfigurationContext(Configuration(configuration).apply { setLocale(Locale.forLanguageTag("ru-RU")) })
        }
        CompositionLocalProvider(LocalContext provides localized,
            LocalConfiguration provides localized.resources.configuration,
            LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
            OpenCodeTheme(darkTheme = dark) { content() }
        }
    }

    private fun capture(name: String) {
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        try {
            val dir = File(context.cacheDir, "voice-backend-ui").also { it.mkdirs() }
            File(dir, name).outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { image.recycle() }
    }

    @Test fun answersStayOptInAttributedIndependentlyExpandableAndCopyExactText() {
        val enabled = mutableStateOf(false)
        val dark = mutableStateOf(false)
        val displayedMessages = mutableStateOf(messages)
        val raw = "  **Exact backend answer**\n\n`code`\n"
        // Completion order differs from request order; placement must retain the original user anchors.
        val answers = listOf(answer("second", 3, "Second backend answer."), answer("first", 1, raw),
            answer("unpaired", null, "Результат без исходного сообщения в транскрипте."))
        lateinit var clipboard: ClipboardManager
        compose.setContent {
            clipboard = LocalClipboardManager.current
            RussianVoiceTheme(dark = dark.value) {
                Surface {
                    Column(Modifier.width(360.dp).height(640.dp)
                        .verticalScroll(rememberScrollState()).padding(12.dp)) {
                        VoiceTranscriptMessages(displayedMessages.value, backendAnswers = answers,
                            showBackendAnswers = enabled.value)
                    }
                }
            }
        }
        compose.onNodeWithTag("voiceBackendAnswer-first", true).assertDoesNotExist()
        compose.onNodeWithText("Код проверен. Замечаний нет.").assertIsDisplayed()
        compose.runOnIdle { enabled.value = true }
        compose.onNodeWithTag("voiceBackendAnswer-first", true)
            .assert(!hasAnyAncestor(hasTestTag("voiceTranscriptMessage-2")))
        compose.onNodeWithTag("voiceBackendAnswer-second", true)
            .assert(!hasAnyAncestor(hasTestTag("voiceTranscriptMessage-4")))
        compose.onNodeWithTag("voiceBackendAnswer-unpaired", true)
            .assert(!hasAnyAncestor(hasTestTag("voiceTranscriptMessage-4")))
            .assert(!hasAnyAncestor(hasTestTag("voiceTranscriptMessage-2")))
        val supplemental = compose.onNodeWithTag("voiceBackendAnswer-first", true).getUnclippedBoundsInRoot()
        val originalReply = compose.onNodeWithTag("voiceTranscriptMessage-2").getUnclippedBoundsInRoot()
        val nextRequest = compose.onNodeWithTag("voiceTranscriptMessage-3").getUnclippedBoundsInRoot()
        assertTrue("An answer stays after its original request group despite reversed completion",
            supplemental.top >= originalReply.bottom && supplemental.bottom <= nextRequest.top)
        assertEquals("The secondary card aligns with the conversation", originalReply.left, supplemental.left)
        assertEquals(originalReply.right, supplemental.right)
        compose.onNodeWithTag("voiceBackendAnswerToggle-first", true)
            .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        compose.onNodeWithTag("voiceBackendAnswerCopy-first", true)
            .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        compose.onNodeWithTag("voiceBackendAnswerRequest-first", true).assertDoesNotExist()
        compose.onNodeWithTag("voiceBackendAnswerRequest-second", true).assertDoesNotExist()
        val second = compose.onNodeWithTag("voiceBackendAnswer-second", true).getUnclippedBoundsInRoot()
        val secondReply = compose.onNodeWithTag("voiceTranscriptMessage-4").getUnclippedBoundsInRoot()
        assertTrue(second.top >= secondReply.bottom)
        compose.onNodeWithText(labels.getString(R.string.voice_backend_answer_request, "Проверь конфигурацию сборки."), true,
            useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("voiceBackendAnswerBody-first", true).assertDoesNotExist()
        compose.onNodeWithTag("voiceBackendAnswerBody-second", true).assertDoesNotExist()
        capture("answer-light-collapsed.png")

        compose.onNodeWithTag("voiceBackendAnswerToggle-first", true).performScrollTo().performClick()
        compose.onNodeWithTag("voiceBackendAnswerBody-first", true).assertExists()
        compose.onNodeWithTag("voiceBackendAnswerBody-second", true).assertDoesNotExist()
        val requestFooter = compose.onNodeWithTag("voiceBackendAnswerRequest-first", true)
            .assertIsDisplayed().getUnclippedBoundsInRoot()
        val finalCode = compose.onNodeWithText("code", substring = true, useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        assertTrue("The repeated request follows the full answer", requestFooter.top >= finalCode.bottom)
        compose.onNodeWithTag("voiceBackendAnswerToggle-first", true).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, labels.getString(R.string.chat_collapse)))
        capture("answer-light-expanded.png")
        compose.runOnIdle { dark.value = true }
        compose.waitForIdle()
        capture("answer-dark-expanded.png")
        compose.runOnIdle { dark.value = false }
        compose.waitForIdle()
        compose.onNodeWithTag("voiceBackendAnswerCopy-first", true).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(raw, clipboard.getText()?.text) }
        compose.onNodeWithTag("voiceBackendAnswerBody-first", true).assertExists()
        compose.onNodeWithTag("voiceBackendAnswerToggle-first", true).performClick()
        compose.onNodeWithTag("voiceBackendAnswerBody-first", true).assertDoesNotExist()
        compose.onNodeWithTag("voiceBackendAnswerRequest-first", true).assertDoesNotExist()
        compose.runOnIdle { enabled.value = false }
        compose.onNodeWithTag("voiceBackendAnswer-first", true).assertDoesNotExist()
        compose.onNodeWithTag("voiceBackendAnswer-unpaired", true).assertDoesNotExist()
        compose.onNodeWithText("Код проверен. Замечаний нет.").assertExists()
        compose.runOnIdle { displayedMessages.value = emptyList(); enabled.value = true }
        compose.onNodeWithTag("voiceBackendAnswer-unpaired", true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("voiceBackendAnswer-first", true).assertExists()
        compose.onNodeWithTag("voiceBackendAnswerRequest-first", true).assertExists()
        compose.onAllNodesWithText(labels.getString(R.string.voice_transcript_assistant)).assertCountEquals(0)
        compose.onNodeWithTag("voiceBackendAnswerToggle-unpaired", true).performClick()
        val unknownBody = compose.onNodeWithTag("voiceBackendAnswerBody-unpaired", true)
            .assertIsDisplayed().getUnclippedBoundsInRoot()
        val unknownRequest = compose.onNodeWithTag("voiceBackendAnswerRequest-unpaired", true)
            .getUnclippedBoundsInRoot()
        assertTrue("An unanchored answer keeps its request before the result", unknownRequest.bottom <= unknownBody.top)
    }

    @Test fun expandedLongAnswerUsesSharedMarkdownAndLargeTextInDarkTheme() {
        val longModel = "GPT-6.1 Sol · OpenAI · профиль для анализа большого проекта"
        val result = """
            ## Проверка исходного кода

            Выбранная сессия и её черновик сохранены. Изменения готовы к проверке.

            | Проверка | Результат |
            | --- | --- |
            | Сборка | Пройдена |
            | Выделение | Сохранено |

            ```kotlin
            val result = session.awaitFinalAnswer()
            println(result)
            ```

            **Следующий шаг:** открыть новую сборку и проверить результат.
        """.trimIndent() + "\n\n" + (1..8).joinToString("\n\n") {
            "Раздел $it. Здесь доступен полный ответ текстовой модели, дополняющий голосовую реплику."
        } + "\n\nКонец ответа текстовой модели."
        compose.setContent {
            RussianVoiceTheme(dark = true, fontScale = 1.4f) {
                Surface {
                    Column(Modifier.width(360.dp).height(640.dp)
                        .verticalScroll(rememberScrollState()).padding(12.dp)) {
                        VoiceTranscriptMessages(messages.take(2), fontSize = "large",
                            backendAnswers = listOf(answer("long", 1, result).copy(modelLabel = longModel)),
                            showBackendAnswers = true)
                    }
                }
            }
        }
        val toggle = compose.onNodeWithTag("voiceBackendAnswerToggle-long", true)
            .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        val copy = compose.onNodeWithTag("voiceBackendAnswerCopy-long", true)
            .assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        assertTrue("Long labels must leave separate action space",
            toggle.getUnclippedBoundsInRoot().right <= copy.getUnclippedBoundsInRoot().left)
        compose.onNodeWithTag("voiceBackendAnswerRequest-long", true).assertDoesNotExist()
        toggle.performScrollTo().performClick()
        val body = compose.onNodeWithTag("voiceBackendAnswerBody-long", true).assertExists()
        assertEquals("The answer begins directly under its header", toggle.getUnclippedBoundsInRoot().bottom.value,
            body.getUnclippedBoundsInRoot().top.value, 0.5f)
        val modelLayouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(longModel, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(modelLayouts) }
        assertTrue("The long model name wraps", modelLayouts.single().lineCount > 1)
        assertFalse("The expanded model name remains fully readable", modelLayouts.single().hasVisualOverflow)
        capture("answer-dark-expanded-large.png")
        val ending = compose.onNodeWithText("Конец ответа текстовой модели.", useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("The original request stays after the complete Markdown answer",
            compose.onNodeWithTag("voiceBackendAnswerRequest-long", true).getUnclippedBoundsInRoot().top >= ending.bottom)
        compose.onNodeWithTag("voiceBackendAnswerCopy-long", true).performScrollTo().assertIsDisplayed()
    }

    @Test fun expandingOlderAnswerWhileRequestIsPendingKeepsReadingPositionUntilNextSend() {
        val longResult = (1..30).joinToString("\n\n") { "Section $it. Read the complete verified backend result." }
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.ACTIVE, selected = "gpt-live-1",
            transcript = messages, backendAnswers = listOf(answer("older", 1, longResult)),
            textSending = true, textSentCount = 1))
        compose.setContent {
            OpenCodeTheme(darkTheme = true) {
                Box(Modifier.size(360.dp, 720.dp)) {
                    VoiceCallSurface(state.value, VoiceSetupState(), readingAutoHide = false, showBackendAnswers = true)
                }
            }
        }
        compose.onNodeWithTag("voiceOrbPosition").performClick()
        compose.waitForIdle()
        val viewport = compose.onNodeWithTag("voiceTranscriptViewport")
        fun axis() = viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val before = axis().value()
        compose.onNodeWithTag("voiceBackendAnswerRequest-older", true).assertDoesNotExist()
        compose.onNodeWithTag("voiceBackendAnswerToggle-older", true)
            .assertHeightIsAtLeast(48.dp).performClick()
        compose.waitForIdle()
        assertTrue("Expanded text must exceed the viewport", axis().maxValue() > before + 100f)
        assertEquals("A pending request must not force the reader to the bottom", before, axis().value(), 1f)
        compose.runOnIdle { state.value = state.value.copy(textSentCount = 2) }
        compose.waitUntil(5_000) { kotlin.math.abs(axis().maxValue() - axis().value()) < 1f }
    }
}
