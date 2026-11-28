package dev.minios.ocremote.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.GenerationFiles
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.ui.screens.chat.SideQuestionController
import dev.minios.ocremote.ui.screens.chat.SideQuestionDialog
import dev.minios.ocremote.ui.screens.chat.SideQuestionTarget
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SideQuestionPlacementTest {
    @get:Rule val compose = createComposeRule()

    @Test fun focusedPhoneEditorKeepsAskAndCloseBelowContentAndRetainsDraft() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val json = NetworkModule.provideJson()
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        val target = SideQuestionTarget("fixture", "session", 1, 1, "/fixture", null, null, null, null, null)
        val draft = "Unsaved side question"
        val client = HttpClient(OkHttp) {
            engine { addInterceptor { error("Editing a side question must not make HTTP requests") } }
        }
        try {
            val api = OpenCodeApi(client, json, SettingsRepository(store, json, app), MessageImageCache(app))
            compose.setContent {
                MaterialTheme {
                    val scope = rememberCoroutineScope()
                    val controller = remember(scope) {
                        SideQuestionController(scope, api, ServerConnection("https://side-question.invalid", null),
                            GenerationFiles(app), { true }, { 1L }, target.serverId, target.sessionId, { target })
                    }
                    val state by controller.state.collectAsState()
                    TextButton(onClick = { controller.open() }) { Text("Open fixture") }
                    if (state.visible) SideQuestionDialog(state, target, controller, connected = true)
                }
            }
            val launch = compose.onNodeWithText("Open fixture")
            launch.performClick()
            val editor = compose.onNode(hasSetTextAction()).assertIsDisplayed()
            val closeMatcher = hasText(app.getString(R.string.close))
            val close = compose.onNode(closeMatcher)
            val ask = compose.onNodeWithText(app.getString(R.string.side_question_ask)).assertIsNotEnabled()
            editor.performTouchInput { click() }
            editor.assertIsFocused().performTextInput(draft)
            ask.assertIsDisplayed().assertIsEnabled()
            compose.onAllNodes(closeMatcher).assertCountEquals(1)
            val body = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
            val bodyBounds = body.getUnclippedBoundsInRoot()
            assertTrue(ask.getUnclippedBoundsInRoot().top >= bodyBounds.bottom)
            assertTrue(close.assertIsDisplayed().getUnclippedBoundsInRoot().top >= bodyBounds.bottom)
            close.performTouchInput { click() }
            close.assertDoesNotExist()

            launch.performClick()
            editor.assertTextContains(draft)
            compose.onAllNodes(closeMatcher).assertCountEquals(1)
        } finally {
            client.close()
        }
    }
}
