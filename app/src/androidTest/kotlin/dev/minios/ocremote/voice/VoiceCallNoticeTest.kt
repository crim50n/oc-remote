package dev.minios.ocremote.voice

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.voice.VoiceTextProblem
import dev.minios.ocremote.ui.screens.server.VoiceCallSurface
import dev.minios.ocremote.ui.screens.server.VoiceCodingProblem
import dev.minios.ocremote.ui.screens.server.VoicePhase
import dev.minios.ocremote.ui.screens.server.VoiceSessionLaunch
import dev.minios.ocremote.ui.screens.server.VoiceSetupState
import dev.minios.ocremote.ui.screens.server.VoiceUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Locale

/** Actual call UI with synthetic state: no microphone, provider or session mutation. */
class VoiceCallNoticeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var originalConfiguration: Configuration? = null

    // A platform dialog also reads its Activity resources. Restore them after every method.
    @Suppress("DEPRECATION")
    @Before fun useRussianActivityResources() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val resources = compose.activity.resources
            originalConfiguration = Configuration(resources.configuration)
            val localized = Configuration(resources.configuration).apply {
                setLocale(Locale.forLanguageTag("ru"))
                fontScale = 1.3f
            }
            resources.updateConfiguration(localized, resources.displayMetrics)
        }
    }

    @Suppress("DEPRECATION")
    @After fun restoreActivityResources() {
        originalConfiguration?.let { original ->
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                compose.activity.resources.updateConfiguration(original, compose.activity.resources.displayMetrics)
            }
        }
    }
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val setup = VoiceSetupState(sessionTitle = "Calling session",
        launch = VoiceSessionLaunch("a", "ses_a", "/repo", null, 1, 0,
            sessionCreatedAt = 10, sessionProjectId = "project-a"),
        preferencesLoaded = true, preferredModel = "gpt-live-1")
    private val configuration get() = Configuration(context.resources.configuration).apply {
        setLocale(Locale.forLanguageTag("ru"))
        fontScale = 1.3f
    }
    private fun label(id: Int) = context.createConfigurationContext(configuration).getString(id)
    private fun capture(node: SemanticsNodeInteraction, name: String) {
        val dir = File(context.cacheDir, "voice-ui-verification").also { it.mkdirs() }
        File(dir, name).outputStream().use {
            assertTrue(node.captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun ambiguousReplyHasOneCompactNoticeAndCompleteDetailsWithoutReconnectAdvice() {
        val dark = mutableStateOf(false)
        var opens = 0
        var starts = 0
        var settings = 0
        compose.setContent {
            val config = configuration
            CompositionLocalProvider(LocalContext provides context.createConfigurationContext(config),
                LocalConfiguration provides config,
                LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                MaterialTheme(colorScheme = if (dark.value) darkColorScheme() else lightColorScheme()) {
                    Box(Modifier.size(360.dp, 480.dp)) {
                        VoiceCallSurface(VoiceUiState(selected = "gpt-live-1", phase = VoicePhase.IDLE,
                            codingProblem = VoiceCodingProblem.REPLY_UNCERTAIN, textProblem = VoiceTextProblem.FAILED),
                            setup, attempted = true, onOpenSession = { opens++ }, onStart = { starts++ },
                            onSetup = { settings++ })
                    }
                }
            }
        }
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            val theme = if (isDark) "dark" else "light"
            val row = compose.onNodeWithTag("voiceCallErrorSummary")
            row.assertIsDisplayed().assertHasClickAction().assertHeightIsAtLeast(48.dp)
            val bounds = row.getUnclippedBoundsInRoot()
            assertTrue("Even at 130% font size the notice stays a compact row", bounds.bottom - bounds.top <= 64.dp)
            assertTrue("The compact fixture must use Russian resources",
                label(R.string.voice_target_reply_uncertain).any { it in 'А'..'я' })
            compose.onAllNodesWithTag("voiceCallErrorSummary").assertCountEquals(1)
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithTag("voiceCallErrorSummaryText", useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertTrue("The permanent notice uses at most two lines", layouts.single().lineCount <= 2)
            compose.onNodeWithText(label(R.string.voice_target_reply_uncertain)).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.voice_target_reply_uncertain_details)).assertDoesNotExist()
            compose.onNodeWithText(label(R.string.voice_target_unavailable)).assertDoesNotExist()
            compose.onNodeWithText(label(R.string.voice_text_failed)).assertDoesNotExist()
            compose.onNodeWithContentDescription(label(R.string.voice_retry_call)).assertDoesNotExist()
            compose.onNodeWithContentDescription(label(R.string.voice_start)).assertIsDisplayed()
            capture(compose.onRoot(), "compact-error-$theme.png")
            row.performClick()
            val dialog = compose.onNodeWithTag("voiceCallErrorDetails")
            dialog.assertIsDisplayed()
            compose.onNodeWithText(label(R.string.voice_target_reply_uncertain_details)).assertIsDisplayed()
            compose.onNode(hasText(label(R.string.voice_fix_setup)) and
                hasAnyAncestor(hasTestTag("voiceCallErrorDetails"))).assertDoesNotExist()
            capture(dialog, "compact-error-details-$theme.png")
            compose.onNodeWithText(label(R.string.voice_open_session)).performClick()
            compose.onNodeWithTag("voiceCallErrorDetails").assertDoesNotExist()
        }
        compose.runOnIdle {
            assertEquals(2, opens)
            assertEquals(0, starts)
            assertEquals(0, settings)
        }
    }

    @Test fun activeTextErrorSharesCompactNoticeWhilePermissionHandoffRemainsVisible() {
        var opens = 0
        compose.setContent {
            val config = configuration
            CompositionLocalProvider(LocalContext provides context.createConfigurationContext(config),
                LocalConfiguration provides config,
                LocalDensity provides Density(LocalDensity.current.density, 1.5f)) {
                MaterialTheme {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        VoiceCallSurface(VoiceUiState(selected = "gpt-live-1", phase = VoicePhase.ACTIVE,
                            textProblem = VoiceTextProblem.FAILED,
                            pendingPermissions = listOf(PermissionRequest("per_1", "ses_a", "edit"))),
                            setup, onOpenSession = { opens++ })
                    }
                }
            }
        }
        compose.onNodeWithTag("voiceCompactOpenConversation").performClick()
        compose.onNodeWithTag("voiceTextInput").assertIsDisplayed().assertIsEnabled()
        compose.onAllNodesWithTag("voiceCallErrorSummary").assertCountEquals(1)
        compose.onNodeWithText(label(R.string.voice_text_failed)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.voice_review_permissions)).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, opens) }
        compose.onNodeWithTag("voiceCallErrorSummary").performClick()
        compose.onNodeWithText(label(R.string.voice_text_failed)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.close)).performClick()
        compose.onNodeWithTag("voiceCallErrorDetails").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.voice_review_permissions)).assertIsDisplayed()
    }
}
