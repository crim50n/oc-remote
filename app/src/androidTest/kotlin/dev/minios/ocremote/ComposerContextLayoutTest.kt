package dev.minios.ocremote

import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.AgentInfo
import dev.minios.ocremote.ui.screens.chat.ChatInputBar
import dev.minios.ocremote.ui.screens.chat.ContextUsageDetails
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Production composer under a real Android IME, with no server or speech recognizer. */
class ComposerContextLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun longModelYieldsToFullContextTargetInLtrAndRtlAndSettingsWrapWithImeOpen() {
        compose.activityRule.scenario.onActivity {
            it.enableEdgeToEdge()
            it.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        var width by mutableStateOf(344.dp)
        var shortViewport by mutableStateOf(false)
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var draft by mutableStateOf(TextFieldValue(""))
        var modelClicks = 0
        var selectedAgent by mutableStateOf("build")
        val agents = listOf(AgentInfo("build"), AgentInfo("plan"))
        val label = "نموذج البرمجة المتقدم ذو الاسم الطويل للغاية لاختبار المساحة المتاحة"
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 1.8f),
                LocalLayoutDirection provides direction,
            ) {
                MaterialTheme {
                    // Cap the usable space, not the space that still has to contain the entire IME.
                    // In the normal case ChatInputBar handles the real insets itself.
                    val insets = if (shortViewport) Modifier.navigationBarsPadding().imePadding() else Modifier
                    Box(Modifier.fillMaxSize().then(insets), contentAlignment = Alignment.BottomCenter) {
                        Box(
                            Modifier.width(width)
                                .then(if (shortViewport) Modifier.heightIn(max = 102.dp) else Modifier)
                                .testTag("composer-fixture"),
                        ) {
                            ChatInputBar(
                                textFieldValue = draft,
                                onTextFieldValueChange = { draft = it },
                                onSend = { fail("Checking settings must not send") },
                                onStop = {},
                                isSending = false,
                                modelLabel = label,
                                selectedProviderId = "openai",
                                onModelClick = { modelClicks++ },
                                agents = agents,
                                selectedAgent = selectedAgent,
                                onAgentSelect = { selectedAgent = it },
                                contextWindow = 1000,
                                lastContextTokens = 430,
                                contextUsage = ContextUsageDetails(input = 430),
                            )
                        }
                    }
                }
            }
        }

        val field = compose.onNodeWithTag("chat-composer-field")
        val contextLabel = compose.activity.getString(R.string.chat_context_details)
        val context = compose.onNode(hasContentDescription(contextLabel) and hasClickAction())
        val ring = compose.onNodeWithTag("chat-composer-context-ring", useUnmergedTree = true)
        val model = compose.onNodeWithTag("chat-composer-model")
        val modelText = compose.onNodeWithText(label, useUnmergedTree = true)
        val attach = compose.onNodeWithTag("chat-composer-attach")
        val mic = compose.onNodeWithTag("chat-composer-dictation")
        val send = compose.onNodeWithContentDescription(compose.activity.getString(R.string.chat_send))
        val agent = compose.onNodeWithText("Build")
        val decor = compose.activity.window.decorView
        fun imeTop(): Int? = compose.runOnUiThread {
            val insets = ViewCompat.getRootWindowInsets(decor) ?: return@runOnUiThread null
            val type = WindowInsetsCompat.Type.ime()
            if (insets.isVisible(type)) decor.height - insets.getInsets(type).bottom else null
        }
        val density = compose.activity.resources.displayMetrics.density
        fun capture(label: String) {
            if (InstrumentationRegistry.getArguments().getString("captureFollowupUi") != "true") return
            val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            try {
                File(compose.activity.cacheDir, "followup-composer-context-$label.png").outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                bitmap.recycle()
            }
        }
        fun bounds(node: SemanticsNodeInteraction): Rect = node.assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        fun assertSquare(node: SemanticsNodeInteraction, sizeDp: Int): Rect = bounds(node).also {
            assertEquals(sizeDp * density, it.width, 1f)
            assertEquals(sizeDp * density, it.height, 1f)
        }
        fun assertContext() {
            val contextBounds = assertSquare(context, 48)
            val ringBounds = assertSquare(ring, 27)
            assertEquals(contextBounds.center.x, ringBounds.center.x, 1f)
            assertEquals(contextBounds.center.y, ringBounds.center.y, 1f)
            val viewport = bounds(compose.onNodeWithTag("composer-fixture"))
            assertTrue(contextBounds.left >= viewport.left && contextBounds.right <= viewport.right)
            assertTrue(contextBounds.bottom <= checkNotNull(imeTop()) + 1)
            assertTrue(bounds(send).bottom <= checkNotNull(imeTop()) + 1)
        }

        context.assertDoesNotExist()
        field.performTouchInput { click() }
        field.assertIsFocused()
        compose.waitUntil(10_000) { imeTop() != null }
        field.performTextInput("مسودة")
        val originalDraft = compose.runOnIdle { draft }

        assertContext()
        assertEquals(bounds(attach).center.y, bounds(context).center.y, 1f)
        assertTrue(bounds(attach).right <= bounds(agent).left)
        assertTrue(bounds(agent).right <= bounds(model).left)
        assertTrue(bounds(model).right <= bounds(context).left)
        assertTrue(bounds(context).right <= bounds(mic).left)
        val layouts = mutableListOf<TextLayoutResult>()
        modelText.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        assertTrue("Long model must ellipsize before a control is clipped", layouts.single().isLineEllipsized(0))
        capture("ltr-ime")

        compose.runOnIdle { direction = LayoutDirection.Rtl }
        field.assertIsFocused()
        assertContext()
        assertEquals(bounds(attach).center.y, bounds(context).center.y, 1f)
        assertTrue(bounds(attach).left >= bounds(agent).right)
        assertTrue(bounds(agent).left >= bounds(model).right)
        assertTrue(bounds(model).left >= bounds(context).right)
        assertTrue(bounds(context).left >= bounds(mic).right)

        compose.runOnIdle { width = 240.dp }
        field.assertIsFocused()
        assertContext()
        val settings = bounds(compose.onNodeWithTag("chat-composer-settings"))
        assertEquals(2 * density, settings.top - bounds(field).bottom, 1f)
        assertEquals(2 * density, bounds(attach).top - settings.bottom, 1f)
        assertEquals(bounds(field).right, bounds(attach).right, 1f)
        assertEquals(bounds(attach).center.y, bounds(send).center.y, 1f)
        assertTrue(bounds(model).left >= bounds(context).right)
        capture("rtl-wrapped-ime")
        compose.runOnIdle { shortViewport = true }
        field.assertIsFocused()
        val shortBounds = bounds(compose.onNodeWithTag("composer-fixture"))
        assertEquals(102 * density, shortBounds.height, 1f)
        assertEquals(checkNotNull(imeTop()).toFloat(), shortBounds.bottom, 1f)
        assertTrue("The focused editor must retain visible height", bounds(field).height > 0f)
        context.performScrollTo()
        assertSquare(context, 48)
        send.performScrollTo()
        assertSquare(send, 48)
        assertSquare(attach, 48)
        assertSquare(mic, 48)
        assertTrue(bounds(send).bottom <= checkNotNull(imeTop()) + 1)
        field.performScrollTo().assertIsFocused().assertIsDisplayed()
        compose.runOnIdle { assertEquals(originalDraft, draft) }
        compose.runOnIdle { shortViewport = false }
        model.performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(1, modelClicks)
            assertEquals(originalDraft, draft)
        }
        agent.performTouchInput { click() }
        compose.runOnIdle { assertEquals("plan", selectedAgent) }

        // A corner lies outside both the visual ring and the previous circular clip.
        context.performTouchInput { click(Offset(2f, 2f)) }
        compose.onNodeWithText(contextLabel).assertIsDisplayed()
    }
}
