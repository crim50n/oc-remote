package dev.minios.ocremote.ui.screens.chat

import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.domain.model.*
import dev.minios.ocremote.ui.navigation.Screen
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real production card + route builder, no sockets, models, accounts or permissions. */
class SubagentToolCardTest {
    @get:Rule val compose = createComposeRule()

    @Test fun v2CardSeparatesAgentModelAndTitleUpdatesWhileParentIdleAndOpensExactScopedChild() {
        val childId = "child /%?#"
        val tool = Part.Tool("call", "parent", "message", "call", "subagent", ToolState.Completed(
            input = mapOf("agent" to JsonPrimitive("input-agent"), "description" to JsonPrimitive("Input task")),
            metadata = mapOf("sessionID" to JsonPrimitive(childId)), time = ToolState.Completed.Time(10, 11),
        ))
        val child = mutableStateOf(Session(childId, parentId = "parent", agent = "sol-developer",
            title = "Authoritative child task", model = Session.Model("gpt-6.1-sol", "openai"),
            time = Session.Time(1, 20, busy = 20)))
        val statuses = mutableStateOf(mapOf("parent" to SessionStatus.Idle, childId to SessionStatus.Busy))
        var route: String? = null
        val reducer = EventReducer()
        compose.setContent {
            reducer.mergeMessages("parent", listOf(MessageWithParts(
                Message.Assistant("message", "parent", time = TimeInfo(1), parentId = "user"), listOf(tool))), serverId = "server-A")
            reducer.setSessions("server-A", listOf(child.value))
            statuses.value.forEach { (id, status) ->
                reducer.processEvent(SseEvent.SessionStatus(id, status), "server-A")
            }
            val activities = projectSubagentActivities("server-A", "parent", listOf(tool),
                reducer.subagentEvidence.value.getValue("server-A"), emptyList())
            MaterialTheme {
                CompositionLocalProvider(LocalSubagentActivities provides activities) {
                    TaskToolCard(tool) { selected ->
                        route = Screen.Chat.createRoute("https://fixture-A.example", "", "", "Fixture A",
                            "server-A", selected, ownerTabKey = "server-A:parent")
                    }
                }
            }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithText("sol-developer").assertIsDisplayed()
        compose.onNodeWithText("Authoritative child task").assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.subagent_model, "openai/gpt-6.1-sol")).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.subagent_status_running)).assertDoesNotExist()
        compose.onNode(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                context.getString(R.string.subagent_status_running),
            ),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        compose.runOnIdle {
            child.value = child.value.copy(outcome = "failed", time = child.value.time.copy(updated = 30, idle = 30))
            statuses.value = mapOf("parent" to SessionStatus.Idle, childId to SessionStatus.Idle)
        }
        compose.onNodeWithText(context.getString(R.string.subagent_status_failed)).assertIsDisplayed()
        compose.onNodeWithTag("subagent-call").performClick()
        compose.runOnIdle {
            val destination = Uri.parse(route!!)
            assertEquals("server-A", destination.getQueryParameter("serverId"))
            assertEquals(childId, destination.getQueryParameter("sessionId"))
            assertEquals("https://fixture-A.example", destination.getQueryParameter("serverUrl"))
            assertEquals("server-A:parent", destination.getQueryParameter("ownerTabKey"))
            assertNotEquals("parent", destination.getQueryParameter("sessionId"))
        }
    }
}
