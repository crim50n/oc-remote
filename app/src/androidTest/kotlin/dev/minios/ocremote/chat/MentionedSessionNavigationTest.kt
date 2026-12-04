package dev.minios.ocremote.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.SessionDeepLink
import dev.minios.ocremote.SharedAttachmentIntent
import dev.minios.ocremote.data.repository.ServerConnectionCommands
import dev.minios.ocremote.data.repository.SessionTab
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.TimeInfo
import dev.minios.ocremote.domain.model.ToolState
import dev.minios.ocremote.testing.OfflineChatTabFixtureActivity
import dev.minios.ocremote.ui.navigation.NavGraph
import dev.minios.ocremote.ui.navigation.SessionNotificationDelivery
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Production Hilt-backed NavGraph and ChatRoute, using offline cached history and two exact profiles. */
@OptIn(ExperimentalTestApi::class)
class MentionedSessionNavigationTest {
    private val motion = object : MotionDurationScale {
        override var scaleFactor = 1f
    }

    @get:Rule
    val compose = createAndroidComposeRule<OfflineChatTabFixtureActivity>(effectContext = motion)

    @Test fun compactOpensMentionAndBackRestoresPosition() = exercise(desktop = false, reducedMotion = false)

    @Test fun desktopOpensMentionAndBackRestoresPosition() = exercise(desktop = true, reducedMotion = false)

    @Test fun reducedMotionSkipsTheForwardAndBackCrossfade() = exercise(desktop = true, reducedMotion = true)

    @Test fun inlineSubagentOpensTheRealChildWithMovingFramesAndBackRestoresParent() =
        exercise(desktop = false, reducedMotion = false, inlineAgent = true)

    @Test fun desktopInlineSubagentUsesTheSameRealChildTransition() =
        exercise(desktop = true, reducedMotion = false, inlineAgent = true)

    @Test fun reducedMotionMakesTheRealInlineSubagentTransitionImmediate() =
        exercise(desktop = false, reducedMotion = true, inlineAgent = true)

