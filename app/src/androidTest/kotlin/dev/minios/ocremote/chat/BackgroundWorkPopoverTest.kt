package dev.minios.ocremote.ui.screens.chat

import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Choreographer
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.FamilyBackgroundJob
import dev.minios.ocremote.data.repository.ScopedSubagentEvidence
import dev.minios.ocremote.domain.model.BackgroundCommand
import dev.minios.ocremote.domain.model.ServerShellJob
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.SubagentJob
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** Production bottom bar, live scoped projection, and native popover; no real agent/shell activity. */
@OptIn(ExperimentalTestApi::class)
class BackgroundWorkPopoverTest {
    private val motion = object : MotionDurationScale { override var scaleFactor = 1f }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(effectContext = motion)
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val strings = BackgroundCommandsStrings(
        title = "Background commands",
        running = "Running", completed = "Completed", succeeded = "Succeeded", failed = "Failed",
        cancelled = "Cancelled", unknown = "Status unknown", unavailable = "Unsupported",
        refreshFailed = "Refresh failed", outputUnavailable = "Output unavailable",
        outputPosition = { cursor, size -> "$cursor of $size" },
        empty = context.getString(R.string.background_commands_empty),
        refresh = "Refresh", back = "Back", close = "Close", previous = "Previous", next = "Next",
    )
    private val command = BackgroundCommand("command", "nested", "shell", "./verify-layout", null, "running", 1)
    private val commands = mutableStateOf(BackgroundCommandsState(
        connected = true, supported = true, items = listOf(BackgroundCommandItem(command)),
    ))
    private val scope = mutableStateOf("server-a/parent")
    private val legacy = mutableStateOf(false)
    private var animatedImeBottom: () -> Int = { 0 }

    private fun job(child: String, owner: String = "parent", start: Long = 10) =
        SubagentJob("job-$child", owner, child, "build", "Description for $child", "Task $child", "running", start, null)

    private fun projectState(jobs: List<SubagentJob>) = ChatUiState(
        sessionLoaded = true,
        activeBackgroundSubagents = activeBackgroundSubagents(
            "A", "parent", ScopedSubagentEvidence("A", sessions = (
                listOf(Session("parent", serverId = "A", time = Session.Time(1, 1))) +
                    jobs.map { Session(it.childSessionId, parentId = it.parentSessionId, serverId = "A",
                        time = Session.Time(1, 1)) }
                ).associateBy { it.id }),
            BackgroundJobSnapshot("A", "parent", jobs.map {
                FamilyBackgroundJob(it.id, it.parentSessionId, it.status, it.started, it.completed, it)
            }),
        ),
    )

    private fun render(
        state: State<ChatUiState>,
        fontScale: Float = 1f,
        onOpenAgent: (String) -> Unit = {},
        onOpenCommand: (BackgroundCommandKey) -> Unit = {},
        themeMode: State<Int>? = null,
        nativeImeFixture: Boolean = false,
        destination: MutableState<String?>? = null,
    ) {
        if (nativeImeFixture) compose.runOnUiThread {
            WindowCompat.setDecorFitsSystemWindows(compose.activity.window, false)
            compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        compose.setContent {
            val density = LocalDensity.current
            val ime = WindowInsets.ime
            SideEffect { animatedImeBottom = { ime.getBottom(density) } }
            val panel = remember(scope.value) { BackgroundWorkPanelState() }
            var menuOpen by remember { mutableStateOf(false) }
            val latestOnOpenCommand by rememberUpdatedState(onOpenCommand)
            val commandActions = remember(panel) {
                fixtureCommandActions(commands) { latestOnOpenCommand(it) }
            }
            val navigate = rememberChildSessionNavigation(panel, state.value.activeBackgroundSubagents) { child ->
                onOpenAgent(child)
                destination?.value = "Session: $child"
            }
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                val theme = themeMode?.value ?: 1
                OpenCodeTheme(darkTheme = theme != 0, amoledDark = theme == 2) {
                    Box(Modifier.fillMaxSize().testTag("fixture-work-scene").backgroundWorkEditorKeys(panel)
                        .backgroundWorkEditorOutsideTap(panel)) {
                        Scaffold(topBar = {
                            Box(Modifier.fillMaxWidth()) {
                                Box(Modifier.align(Alignment.TopEnd).onBackgroundWorkAnchor { panel.menuBounds = it }) {
                                    TextButton({ menuOpen = true }, Modifier.testTag("fixture-session-menu")) {
                                        Text("Session menu")
                                    }
                                    ChatSessionMenu(menuOpen, { menuOpen = false }, {
                                        if (it == SessionMenuAction.BACKGROUND_WORK) panel.openMenu()
                                    }, sessionActions = true, connected = commands.value.connected,
                                        desktop = false, fullWidth = false, v2Supported = !legacy.value)
                                }
                            }
                        }, bottomBar = {
                            BackgroundWorkOverview(panel, state.value.activeBackgroundSubagents, commands.value, strings,
                                commandActions, "parent", legacy = legacy.value, onRefresh = {},
                                onOpenAgent = { navigate(ChildSessionRequest(it, requireActiveAgent = true)) })
                            ChatSessionBottomBar(
                                conversation = state.value,
                                terminalMode = false,
                                collapse = 0f,
                                commands = commands.value,
                                backgroundWork = panel,
                                backgroundModifier = Modifier,
                                chatWidthModifier = Modifier.fillMaxWidth(),
                            ) {
                                var draft by remember { mutableStateOf("") }
                                Box(if (nativeImeFixture) Modifier.imePadding() else Modifier) {
                                    BasicTextField(
                                        value = draft,
                                        onValueChange = { draft = it },
                                        modifier = Modifier.fillMaxWidth().height(56.dp).testTag("fixture-draft"),
                                    )
                                }
                            }
                        }) { padding ->
                            LazyColumn(
                                Modifier.fillMaxSize().testTag("fixture-work-history"),
                                contentPadding = padding,
                            ) {
                                items(80) { index ->
                                    Text("Message $index", Modifier.height(36.dp).testTag("fixture-message-$index"))
                                }
                            }
                        }
                    }
                    destination?.value?.let { label ->
                        Dialog(onDismissRequest = { destination.value = null }) {
                            Text(label, Modifier.background(Color.White).testTag("fixture-work-destination"), color = Color.Black)
                        }
                    }
                }
            }
        }
    }

