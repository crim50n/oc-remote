package dev.minios.ocremote.voice

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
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
import dev.minios.ocremote.data.voice.VoiceBackendAnswerDisplay
import dev.minios.ocremote.data.voice.VoiceTranscriptMessage
import dev.minios.ocremote.data.voice.VoiceTranscriptOrigin
import dev.minios.ocremote.data.voice.VoiceTranscriptRole
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.screens.server.VoiceCallSurface
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.VoiceSetupState
import dev.minios.ocremote.ui.screens.server.VoiceUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Synthetic transcript input only; no media or network. */
class VoiceTranscriptReaderTest {
    @get:Rule val compose = createComposeRule()

    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)
    private fun turn(id: Long) = VoiceTranscriptMessage(id,
        if (id % 2 == 1L) VoiceTranscriptRole.USER else VoiceTranscriptRole.ASSISTANT, "Turn $id")

    @Test fun liveReaderKeepsTheSameTurnThroughEditsEvictionBackAndReopen() {
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.ACTIVE, callGeneration = 1,
            transcript = (1L..48L).map(::turn), textDraft = "Still not sent"))
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(360.dp, 540.dp)) {
                    VoiceCallSurface(state.value, VoiceSetupState(sessionTitle = "Project session"))
                }
            }
        }
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        val open = compose.onNodeWithTag("voiceReadTranscript")
        open.assertTextEquals(label(R.string.voice_read_transcript)).assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithTag("voiceCompactCallPanel").assertDoesNotExist()
        compose.onNodeWithTag("voiceTextInput").assertDoesNotExist()
        val list = compose.onNodeWithTag("voiceTranscriptReaderList")
        val back = compose.onNodeWithTag("voiceTranscriptBack")
        back.assertContentDescriptionEquals(label(R.string.back)).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText(label(R.string.voice_call_transcript))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertIsDisplayed()
        compose.onNodeWithText("Project session").assertIsDisplayed()
        compose.onNodeWithTag("voiceTranscriptMessage-1").assertIsDisplayed()
        list.performScrollToIndex(17)
        val anchor = compose.onNodeWithTag("voiceTranscriptMessage-18").assertIsDisplayed()
        val originalTop = anchor.getUnclippedBoundsInRoot().top

        compose.runOnIdle {
            state.value = state.value.copy(transcript = state.value.transcript.drop(4).map {
                if (it.id == 9L) it.copy(text = "Earlier final update\n".repeat(12)) else it
            } + turn(49))
        }
        assertEquals(originalTop, anchor.assertIsDisplayed().getUnclippedBoundsInRoot().top)
        back.performClick()
        compose.onNodeWithTag("voiceTranscriptReader").assertDoesNotExist()
        compose.onNodeWithTag("voiceCompactOpenConversation").assertIsOn()
        compose.onNodeWithTag("voiceTextInput").assertTextContains("Still not sent")
        compose.runOnIdle {
            state.value = state.value.copy(transcript = state.value.transcript.drop(2) + turn(50))
        }
        open.performClick()
        assertEquals(originalTop, anchor.assertIsDisplayed().getUnclippedBoundsInRoot().top)
        compose.onNodeWithTag("voiceTranscriptLatest").assertContentDescriptionEquals(label(R.string.voice_transcript_latest))
            .assertIsEnabled().assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithTag("voiceTranscriptMessage-50").assertIsDisplayed()
        compose.onNodeWithTag("voiceTranscriptLatest").assertIsNotEnabled()
    }

    @Test fun retainedTextOpensInShortLargeTextLayoutAndLatestReachesEndOfAnOversizedTurn() {
        val longText = (1..60).joinToString("\n") { "A long answer, line $it." }
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.IDLE, callGeneration = 1,
            transcript = listOf(turn(1), turn(2).copy(text = longText))))
        var starts = 0
        var ends = 0
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalSettingsDesktopLayout provides true,
                    LocalDensity provides Density(LocalDensity.current.density, fontScale = 1.4f),
                ) {
                    Box(Modifier.size(320.dp, 220.dp)) {
                        VoiceCallSurface(state.value, VoiceSetupState(), canStart = true, attempted = true,
                            onStart = { starts++ }, onEnd = { ends++ })
                    }
                }
            }
        }
        compose.onNodeWithTag("voiceReadTranscript").assertIsDisplayed().performClick()
        val list = compose.onNodeWithTag("voiceTranscriptReaderList")
        list.assertIsDisplayed().assertHeightIsAtLeast(120.dp)
        compose.onNodeWithTag("voiceTranscriptMessage-1").assertIsDisplayed()
        compose.onNodeWithTag("voiceTranscriptLatest").performClick().assertIsNotEnabled()
        val last = compose.onNodeWithTag("voiceTranscriptMessage-2").assertIsDisplayed()
        assertTrue(last.getUnclippedBoundsInRoot().bottom <= list.getUnclippedBoundsInRoot().bottom)
        compose.runOnIdle {
            state.value = state.value.copy(callGeneration = 2, phase = VoicePhase.CONNECTING, transcript = emptyList())
        }
        compose.onNodeWithTag("voiceTranscriptReader").assertDoesNotExist()
        compose.onNodeWithTag("voiceReadTranscript").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, starts)
            assertEquals(0, ends)
        }
    }

    @Test fun readerSharesRoleFilteringTypedRepliesAndOptInBackendContext() {
        val hidden = turn(2).copy(text = "Internal assistant response", origin = VoiceTranscriptOrigin.TEXT)
        val state = mutableStateOf(VoiceUiState(phase = VoicePhase.ACTIVE, transcript = listOf(hidden)))
        val showBackend = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                Box(Modifier.size(360.dp, 540.dp)) {
                    VoiceCallSurface(state.value, VoiceSetupState(), showBackendAnswers = showBackend.value)
                }
            }
        }
        compose.onNodeWithTag("voiceReadTranscript").assertDoesNotExist()
        compose.runOnIdle {
            state.value = state.value.copy(
                transcript = listOf(turn(1).copy(origin = VoiceTranscriptOrigin.TEXT), hidden, turn(3), turn(4)),
                backendAnswers = listOf(
                    VoiceBackendAnswerDisplay("typed", "Model A", "Turn 1", "Typed answer", 1, replyInText = true),
                    VoiceBackendAnswerDisplay("supplement", "Model B", "Turn 3", "Optional detail", 3),
                ),
            )
        }
        val open = compose.onNodeWithTag("voiceReadTranscript")
        open.performClick()
        compose.onNodeWithTag("voiceTranscriptMessage-2").assertDoesNotExist()
        val original = compose.onNodeWithTag("voiceTranscriptMessage-1").assertIsDisplayed()
        val reply = compose.onNodeWithTag("voiceTextReply-typed").assertIsDisplayed()
        reply.assertTextContains("Typed answer").assertTextContains(label(R.string.voice_transcript_assistant))
        assertTrue(original.getUnclippedBoundsInRoot().bottom <= reply.getUnclippedBoundsInRoot().top)
        compose.onNodeWithTag("voiceBackendAnswer-supplement").assertDoesNotExist()
        compose.runOnIdle { showBackend.value = true }
        val expand = compose.onNodeWithTag("voiceBackendAnswerToggle-supplement", useUnmergedTree = true)
        expand.assertIsDisplayed().performClick()
        compose.onNodeWithText("Optional detail", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("voiceBackendAnswer-typed").assertDoesNotExist()
        compose.onNodeWithTag("voiceTranscriptBack").performClick()
        open.performClick()
        compose.onNodeWithText("Optional detail", useUnmergedTree = true).assertIsDisplayed()
    }
}