    private fun exercise(desktop: Boolean, reducedMotion: Boolean, inlineAgent: Boolean = false) {
        val host = compose.activity
        motion.scaleFactor = if (reducedMotion) 0f else 1f
        check(runBlocking { host.servers.servers.first().isEmpty() } && host.workspace.tabs.none { it is SessionTab }) {
            "Session mention fixture requires disposable app data"
        }
        val (origin, other) = runBlocking {
            host.servers.addServer("http://127.0.0.1:1", name = "Mention source profile") to
                host.servers.addServer("http://127.0.0.1:2", name = "Wrong mention profile")
        }
        val originKey = "${origin.id}:$ORIGIN_ID"
        val originSession = session(ORIGIN_ID, ORIGIN_TITLE)
        val targetSession = session(TARGET_ID, TARGET_TITLE).let {
            if (inlineAgent) it.copy(parentId = ORIGIN_ID, agent = "build") else it
        }
        val otherSession = session(TARGET_ID, "Wrong profile target")
        val sourceMessages = List(30) { index ->
            val text = if (index == MENTION_INDEX) PROMPT else "Session mention fixture message $index"
            val id = "msg_mention_$index"
            val time = 1000L + index
            if (inlineAgent && index == MENTION_INDEX) {
                MessageWithParts(
                    Message.Assistant(id, ORIGIN_ID, time = TimeInfo(time), parentId = "msg_mention_${index - 1}"),
                    listOf(Part.Tool(INLINE_TOOL, ORIGIN_ID, id, INLINE_TOOL, "subagent", ToolState.Completed(
                        input = mapOf("agent" to JsonPrimitive("build"), "description" to JsonPrimitive(TARGET_TITLE)),
                        metadata = mapOf("sessionID" to JsonPrimitive(TARGET_ID)),
                        time = ToolState.Completed.Time(time, time + 1),
                    ))),
                )
            } else sourceMessage(id, ORIGIN_ID, text, time)
        }
        val connectionActions = mutableListOf<String>()
        val commands = object : ServerConnectionCommands {
            override fun connect(serverId: String, onAdmissionFinished: (() -> Unit)?) {
                connectionActions += "connect:$serverId"
            }

            override fun connectRevision(serverId: String, revision: String, onAdmissionFinished: (Boolean) -> Unit) {
                connectionActions += "connect revision:$serverId"
            }

            override fun disconnect(serverId: String, onProcessed: (() -> Unit)?) {
                connectionActions += "disconnect:$serverId"
            }
        }
        val history = compose.onNodeWithTag("chat-history-list")
        val targetRoute = compose.onNodeWithTag("chat-route-$TARGET_ID", useUnmergedTree = true)
        val sourceRoute = compose.onNodeWithTag("chat-route-$ORIGIN_ID", useUnmergedTree = true)
        val mention = if (inlineAgent) compose.onNodeWithTag("subagent-$INLINE_TOOL") else compose.onNodeWithText(PROMPT)
        val target = compose.onNodeWithText(TARGET_TEXT)
        val showGraph = mutableStateOf(true)
        val frames = mutableListOf<String>()
        fun scrollPosition() = history.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        fun childX(): Float {
            val node = targetRoute.fetchSemanticsNode()
            return compose.runOnIdle { node.layoutInfo.coordinates.positionInRoot().x }
        }

        try {
            host.events.setSessions(origin.id, listOf(originSession, targetSession))
            host.events.setSessions(other.id, listOf(otherSession))
            host.events.forServer(origin.id).mergeMessages(ORIGIN_ID, sourceMessages, origin.id)
            host.events.forServer(origin.id).mergeMessages(TARGET_ID, listOf(
                sourceMessage("msg_target", TARGET_ID, TARGET_TEXT, 2000L),
            ), origin.id)
            val notifications = SessionNotificationDelivery()
            val sync = MutableSharedFlow<Unit>()
            val shares = MutableSharedFlow<SharedAttachmentIntent>()
            compose.setContent {
                val density = LocalDensity.current
                val screenWidth = LocalConfiguration.current.screenWidthDp
                val desiredWidth = if (desktop) 1000f else 400f
                // Exercise the production 840dp window branch without globally resizing an emulator.
                val fixtureDensity = Density(density.density * screenWidth / desiredWidth, density.fontScale)
                CompositionLocalProvider(LocalDensity provides fixtureDensity) {
                    OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                        Box(Modifier.fillMaxSize()) {
                            if (showGraph.value) Box(Modifier.fillMaxWidth().heightIn(max = 760.dp)) {
                                NavGraph(
                                    sessionNotifications = notifications,
                                    syncSettingsFlow = sync,
                                    sharedAttachmentsFlow = shares,
                                    settingsRepository = host.settings,
                                    serverRepository = host.servers,
                                    connectionState = host.connections,
                                    connectionCommands = commands,
                                    sessionWorkspace = host.workspace,
                                    eventReducer = host.events,
                                    connectedServerIds = emptySet(),
                                    connectingServerIds = emptySet(),
                                )
                            }
                        }
                    }
                }
            }
            if (desktop) {
                compose.onNodeWithContentDescription(host.getString(R.string.session_tabs_add)).assertIsDisplayed()
            }
            notifications.submit(SessionDeepLink(origin.id, ORIGIN_ID, "mention-fixture"))
            compose.waitUntil("source chat history", 10_000) { history.isDisplayed() }
            assertEquals(listOf("connect:${origin.id}"), connectionActions.toList())
            val originalPosition = scrollPosition()
            history.performScrollToNode(if (inlineAgent) hasTestTag("subagent-$INLINE_TOOL") else hasText(PROMPT))
            mention.assertIsDisplayed()
            val readingPosition = scrollPosition()
            assertNotEquals(originalPosition, readingPosition)

            val open: () -> Unit = if (inlineAgent) {
                mention.assertHasClickAction()
                val click = checkNotNull(mention.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
                val activate = { check(click()) }
                activate
            } else {
                val layouts = mutableListOf<TextLayoutResult>()
                mention.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val text = layouts.single().layoutInput.text
                val link = text.getLinkAnnotations(0, text.length).map { it.item }
                    .filterIsInstance<LinkAnnotation.Clickable>().single { it.tag == TARGET_ID }
                val listener = checkNotNull(link.linkInteractionListener)
                val activate = { listener.onClick(link) }
                activate
            }
            compose.mainClock.autoAdvance = false
            // Exercise the real rendered actions, without hit testing a possibly clipped
            // text link/card under desktop window chrome while the clock is frozen.
            compose.runOnIdle(open)
            compose.mainClock.advanceTimeBy(96)
            // Route composition is synchronous with the animation clock. Cached title/history
            // arrive from a separate ViewModel dispatcher and must not be used as its timer.
            if (inlineAgent && !reducedMotion) {
                val early = childX()
                compose.mainClock.advanceTimeBy(96)
                val later = childX()
                frames += "forward at 96 ms: $early px; at 192 ms: $later px"
                assertTrue("Child did not move into the real chat host: $early -> $later", early > later && later > 0)
            } else if (reducedMotion) sourceRoute.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(800)
            compose.mainClock.autoAdvance = true
            compose.waitUntil("the exact same-profile target", 10_000) { target.isDisplayed() }
            targetRoute.assertIsDisplayed()
            sourceRoute.assertDoesNotExist()
            mention.assertDoesNotExist()
            assertEquals(listOf(originKey), host.workspace.tabs.filterIsInstance<SessionTab>().map { it.key })
            assertFalse("The source must save a reading position, not follow the tail",
                checkNotNull(host.workspace.snapshot(originKey)).following)

            compose.mainClock.autoAdvance = false
            compose.runOnUiThread { host.onBackPressedDispatcher.onBackPressed() }
            compose.mainClock.advanceTimeBy(96)
            if (inlineAgent && !reducedMotion) {
                val early = childX()
                compose.mainClock.advanceTimeBy(96)
                val later = childX()
                frames += "back at 96 ms: $early px; at 192 ms: $later px"
                assertTrue("Child did not move out of the real chat host: $early -> $later", later > early)
            } else if (reducedMotion) targetRoute.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(800)
            compose.mainClock.autoAdvance = true
            target.assertDoesNotExist()
            compose.waitUntil("the source reading anchor and offset", 10_000) {
                mention.isDisplayed() && scrollPosition() == readingPosition
            }
            mention.assertIsDisplayed()
            assertEquals("Back must restore the reading position reached before the tap", readingPosition, scrollPosition(), 0f)
            frames += "Parent scroll restored: $readingPosition"
            assertEquals("Only initial fixture entry may request connect", listOf("connect:${origin.id}"), connectionActions)
        } finally {
            if (inlineAgent && InstrumentationRegistry.getArguments().getString("captureFollowupUi") == "true") {
                val mode = if (desktop) "desktop" else if (reducedMotion) "zero" else "compact"
                File(host.cacheDir, "background-work-navigation-$mode.txt").writeText(frames.joinToString("\n"))
            }
            compose.mainClock.autoAdvance = true
            compose.runOnIdle { showGraph.value = false }
            compose.runOnIdle {
                host.workspace.closeTabs(setOf(originKey), activeKey = null)
                host.events.setSessions(origin.id, emptyList())
                host.events.setSessions(other.id, emptyList())
            }
            runBlocking {
                host.servers.deleteServer(other.id)
                host.servers.deleteServer(origin.id)
            }
        }
    }

    private fun session(id: String, title: String) =
        Session(id, directory = "/fixture", title = title, time = Session.Time(1000, 1000))

    private fun sourceMessage(id: String, sessionId: String, text: String, time: Long) = MessageWithParts(
        Message.User(id, sessionId, time = TimeInfo(time)),
        listOf(Part.Text("prt_$id", sessionId, id, text)),
    )

    private companion object {
        const val ORIGIN_ID = "ses_dd65cc893ffdA12bCdEF3ghiJk"
        const val TARGET_ID = "ses_dd65cc893ffeQ46kVuYL1ttT4A"
        const val PROMPT = "возобнови сессию $TARGET_ID"
        const val ORIGIN_TITLE = "Mention source chat"
        const val TARGET_TITLE = "Scoped mentioned chat"
        const val TARGET_TEXT = "Cached response from the exact mentioned session"
        const val MENTION_INDEX = 8
        const val INLINE_TOOL = "prt_child_session"
    }
}
