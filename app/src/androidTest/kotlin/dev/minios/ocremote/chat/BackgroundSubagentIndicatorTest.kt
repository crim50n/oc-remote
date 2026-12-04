package dev.minios.ocremote.ui.screens.chat

import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.SubagentJob
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertEquals
import java.util.Locale

/** Production activity row and localized count resources; no server, device audio or model IO. */
class BackgroundSubagentIndicatorTest {
    @get:Rule val compose = createComposeRule()

    @Test fun sameActivityRowShowsSingularPluralThenReturnsToForegroundText() {
        val count = mutableStateOf(1)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            MaterialTheme {
                if (count.value == 0) SessionActivityRow(emptyList())
                BackgroundWorkActivityRow(List(count.value) { index ->
                    SubagentJob("job-$index", "parent", "child-$index", "build", "Task", null, "running", 1, null)
                }, BackgroundCommandsState(), remember { BackgroundWorkPanelState() })
            }
        }
        for (number in listOf(1, 2, 5, 21)) {
            compose.runOnIdle { count.value = number }
            val label = context.resources.getQuantityString(R.plurals.chat_background_subagent_count, number, number)
            compose.onNodeWithContentDescription(context.getString(R.string.chat_background_work_badge_description, label))
                .assertIsDisplayed()
            compose.onNodeWithText(label).assertIsDisplayed()
        }
        compose.runOnIdle { count.value = 0 }
        compose.onNodeWithText(context.getString(R.string.chat_tool_thinking)).assertIsDisplayed()
        compose.onNodeWithText(context.resources.getQuantityString(R.plurals.chat_background_subagent_count, 21, 21))
            .assertDoesNotExist()
    }

    @Test fun russianQuantityFormsCoverFewManyAndOne() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val configuration = Configuration(context.resources.configuration).apply { setLocale(Locale("ru")) }
        val resources = context.createConfigurationContext(configuration).resources
        assertEquals("2 субагента", resources.getQuantityString(R.plurals.chat_background_subagent_count, 2, 2))
        assertEquals("5 субагентов", resources.getQuantityString(R.plurals.chat_background_subagent_count, 5, 5))
        assertEquals("21 субагент", resources.getQuantityString(R.plurals.chat_background_subagent_count, 21, 21))
    }
}