    private fun openFromMenu() {
        compose.onNodeWithTag("fixture-session-menu").performClick()
        compose.onNode(hasText(context.getString(R.string.chat_background_work_title)) and hasClickAction())
            .performScrollTo().performClick()
    }

    @Test fun unsupportedBackgroundJobsLeaveOnlyOrdinaryForegroundChatActivity() {
        commands.value = commands.value.copy(supported = false)
        render(mutableStateOf(ChatUiState(sessionLoaded = true, sessionStatus = SessionStatus.Busy)))
        compose.onNodeWithText(context.getString(R.string.chat_tool_thinking)).assertIsDisplayed()
        compose.onNodeWithTag("fixture-draft").assertIsDisplayed()
        compose.onNodeWithTag("background-work-activity").assertDoesNotExist()
        compose.onNodeWithTag("background-work-popover").assertDoesNotExist()
    }

    @Test fun bothBadgesAndMenuUseTheSameListAndOnlyRowsNavigate() {
        val state = mutableStateOf(projectState(listOf(job("direct"), job("nested", "direct", 20))))
        val openedAgents = mutableListOf<String>()
        val openedCommands = mutableListOf<BackgroundCommandKey>()
        render(state, onOpenAgent = { openedAgents += it }, onOpenCommand = { openedCommands += it })

        compose.onAllNodesWithTag("background-work-activity").assertCountEquals(1)
        compose.onNodeWithTag("background-work-activity").assertTextContains(expectedWorkBadge(2, 1)).performClick()
        compose.onAllNodesWithTag("background-work-popover").assertCountEquals(1)
        val title = context.getString(R.string.chat_background_work_title)
        compose.onNodeWithTag("background-work-popover")
            .assert(hasAnyAncestor(isPopup()))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, title))
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithTag("background-agent-nested").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithTag("background-work-command-command").assertIsDisplayed().assertHasClickAction()
        captureOverview("from-badge")
        compose.runOnIdle { assertTrue(openedAgents.isEmpty() && openedCommands.isEmpty()) }
        compose.onNodeWithTag("background-agent-nested").performClick()
        compose.onNodeWithTag("background-work-popover").assertDoesNotExist()
        compose.waitUntil(7_000) { openedAgents == listOf("nested") }

        openFromMenu()
        compose.onAllNodesWithTag("background-work-list").assertCountEquals(1)
        compose.onNodeWithTag("background-agent-nested").assertIsDisplayed()
        compose.onNodeWithTag("background-work-command-command").assertIsDisplayed()
        captureOverview("from-menu")
        compose.onNodeWithTag("background-work-close").performClick()
        compose.onNodeWithTag("background-work-activity").assertHasClickAction().performClick()
        compose.onAllNodesWithTag("background-work-list").assertCountEquals(1)
        compose.runOnIdle { assertTrue(openedCommands.isEmpty()) }
        compose.onNodeWithTag("background-work-command-command").assertIsDisplayed().performClick()
        compose.onNodeWithTag("background-work-popover").assertIsDisplayed()
        compose.onNodeWithTag("background-commands-list").assertIsDisplayed()
        compose.waitUntil(7_000) { openedCommands == listOf(command.key) }
    }

    @Test fun toolRowsShowAgentIdentityAndCommandWithCompactAccessibleTargets() {
        val task = "Inspect unchanged chat layout before the next release and verify that a very long label wraps nowhere"
        val state = mutableStateOf(projectState(listOf(job("direct").copy(agent = "reviewer", title = task))))
        val mode = mutableIntStateOf(0)
        render(state, themeMode = mode)
        listOf("light", "dark", "amoled").forEachIndexed { index, theme ->
            compose.runOnIdle { mode.intValue = index }
            openFromMenu()
            val agent = compose.onNodeWithTag("background-agent-direct")
            agent.assertTextContains("reviewer").assertTextContains(task)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
                    context.getString(R.string.subagent_status_running)))
            val shell = compose.onNodeWithTag("background-work-command-command")
            shell.assertTextContains(command.command)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, strings.running))
            for (row in listOf(agent, shell)) {
                val bounds = row.getUnclippedBoundsInRoot()
                assertTrue("Expected a comfortable action target without oversized rows: $bounds",
                    bounds.bottom - bounds.top in 47.dp..56.dp)
                row.assertHasClickAction()
            }
            captureOverview(theme)
            val before = nativePanel()
            shell.performClick()
            compose.onNodeWithTag("background-commands-list").assertIsDisplayed()
            assertEquals(before, nativePanel())
            captureOverview("$theme-detail")
            compose.onNodeWithContentDescription(strings.back).performClick()
            compose.onNodeWithTag("background-work-list").assertIsDisplayed()
            assertEquals(before, nativePanel())
            compose.onNodeWithTag("background-work-close").performClick()
            compose.onNodeWithTag("background-work-popover").assertDoesNotExist()
        }
    }

    @Test fun identicalCommandsShowDistinctTaskOwnersInOverviewAndOutputWithoutCountingDuplicates() {
        val first = command.copy(id = "phone-job", sessionId = "phone", shellId = "phone-shell")
        val second = command.copy(id = "tablet-job", sessionId = "tablet", shellId = "tablet-shell")
        commands.value = commands.value.copy(items = listOf(first, first, second).map { BackgroundCommandItem(it) })
        val state = mutableStateOf(projectState(listOf(
            job("phone").copy(agent = "build", title = "Check phone"),
            job("tablet").copy(agent = "build", title = "Check tablet"),
        )))
        render(state)
        compose.onNodeWithTag("background-work-activity").assertTextContains(expectedWorkBadge(2, 2)).performClick()
        val firstRow = compose.onNodeWithTag("background-work-command-phone-job")
        firstRow.assertTextContains(first.command).assertTextContains("Check phone")
        compose.onAllNodesWithTag("background-work-command-phone-job").assertCountEquals(1)
        compose.onNodeWithTag("background-work-command-tablet-job").assertTextContains(second.command)
            .assertTextContains("Check tablet")
        val before = nativePanel()
        firstRow.performClick()
        compose.onNodeWithText("Check phone").assertIsDisplayed()
        compose.onNodeWithText("Captured output for phone-job").assertIsDisplayed()
        pressBack()
        firstRow.assertIsDisplayed()
        assertEquals(before, nativePanel())
    }

    @Test fun openOverviewTracksCompletionsAndDoesNotLeakIntoAnotherWorkspaceOrReopen() {
        val direct = job("direct")
        val nested = job("nested", "direct", 20)
        val state = mutableStateOf(projectState(listOf(direct, nested)))
        render(state)
        compose.onNodeWithTag("background-work-activity").performClick()
        compose.runOnIdle { state.value = projectState(listOf(direct, nested.copy(status = "completed", completed = 21))) }
        compose.onNodeWithTag("background-agent-nested").assertDoesNotExist()
        compose.onNodeWithTag("background-agent-direct").assertIsDisplayed()
        compose.runOnIdle { commands.value = commands.value.copy(connected = false) }
        compose.onNodeWithTag("background-work-activity").assertTextContains("1 subagent")
        compose.onNodeWithTag("background-work-command-command").assertIsNotEnabled()
        compose.onNodeWithTag("background-work-popover").assertIsDisplayed()

        compose.runOnIdle {
            scope.value = "server-b/parent"
            state.value = projectState(listOf(direct, nested))
        }
        compose.onNodeWithTag("background-work-popover").assertDoesNotExist()
        compose.onNodeWithTag("background-work-activity").performClick()
        compose.runOnIdle {
            state.value = projectState(emptyList())
            commands.value = BackgroundCommandsState()
        }
        compose.onNodeWithTag("background-work-activity").assertDoesNotExist()
        compose.onNodeWithTag("background-work-popover").assertDoesNotExist()
        compose.runOnIdle { state.value = projectState(listOf(direct)) }
        compose.onNodeWithTag("background-work-activity").assertIsDisplayed()
        compose.onNodeWithTag("background-work-popover").assertDoesNotExist()
    }

    @Test fun backAndOutsideTouchDismissWithoutChangingDraftOrHistoryAnchor() {
        render(mutableStateOf(projectState(listOf(job("direct"), job("nested", "direct", 20)))))
        val draft = compose.onNodeWithTag("fixture-draft")
        draft.performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("Unsent draft")) }
        compose.onNodeWithTag("fixture-work-history").performScrollToIndex(35)
        val message = compose.onNodeWithTag("fixture-message-35").assertIsDisplayed()
        val before = message.getUnclippedBoundsInRoot()
        val chip = compose.onNodeWithTag("background-work-activity")
        val popover = compose.onNodeWithTag("background-work-popover")

        chip.performTouchInput { click(center) }
        popover.assertIsDisplayed()
        pressBack()
        popover.assertDoesNotExist()
        assertEquals(before, message.getUnclippedBoundsInRoot())
        draft.assertTextContains("Unsent draft")

        chip.performTouchInput { click(center) }
        tapOutsidePopover(popover.assertIsDisplayed())
        popover.assertDoesNotExist()
        assertEquals(before, message.getUnclippedBoundsInRoot())
        draft.assertTextContains("Unsent draft")
    }

    private fun tapOutsidePopover(popover: SemanticsNodeInteraction) {
        val panel = popover.fetchSemanticsNode()
        val scene = compose.onNodeWithTag("fixture-work-scene").fetchSemanticsNode()
        val point = compose.runOnIdle {
            val inset = with(compose.density) { 32.dp.toPx() }
            val clearance = with(compose.density) { 8.dp.toPx() }
            val visible = android.graphics.Rect().also(compose.activity.window.decorView::getWindowVisibleDisplayFrame)
            val exposed = scene.screenBounds().intersect(
                Rect(visible.left.toFloat(), visible.top.toFloat(), visible.right.toFloat(), visible.bottom.toFloat()),
            ).deflate(inset)
            val avoid = panel.screenBounds().inflate(clearance)
            val candidates = listOf(exposed.topCenter, exposed.centerLeft, exposed.centerRight, exposed.bottomCenter)
            check(exposed.width > 0 && exposed.height > 0)
            checkNotNull(candidates.firstOrNull { !avoid.contains(it) }) {
                "No exposed chat point to tap: scene=$exposed, popover=$avoid"
            }
        }
        tapWorkPoint(point)
        compose.waitForIdle()
    }

    // Compose's node touch dispatcher bypasses the native popup and editor windows.
    private fun tapWorkPoint(point: Offset) {
        val input = InstrumentationRegistry.getInstrumentation().uiAutomation
        val downTime = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, point.x, point.y, 0)
                .apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try {
                assertTrue("Android could not inject action $action at $point", input.injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
        }
    }

    private fun SemanticsNode.screenBounds(): Rect {
        val coordinates = layoutInfo.coordinates
        return Rect(
            coordinates.localToScreen(Offset.Zero),
            coordinates.localToScreen(Offset(coordinates.size.width.toFloat(), coordinates.size.height.toFloat())),
        )
    }

    @Test fun menuPaintsIntermediateFramesTowardTheBadgeAboveInLtrAndBelowInRtl() {
        motion.scaleFactor = 4f
        val origin = mutableStateOf<TransformOrigin?>(null)
        val expanded = mutableStateOf(true)
        renderPaintFixture(origin, expanded)
        val canvas = compose.onNodeWithTag("menu-motion-canvas")
        for (below in listOf(false, true)) {
            compose.mainClock.autoAdvance = false
            compose.runOnIdle {
                expanded.value = true
                origin.value = if (below) TransformOrigin(0.85f, 0f) else TransformOrigin(0.15f, 1f)
            }
            advanceMotion(96)
            val entering = readPaint(canvas)
            advanceMotion(530)
            val settled = readPaint(canvas)
            assertTrue("Settled paint was not full size: $settled", settled.isFullSize)
            compose.runOnIdle { expanded.value = false }
            advanceMotion(128)
            val exiting = readPaint(canvas)
            advanceMotion(400)
            assertEquals(null, findPopupPaint(canvas.captureToImage().asAndroidBitmap()))
            compose.mainClock.autoAdvance = true

            for (paint in listOf(entering, exiting)) {
                assertTrue("Paint did not scale relative to $settled: $paint",
                    paint.bounds.width < settled.bounds.width - 4 && paint.bounds.height < settled.bounds.height - 4)
                assertTrue("Paint did not fade relative to $settled: $paint", paint.peakRed < settled.peakRed - 8)
                val nearY = if (below) paint.bounds.top - settled.bounds.top else settled.bounds.bottom - paint.bounds.bottom
                val farY = if (below) settled.bounds.bottom - paint.bounds.bottom else paint.bounds.top - settled.bounds.top
                assertTrue("Expected scale rooted at the edge nearest the badge: $paint vs $settled",
                    abs(nearY) <= 6 && farY > nearY + 4)
                val left = paint.bounds.left - settled.bounds.left
                val right = settled.bounds.right - paint.bounds.right
                assertTrue("Expected horizontal pivot to follow the badge ($below): $paint vs $settled",
                    if (below) right + 2 < left else left + 2 < right)
            }
        }
    }

    @Test fun selectionRunsOnceAfterExitAndPendingNavigationCannotCrossScopesOrRetiredRows() {
        motion.scaleFactor = 4f
        val direct = job("direct")
        val nested = job("nested", "direct", 20)
        val state = mutableStateOf(projectState(listOf(direct, nested)))
        val opened = mutableListOf<String>()
        render(state, onOpenAgent = { opened += it })
        val popup = compose.onNodeWithTag("background-work-popover")
        val badge = compose.onNodeWithTag("background-work-activity")
        val row = compose.onNodeWithTag("background-agent-direct")
        fun selectTwiceFromSameFrame() {
            compose.mainClock.autoAdvance = true
            badge.performClick()
            row.assertIsDisplayed()
            compose.mainClock.autoAdvance = false
            val click = requireNotNull(row.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            compose.runOnIdle {
                click()
                click()
            }
            advanceMotion(32)
            popup.assert(hasAnyAncestor(isPopup()))
            row.assertIsNotEnabled()
            badge.performClick() // Even a separately queued chip action cannot reopen the exiting window.
        }

        selectTwiceFromSameFrame()
        compose.runOnIdle { assertTrue(opened.isEmpty()) }
        advanceMotion(400)
        popup.assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("direct"), opened) }

        selectTwiceFromSameFrame()
        compose.runOnIdle { state.value = projectState(emptyList()) }
        advanceMotion(400)
        popup.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf("direct"), opened)
            state.value = projectState(listOf(direct, nested))
        }
        advanceMotion(32)
        popup.assertDoesNotExist()

        selectTwiceFromSameFrame()
        compose.runOnIdle { scope.value = "server-b/parent" }
        advanceMotion(400)
        popup.assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("direct"), opened) }
    }

    @Test fun zeroDurationScaleRendersFullFirstPaintAndDoesNotRetainTheExit() {
        motion.scaleFactor = 0f
        val origin = mutableStateOf<TransformOrigin?>(null)
        val expanded = mutableStateOf(true)
        renderPaintFixture(origin, expanded)
        val canvas = compose.onNodeWithTag("menu-motion-canvas")
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { origin.value = TransformOrigin(0.15f, 1f) }
        advanceMotion(32)
        val paint = readPaint(canvas)
        assertTrue("Reduced-motion popup was still fading or scaling: $paint", paint.isFullSize)
        compose.runOnIdle { expanded.value = false }
        advanceMotion(32)
        assertEquals(null, findPopupPaint(canvas.captureToImage().asAndroidBitmap()))
    }

    @Test fun escapeDismissesTheNativePopupWithMotionDisabled() {
        motion.scaleFactor = 0f
        render(mutableStateOf(projectState(listOf(job("direct")))))
        openFromMenu()
        val popup = compose.onNodeWithTag("background-work-popover").assertIsDisplayed()
        compose.waitUntil(5_000) {
            compose.runOnUiThread {
                WindowInspector.getGlobalWindowViews().any { it.javaClass.simpleName == "PopupLayout" && it.hasWindowFocus() }
            }
        }
        popup.assertIsFocused()
        val input = InstrumentationRegistry.getInstrumentation().uiAutomation
        val downTime = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            assertTrue(input.injectInputEvent(
                KeyEvent(downTime, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_ESCAPE, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD),
                true,
            ))
        }
        popup.assertDoesNotExist()
    }

    private fun renderPaintFixture(origin: MutableState<TransformOrigin?>, expanded: State<Boolean>) {
        // Exercise the exact graphics layer used by the production popup, but without a
        // second SurfaceFlinger transaction racing the frozen Compose test clock.
        compose.setContent {
            Box(Modifier.fillMaxSize().background(Color(0xFF131E28)), contentAlignment = Alignment.Center) {
                Box(Modifier.size(168.dp, 96.dp).testTag("menu-motion-canvas")) {
                    origin.value?.let { pivot ->
                        val transform = backgroundWorkMenuMotion(expanded.value, motion.scaleFactor > 0f,
                            positioned = true, origin = { pivot }, onExitFinished = { origin.value = null })
                        Box(transform.fillMaxSize().background(Color(0xFFFF22AD)))
                    }
                }
            }
        }
    }

    private fun captureOverview(name: String) {
        if (InstrumentationRegistry.getArguments().getString("captureFollowupUi") != "true") return
        val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            File(context.cacheDir, "background-work-$name.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun advanceMotion(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private data class PopupPaint(val bounds: Rect, val peakRed: Int, val nativeWidth: Float) {
        val isFullSize: Boolean get() = nativeWidth - bounds.width <= 8f && peakRed >= 245
    }

    private fun readPaint(canvas: SemanticsNodeInteraction): PopupPaint =
        checkNotNull(findPopupPaint(canvas.captureToImage().asAndroidBitmap())) { "Expected the menu layer to paint" }

    private fun findPopupPaint(bitmap: android.graphics.Bitmap): PopupPaint? {
        try {
            val width = bitmap.width
            val height = bitmap.height
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            var peak = 0
            var left = width
            var right = 0
            var top = height
            var bottom = 0
            for (row in 0 until height step 2) for (col in 0 until width step 2) {
                val argb = pixels[row * width + col]
                val red = (argb shr 16) and 255
                val green = (argb shr 8) and 255
                val blue = argb and 255
                if (red - blue < 16 || blue - green < 23) continue
                peak = maxOf(peak, red)
                left = minOf(left, col)
                right = maxOf(right, col + 1)
                top = minOf(top, row)
                bottom = maxOf(bottom, row + 1)
            }
            if (left >= right || top >= bottom) return null
            return PopupPaint(Rect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()), peak, width.toFloat())
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun longListSupportsTouchScrollFromSubagentsToCommands() {
        commands.value = commands.value.copy(items = commands.value.items +
            BackgroundCommandItem(command.copy(id = "another", shellId = "other", started = 2)))
        val state = mutableStateOf(projectState((1..30).map { job("child-$it", start = it.toLong()) }))
        render(state, fontScale = 1.6f)
        compose.onNodeWithTag("background-work-activity").performClick()
        val header = compose.onNodeWithTag("background-work-header")
        val initialHeader = header.getUnclippedBoundsInRoot()
        val list = compose.onNodeWithTag("background-work-list")
        assertTrue(initialHeader.bottom <= list.getUnclippedBoundsInRoot().top)
        compose.onNodeWithTag("background-agent-child-1").assertIsDisplayed()
        list.performTouchInput { swipeUp() }
        compose.onNodeWithTag("background-agent-child-1").assertIsNotDisplayed()
        assertEquals(initialHeader, header.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("background-work-close").assertIsDisplayed().performClick()

        compose.onNodeWithTag("background-work-activity").performClick()
        list.performScrollToKey("command:command")
        compose.onNodeWithTag("background-work-command-command").assertIsDisplayed()
        val popover = compose.onNodeWithTag("background-work-popover").getUnclippedBoundsInRoot()
        assertTrue(popover.right - popover.left <= 321.dp) // allow a rounded physical pixel
    }

    @Test fun singletonAgentOpensTheListAndHistoryDoesNotDuplicateLiveIdsOrShowBoilerplate() {
        val retired = command.copy(id = "previous", shellId = "previous", status = "completed", started = 0)
        val previousIncarnation = command.copy(command = "./stale-incarnation", status = "completed", started = 0)
        commands.value = commands.value.copy(items = commands.value.items +
            BackgroundCommandItem(retired) + BackgroundCommandItem(previousIncarnation, observed = false))
        val state = mutableStateOf(projectState(listOf(job("direct"))))
        val agents = mutableListOf<String>()
        render(state, onOpenAgent = { agents += it })
        compose.onNodeWithTag("background-work-activity").performClick()
        compose.onNodeWithTag("background-work-popover").assertIsDisplayed()
        compose.runOnIdle { assertTrue(agents.isEmpty()) }
        compose.onNodeWithTag("background-agent-direct").assertIsDisplayed().performClick()
        compose.onNodeWithTag("background-work-popover").assertDoesNotExist()
        compose.waitUntil(7_000) { agents == listOf("direct") }

        openFromMenu()
        compose.onNodeWithText(context.getString(R.string.chat_background_command_history)).assertIsDisplayed()
        compose.onAllNodesWithTag("background-work-command-command").assertCountEquals(1)
        compose.onNodeWithText("./stale-incarnation", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("background-work-command-previous").assertIsDisplayed()
        compose.onNodeWithTag("background-work-close").performClick()
        compose.runOnIdle {
            commands.value = commands.value.copy(items = listOf(BackgroundCommandItem(retired)))
            state.value = projectState(emptyList())
        }
        compose.onNodeWithTag("background-work-activity").assertDoesNotExist()
        openFromMenu()
        compose.onNodeWithText(strings.empty).assertIsDisplayed()
        compose.onNodeWithTag("background-work-command-previous").assertIsDisplayed()
        compose.onNodeWithTag("background-work-command-command").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.background_commands_scope)).assertDoesNotExist()
        captureOverview("history-only")
    }

    @Test fun menuHasAnAnchorWithNoBadgesAndShowsEmptyLoadingFailureAndLegacy() {
        commands.value = commands.value.copy(items = emptyList())
        render(mutableStateOf(projectState(emptyList())))
        openFromMenu()
        val popup = compose.onNodeWithTag("background-work-popover")
        popup.assertIsDisplayed()
        compose.onNodeWithText(strings.empty).assertIsDisplayed()
        captureOverview("empty")
        compose.runOnIdle { commands.value = commands.value.copy(refreshing = true) }
        compose.onNodeWithTag("background-work-loading").assertIsDisplayed()
        compose.onNodeWithText(strings.empty).assertDoesNotExist()
        compose.runOnIdle { commands.value = commands.value.copy(refreshing = false, refreshFailed = true) }
        compose.onNodeWithText(strings.refreshFailed).assertIsDisplayed()
        compose.onNodeWithTag("background-work-close").performClick()
        compose.runOnIdle {
            legacy.value = true
            commands.value = BackgroundCommandsState()
        }
        openFromMenu()
        popup.assertIsDisplayed()
        compose.onNodeWithText(strings.unavailable).assertIsDisplayed()
        compose.onNodeWithTag("background-work-refresh").assertDoesNotExist()
    }

    @Test fun mixedBadgeKeepsNativeKeyboardFocusAndAnchorDuringOpenAndClose() {
        commands.value = commands.value.copy(items = commands.value.items +
            BackgroundCommandItem(command.copy(id = "another", shellId = "other", started = 2)))
        render(mutableStateOf(projectState(listOf(job("direct"), job("nested", "direct", 20)))),
            nativeImeFixture = true)
        val draft = openNativeKeyboard()
        val initialIme = compose.runOnIdle { nativeImeBottom() }
        for (dismissal in listOf("close", "outside")) {
            val category = "mixed-$dismissal"
            val badge = compose.onNodeWithTag("background-work-activity")
                .assertTextContains(expectedWorkBadge(2, 2))
            val badgeNode = badge.fetchSemanticsNode()
            val anchor = compose.runOnIdle { badgeNode.screenBounds() }
            val frames = WorkImeFrames("multi-$category", badgeNode)
            frames.start()
            try {
                tapBadgeInRealWindow(badge)
                compose.onNodeWithTag("background-work-popover").assertIsDisplayed()
                draft.assertIsFocused()
                captureOverview("ime-$category")
                if (dismissal == "close") {
                    compose.onNodeWithTag("background-work-close").performClick()
                } else {
                    tapOutsidePopover(compose.onNodeWithTag("background-work-popover").assertIsDisplayed())
                }
                compose.waitUntil(7_000) {
                    compose.onAllNodesWithTag("background-work-popover").fetchSemanticsNodes().isEmpty()
                }
            } finally {
                frames.stop()
            }
            val visibleFrames = frames.samples.filter { it.popup != null }
            assertTrue("$category: no native popup frames recorded", visibleFrames.size >= 2)
            assertTrue("$category: composer window lost focus or IME inset changed: ${frames.samples.distinct()}",
                frames.samples.all { it.hostFocused && it.imeBottom == initialIme })
            assertTrue("$category: anchored window moved relative to the badge during launch: ${visibleFrames.distinct()}",
                visibleFrames.all { frame ->
                    val popup = requireNotNull(frame.popup)
                    frame.badge == anchor && popup.bottom <= frame.imeTop + 1 &&
                        (popup.bottom <= anchor.top + 1 || popup.top >= anchor.bottom - 1)
                })
            assertEquals(1, visibleFrames.map { it.popup }.distinct().size)
            draft.assertIsFocused().assertTextContains("Unsent draft")
        }
    }

    @Test fun singletonBadgeKeepsNativeImeForDetailsButWaitsForImeBeforeNavigatingToAgent() {
        val destination = mutableStateOf<String?>(null)
        val endpoints = mutableListOf<Pair<String, Int>>()
        val state = mutableStateOf(projectState(listOf(job("direct"))))
        commands.value = commands.value.copy(items = emptyList())
        render(
            state, nativeImeFixture = true, destination = destination,
            onOpenAgent = { endpoints += it to nativeImeBottom() },
            onOpenCommand = { endpoints += it.id to nativeImeBottom() },
        )
        for ((category, expected, id) in listOf(
            Triple("agents", "Session: direct", "direct"), Triple("commands", "Output: command", "command"),
        )) {
            if (category == "commands") compose.runOnIdle {
                state.value = projectState(emptyList())
                commands.value = commands.value.copy(items = listOf(BackgroundCommandItem(command)))
            }
            val draft = openNativeKeyboard()
            val badge = compose.onNodeWithTag("background-work-activity")
                .assertTextContains(if (category == "agents") expectedWorkBadge(1, 0) else expectedWorkBadge(0, 1))
            val badgeNode = badge.fetchSemanticsNode()
            val initialIme = compose.runOnIdle { nativeImeBottom() }
            val openFrames = WorkImeFrames("single-$category-open", badgeNode)
            openFrames.start()
            try {
                tapBadgeInRealWindow(badge)
                compose.waitUntil(7_000) {
                    compose.onNodeWithTag("background-work-popover").isDisplayed()
                }
                draft.assertIsFocused().assertTextContains("Unsent draft")
                compose.onNodeWithTag("fixture-work-destination").assertDoesNotExist()
                compose.runOnIdle { assertEquals(initialIme, nativeImeBottom()) }
                captureOverview("ime-single-$category-list")
            } finally {
                openFrames.stop()
            }
            assertTrue("$category: no popup recorded", openFrames.samples.count { it.popup != null } >= 2)
            assertTrue("$category: badge changed IME inset or host focus: ${openFrames.samples.distinct()}",
                openFrames.samples.all { it.hostFocused && it.imeBottom == initialIme })
            assertEquals(1, openFrames.samples.mapNotNull { it.popup }.distinct().size)

            val rowTag = if (category == "agents") "background-agent-$id" else "background-work-command-$id"
            val row = compose.onNodeWithTag(rowTag).assertHasClickAction()
            val frameLog = WorkImeFrames("single-$category-selection", badgeNode)
            frameLog.start()
            try {
                tapBadgeInRealWindow(row)
                if (category == "agents") {
                    compose.waitUntil(7_000) { destination.value == expected }
                    compose.onNodeWithTag("fixture-work-destination").assertIsDisplayed().assertTextEquals(expected)
                    compose.onNodeWithTag("background-work-popover").assertDoesNotExist()
                } else {
                    compose.onNodeWithTag("background-commands-list").assertIsDisplayed()
                    draft.assertIsFocused()
                    assertEquals(openFrames.samples.firstNotNullOf { it.popupToken }, nativePanel().first)
                    captureOverview("ime-single-$category-detail")
                    compose.onNodeWithContentDescription(strings.back).performClick()
                    compose.onNodeWithTag("background-work-list").assertIsDisplayed()
                    assertEquals(openFrames.samples.firstNotNullOf { it.popupToken }, nativePanel().first)
                }
                captureOverview("ime-single-$category-after")
            } finally {
                frameLog.stop()
            }
            if (category == "commands") {
                assertTrue(frameLog.samples.all { it.hostFocused && it.imeBottom == initialIme && it.popup != null })
                assertEquals(1, frameLog.samples.mapNotNull { it.popupToken }.distinct().size)
                compose.onNodeWithTag("background-work-close").performClick()
                draft.assertIsFocused().assertTextContains("Unsent draft")
                continue
            }
            val nonzero = frameLog.samples.filter { it.imeBottom > 0 }
            assertTrue("$category: no animated IME inset trajectory: $nonzero",
                nonzero.map { it.imeBottom }.distinct().size >= 2)
            assertTrue("$category: the modal took focus before the IME settled: $nonzero", nonzero.all { it.hostFocused })
            assertEquals(id to 0, compose.runOnIdle { endpoints.last() })
            pressBack()
            compose.onNodeWithTag("fixture-work-destination").assertDoesNotExist()
            draft.assertTextContains("Unsent draft")
            assertEquals("Dismissal must not force the IME back up", 0, compose.runOnIdle { nativeImeBottom() })
        }
        assertEquals(listOf("direct" to 0, "command"), compose.runOnIdle {
            listOf(endpoints.first(), endpoints.last().first)
        })
        assertTrue(endpoints.last().second > 0)
    }

    private fun openNativeKeyboard(): SemanticsNodeInteraction {
        val draft = compose.onNodeWithTag("fixture-draft")
        draft.performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("Unsent draft")) }
        draft.performTouchInput { click(center) }
        compose.waitUntil(7_000) { compose.runOnUiThread { nativeImeBottom() > 0 } }
        // Wait for native pixels and host placement to agree across the first settled frames.
        var previous = 0
        var same = 0
        compose.waitUntil(7_000) {
            val next = compose.runOnUiThread { animatedImeBottom().takeIf { it == nativeImeBottom() } ?: 0 }
            same = if (next > 0 && next == previous) same + 1 else 0
            previous = next
            same >= 4
        }
        return draft.assertIsFocused()
    }

    private fun nativeImeBottom(): Int =
        ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
            ?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0

    private fun tapBadgeInRealWindow(badge: SemanticsNodeInteraction) {
        val node = badge.assertIsDisplayed().fetchSemanticsNode()
        val point = compose.runOnIdle { node.screenBounds().center }
        tapWorkPoint(point)
    }

    private data class WorkImeFrame(
        val imeBottom: Int,
        val imeTop: Float,
        val hostFocused: Boolean,
        val badge: Rect,
        val popup: Rect?,
        val popupToken: android.os.IBinder?,
    )

    private inner class WorkImeFrames(private val label: String, private val badge: SemanticsNode) : Choreographer.FrameCallback {
        val samples = mutableListOf<WorkImeFrame>()
        private var sampling = false

        fun start() = compose.runOnUiThread {
            sampling = true
            Choreographer.getInstance().postFrameCallback(this)
        }

        fun stop() {
            compose.runOnUiThread {
                sampling = false
                Choreographer.getInstance().removeFrameCallback(this)
            }
            if (InstrumentationRegistry.getArguments().getString("captureFollowupUi") == "true") {
                File(context.cacheDir, "background-work-ime-$label.txt")
                    .writeText(samples.mapIndexed { index, sample -> "$index $sample" }.joinToString("\n"))
            }
        }

        override fun doFrame(frameTimeNanos: Long) {
            if (!sampling) return
            val decor = compose.activity.window.decorView
            val ime = animatedImeBottom()
            val popup = findNativePanel()
            samples += WorkImeFrame(
                ime, decor.screenRect().bottom - ime, decor.hasWindowFocus(),
                if (badge.layoutInfo.coordinates.isAttached) badge.screenBounds() else Rect.Zero,
                popup?.screenRect(),
                popup?.windowToken,
            )
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun findNativePanel() = WindowInspector.getGlobalWindowViews().firstOrNull {
        it.javaClass.simpleName == "PopupLayout" && it.width >= 180 && it.height >= 72
    }

    private fun nativePanel() = compose.runOnIdle {
        val popup = checkNotNull(findNativePanel())
        checkNotNull(popup.windowToken) to popup.screenRect()
    }

    private fun View.screenRect(): Rect {
        val offset = IntArray(2).also(::getLocationOnScreen)
        return Rect(offset[0].toFloat(), offset[1].toFloat(), (offset[0] + width).toFloat(),
            (offset[1] + height).toFloat())
    }
}

internal fun fixtureCommandActions(
    commands: MutableState<BackgroundCommandsState>,
    onOpen: (BackgroundCommandKey) -> Unit = {},
): BackgroundCommandPageActions = object : BackgroundCommandPageActions {
    override fun openCommand(key: BackgroundCommandKey, requireRunning: Boolean): Boolean {
        onOpen(key)
        commands.value = commands.value.copy(open = true, selected = key,
            output = ServerShellJob.Output("Captured output for ${key.id}", 20, 20, false))
        return true
    }

    override fun close(key: BackgroundCommandKey) {
        if (commands.value.selected == key) commands.value = commands.value.copy(open = false, selected = null, output = null)
    }

    override fun requestCancel(shown: BackgroundCommandItem) = Unit
    override fun dismissConfirmation(key: BackgroundCommandKey) = false
    override fun dismissCancel(target: BackgroundCommandCancellationTarget) = Unit
    override fun confirmCancel(target: BackgroundCommandCancellationTarget) = Unit
    override fun nextPage() = Unit
    override fun previousPage() = Unit
}
