package dev.minios.ocremote.voice

import android.graphics.Bitmap
import java.io.File
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.voice.*
import dev.minios.ocremote.ui.screens.server.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class VoiceTranscriptRoleUiTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    @Test fun separateLabelsAndAlignmentRemainCorrectWhileStreamingAndReplacingFinalText() {
        val messages = mutableStateOf(listOf(VoiceTranscriptMessage(1, VoiceTranscriptRole.USER, "Inspect this"),
            VoiceTranscriptMessage(2, VoiceTranscriptRole.ASSISTANT, "Reading the session.")))
        compose.setContent { MaterialTheme { Surface { VoiceTranscriptMessages(messages.value) } } }
        compose.onNodeWithText(context.getString(R.string.voice_transcript_user)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.voice_transcript_assistant)).assertIsDisplayed()
        val user = compose.onNodeWithTag("voiceTranscriptMessage-1").getUnclippedBoundsInRoot()
        val assistant = compose.onNodeWithTag("voiceTranscriptMessage-2").getUnclippedBoundsInRoot()
        assertEquals("Same full-width bubble alignment as the session UI", user.left, assistant.left)
        assertTrue(user.bottom <= assistant.top)
        compose.runOnIdle { messages.value = messages.value.map { if (it.id == 1L) it.copy(text = "Inspect this session.") else it } }
        compose.onNodeWithText("Inspect this").assertDoesNotExist()
        compose.onNodeWithText("Inspect this session.").assertIsDisplayed()
        compose.onAllNodesWithTag("voiceTranscriptMessage-1").assertCountEquals(1)
        compose.onAllNodesWithText(context.getString(R.string.voice_transcript_user)).assertCountEquals(1)
    }
    @Test fun realCallSurfaceOverlaysOrbOnRoleMessagesWithoutRedundantStatus() {
        compose.mainClock.autoAdvance = false
        val messages = listOf(
            VoiceTranscriptMessage(1, VoiceTranscriptRole.USER, "Расскажи о текущей сессии."),
            VoiceTranscriptMessage(2, VoiceTranscriptRole.ASSISTANT, "Это работа над Android-клиентом OC Remote. Настраиваем голосовую модель и отдельного текстового помощника."),
            VoiceTranscriptMessage(3, VoiceTranscriptRole.USER, "Попроси агента проверить тесты, не меняя файлы."),
            VoiceTranscriptMessage(4, VoiceTranscriptRole.ASSISTANT, "Передаю запрос выбранному помощнику."))
        val setup = VoiceSetupState(sessionTitle = "OC Remote", preferredModel = "gpt-live-1",
            launch = VoiceSessionLaunch("server", "session", "/repo", null, 1, 1))
        compose.setContent { MaterialTheme(colorScheme = darkColorScheme()) {
            VoiceCallSurface(VoiceUiState(phase = VoicePhase.ACTIVE, selected = "gpt-live-1", transcript = messages), setup)
        } }
        compose.mainClock.advanceTimeBy(32)
        compose.onNodeWithTag("voiceOrbPosition").performClick()
        compose.mainClock.advanceTimeBy(600)
        compose.onAllNodesWithText(context.getString(R.string.voice_transcript_user)).assertCountEquals(2)
        compose.onNodeWithTag("voiceCallStatus").assertDoesNotExist()
        val orb = compose.onNodeWithTag("voiceCallOrb", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val list = compose.onNodeWithTag("voiceTranscriptViewport")
        val scroll = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        if (scroll.value() > 0f) {
            list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, -scroll.value())) }
            compose.mainClock.advanceTimeBy(600)
        }
        assertEquals(0f, list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value(), 0.5f)
        val viewport = list.getUnclippedBoundsInRoot()
        val first = compose.onNodeWithTag("voiceTranscriptMessage-1").getUnclippedBoundsInRoot()
        assertTrue("The transcript extends behind the orb", viewport.top <= orb.top && viewport.bottom > orb.bottom &&
            viewport.left < orb.left && viewport.right > orb.right)
        assertTrue("The first role message starts above the floating orb", first.top < orb.top)
        assertTrue("Role messages continue behind the orb", messages.any { message ->
            val bubble = compose.onNodeWithTag("voiceTranscriptMessage-${message.id}").getUnclippedBoundsInRoot()
            bubble.top < orb.bottom && bubble.bottom > orb.top && bubble.left < orb.left && bubble.right > orb.right
        })
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(context.cacheDir, "voice-settings-verification").also { it.mkdirs() }
        File(dir, "call-transcript-roles.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
