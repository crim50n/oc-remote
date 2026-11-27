package dev.minios.ocremote.chat

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import dev.minios.ocremote.domain.model.SseEvent
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.screens.chat.PermissionCard
import dev.minios.ocremote.ui.screens.chat.toolOutputContainerColor
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import java.io.File
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatUiDensityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var originalConfiguration: Configuration? = null

    @Suppress("DEPRECATION")
    @After fun restoreLocale() {
        originalConfiguration?.let { original ->
            val resources = compose.activity.resources
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                resources.updateConfiguration(original, resources.displayMetrics)
            }
        }
    }

    @Suppress("DEPRECATION")
    @Test fun narrowPermissionActionsKeepReadingOrderAndAlwaysRequiresConfirmation() {
        val context = compose.activity
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.FRENCH) }
        val localized = context.createConfigurationContext(config)
        // The platform permission dialog uses the activity's resources, not only the host locals.
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val resources = context.resources
            originalConfiguration = Configuration(resources.configuration)
            resources.updateConfiguration(config, resources.displayMetrics)
        }
        val reject = localized.getString(R.string.permission_deny)
        val once = localized.getString(R.string.permission_allow_once)
        val always = localized.getString(R.string.permission_allow_always)
        val position = localized.getString(R.string.pending_request_position, 1, 2)
        val showPosition = mutableStateOf(false)
        val replies = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides localized,
                LocalConfiguration provides config,
                LocalDensity provides Density(LocalDensity.current.density, 1.6f),
            ) {
                MaterialTheme {
                    Box(Modifier.width(200.dp)) {
                        PermissionCard(
                            permission = SseEvent.PermissionAsked("request", "session", "read", always = listOf("fixture")),
                            position = position.takeIf { showPosition.value },
                            onReply = { reply, done -> replies += reply; done(true) },
                        )
                    }
                }
            }
        }
        compose.onNodeWithText(position).assertDoesNotExist()
        compose.runOnIdle { showPosition.value = true }
        compose.onNodeWithText(position).assertIsDisplayed()
        val bounds = listOf(reject, once, always).map { label ->
            val text = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            val layouts = mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            assertFalse("$label must fit", layouts.single().hasVisualOverflow)
            text.getUnclippedBoundsInRoot()
        }
        // Flow can place adjacent labels on the same row, but it must never reorder them.
        bounds.zipWithNext().forEach { (first, next) ->
            assertTrue(next.top >= first.bottom || (next.top < first.bottom && next.left >= first.right))
        }
        if (InstrumentationRegistry.getArguments().getString("captureFollowupUi") == "true") {
            File(context.cacheDir, "followup-permission-fr-large-font.png").outputStream().use {
                assertTrue(compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        compose.onNodeWithText(always).performClick()
        compose.runOnIdle { assertTrue(replies.isEmpty()) }
        compose.onNodeWithText(localized.getString(R.string.cancel)).performClick()
        compose.runOnIdle { assertTrue(replies.isEmpty()) }
        compose.onNodeWithText(always).performClick()
        compose.onNode(hasText(always) and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText(once).performClick()
        compose.onNodeWithText(reject).performClick()
        compose.runOnIdle { assertEquals(listOf("always", "once", "reject"), replies) }
    }

    @Test fun toolOutputOpacityUsesTheChosenThemeRatherThanTheDeviceBrightness() {
        val mode = mutableIntStateOf(0)
        var output = Color.Unspecified
        var secondary = Color.Unspecified
        compose.setContent {
            OpenCodeTheme(darkTheme = mode.intValue != 0, amoledDark = mode.intValue == 2) {
                val nextOutput = toolOutputContainerColor(isAmoledTheme())
                val nextSecondary = MaterialTheme.colorScheme.secondaryContainer
                SideEffect { output = nextOutput; secondary = nextSecondary }
                Box(Modifier.width(1.dp))
            }
        }
        compose.runOnIdle { assertEquals(secondary.copy(alpha = 0.82f), output); mode.intValue = 1 }
        compose.runOnIdle { assertEquals(secondary, output); mode.intValue = 2 }
        compose.runOnIdle { assertEquals(Color.Black, output) }
    }
}
