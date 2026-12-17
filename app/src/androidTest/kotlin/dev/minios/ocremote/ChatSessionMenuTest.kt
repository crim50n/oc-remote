package dev.minios.ocremote

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.platform.app.InstrumentationRegistry
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.compose.ui.window.DialogWindowProvider
import androidx.test.filters.SdkSuppress
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.ui.screens.chat.ChatSessionMenu
import dev.minios.ocremote.ui.screens.chat.SessionCapabilitiesDialog
import dev.minios.ocremote.ui.screens.chat.SessionMenuAction
import dev.minios.ocremote.ui.screens.chat.SessionMenuCapabilities
import dev.minios.ocremote.ui.screens.chat.SessionMenuTarget
import dev.minios.ocremote.ui.screens.chat.SessionCopyState
import dev.minios.ocremote.ui.screens.chat.copySessionValue
import dev.minios.ocremote.ui.navigation.sessionWebLink
import dev.minios.ocremote.ui.screens.sessions.SessionDeleteDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatSessionMenuTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(label: Int) = compose.onNodeWithText(context.getString(label))
    private fun target(protocol: ServerProtocol = ServerProtocol.V2) = SessionMenuTarget(
        ServerConnection("https://menu-fixture.example", null),
        1, 1, "session", "/repo", null, 0, 0, protocol, true,
    )
    private val copyState = SessionCopyState("session", sessionWebLink("https://menu-fixture.example", ServerProtocol.V2, "session"))

    @Test fun deleteLabelUsesTheCurrentThemeErrorColor() {
        val error = Color(0xFF9A1A5A)
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(error = error)) {
                Box {
                    ChatSessionMenu(true, {}, {}, sessionActions = true, connected = true, desktop = false, fullWidth = false)
                }
            }
        }
        text(R.string.session_delete).performScrollTo()
        compose.onNodeWithText(context.getString(R.string.session_delete), useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { getResults ->
                val results = mutableListOf<TextLayoutResult>()
                assertTrue(getResults(results))
                assertEquals(error, results.single().layoutInput.style.color)
            }
    }

    @SdkSuppress(minSdkVersion = 29)
    @Test fun androidBackDismissesTheSharedDeleteConfirmationWithoutConfirming() {
        val visible = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (visible.value) SessionDeleteDialog(
                    title = "Displayed child",
                    onDismiss = { visible.value = false },
                    onConfirm = { error("Back must never confirm deletion") },
                )
            }
        }
        text(R.string.session_delete).assertIsDisplayed()
        compose.runOnIdle {
            fun dialogWindow(node: View): DialogWindowProvider? = when (node) {
                is DialogWindowProvider -> node
                is ViewGroup -> (0 until node.childCount).firstNotNullOfOrNull { dialogWindow(node.getChildAt(it)) }
                else -> null
            }
            val window = checkNotNull(WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull(::dialogWindow)).window
            (window.callback as OnBackPressedDispatcherOwner).onBackPressedDispatcher.onBackPressed()
        }
        text(R.string.session_delete).assertDoesNotExist()
    }

    @Test fun defaultOffRemovesExtraSectionsButKeepsStandardV2AndClipboardActions() {
        var selected: SessionMenuAction? = null
        val expanded = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                Box {
                    ChatSessionMenu(expanded.value, { expanded.value = false }, { selected = it }, sessionActions = true, connected = true,
                        desktop = false, fullWidth = false,
                        v2Supported = true, persistentSupported = true, copyState = copyState,
                        capabilities = SessionMenuCapabilities(target(), FeatureAvailability.AVAILABLE, FeatureAvailability.AVAILABLE))
                }
            }
        }
        listOf(R.string.schedules_title, R.string.artifacts_title, R.string.session_details_title,
            R.string.session_jobs_title, R.string.gui_prototype_title, R.string.session_menu_experimental,
            R.string.session_menu_capabilities).forEach { text(it).assertDoesNotExist() }
        text(R.string.persistent_title).assertDoesNotExist()
        listOf(R.string.side_question_title, R.string.tool_terminal,
            R.string.server_mcp_title, R.string.extensions_title, R.string.menu_workspace_files,
              R.string.menu_copy_session_id).forEach { text(it).assertIsEnabled() }
        text(R.string.menu_copy_session_link).assertDoesNotExist()
        text(R.string.session_link_private_hint).assertDoesNotExist()
        text(R.string.side_question_title).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(SessionMenuAction.GENERATE_CONTEXT, selected) }
    }

    @Test fun phoneDropdownHasOrderedNonclickableHeadersAndOneScrollableActionList() {
        compose.setContent {
            MaterialTheme {
                Box {
                    ChatSessionMenu(true, {}, {}, sessionActions = true, connected = true,
                        desktop = false, fullWidth = false, v2Supported = true, additionalFeatures = true)
                }
            }
        }
        val headers = listOf(R.string.session_menu_message, R.string.session_menu_workspace,
            R.string.session_menu_activity_results, R.string.session_menu_session, R.string.session_menu_data,
            R.string.session_menu_experimental).map(context::getString)
        assertEquals(headers, compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            .fetchSemanticsNodes().map { it.config[SemanticsProperties.Text].single().text })
        headers.forEach { label ->
            compose.onNodeWithText(label).assertHasNoClickAction()
        }
        // Material also exposes a zero-range scroll wrapper; only the shared action list overflows.
        val overflowing = SemanticsMatcher("has vertical scroll overflow") {
            (it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.maxValue?.invoke() ?: 0f) > 0f
        }
        compose.onAllNodes(hasScrollAction() and overflowing).assertCountEquals(1)
        headers.forEach { label ->
            compose.onNodeWithText(label).assert(hasAnyAncestor(hasScrollAction() and overflowing))
        }
        text(R.string.server_mcp_title).performScrollTo().assertIsDisplayed().assertIsEnabled()
        text(R.string.gui_prototype_title).performScrollTo().assertIsDisplayed()
        text(R.string.chat_attach).assertDoesNotExist()
        text(R.string.menu_export_session).assertExists()
        text(R.string.schedules_title).assertDoesNotExist()
        text(R.string.artifacts_title).assertDoesNotExist()
        text(R.string.persistent_title).assertDoesNotExist()
        text(R.string.settings_title).assertDoesNotExist()
        text(R.string.chat_use_window_width).assertDoesNotExist()
        text(R.string.menu_servers_sessions).assertDoesNotExist()
        text(R.string.session_menu_app).assertDoesNotExist()
    }

    @Test fun desktopDropdownOffersAppAndDisabledCopyBeforeSessionLoads() {
        val expanded = mutableStateOf(true)
        var selected: SessionMenuAction? = null
        compose.setContent {
            MaterialTheme {
                Box {
                    ChatSessionMenu(expanded.value, { expanded.value = false }, { selected = it },
                        sessionActions = false, connected = false,
                        desktop = true, fullWidth = true)
                }
            }
        }
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertCountEquals(2)
        text(R.string.voice_control).assertDoesNotExist()
        text(R.string.menu_copy_session_id).assertIsNotEnabled()
        text(R.string.menu_copy_session_link).assertDoesNotExist()
        text(R.string.session_link_unavailable).assertDoesNotExist()
        text(R.string.session_menu_app).assertHasNoClickAction()
        text(R.string.menu_rename_session).assertDoesNotExist()
        text(R.string.session_menu_message).assertDoesNotExist()
        text(R.string.chat_use_window_width).assertExists()
        text(R.string.home_add_server).assertExists()
        text(R.string.about_title).assertExists()
        // The app section follows the server-window menu, with About always last.
        val appItems = listOf(R.string.chat_use_window_width, R.string.downloads_title,
            R.string.menu_servers_sessions, R.string.home_add_server, R.string.settings_title,
            R.string.about_title)
        val itemTops = appItems.map { text(it).fetchSemanticsNode().boundsInRoot.top }
        assertEquals(itemTops.sorted(), itemTops)
        text(R.string.settings_title).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(SessionMenuAction.SETTINGS, selected) }
    }

    @Test fun rootAndChildMenusCopyOnlyDisplayedIdAndKeepWebValidityGateOnBothLayouts() {
        val state = mutableStateOf(SessionCopyState("root"))
        val desktop = mutableStateOf(false)
        val root = mutableStateOf(true)
        val expanded = mutableStateOf(true)
        var clipboard: String? = null
        compose.setContent {
            MaterialTheme {
                Box {
                    ChatSessionMenu(expanded.value, { expanded.value = false }, { action ->
                        copySessionValue(action, state.value) { clipboard = it }
                    }, sessionActions = root.value, connected = false,
                        desktop = desktop.value, fullWidth = false, copyState = state.value)
                }
            }
        }
        for (wide in listOf(false, true)) for (id in listOf("root", "child")) {
            compose.runOnIdle {
                desktop.value = wide
                root.value = id == "root"
                state.value = SessionCopyState(id)
                expanded.value = true
            }
            text(R.string.menu_copy_session_link).assertDoesNotExist()
            text(R.string.session_link_private_hint).assertDoesNotExist()
            text(R.string.session_link_unavailable).assertDoesNotExist()
            text(R.string.menu_copy_session_id).performScrollTo().assertIsEnabled().performClick()
            compose.runOnIdle { assertEquals(id, clipboard); expanded.value = true }
            if (root.value) {
                text(R.string.menu_open_in_web).assertIsNotEnabled()
                compose.runOnIdle {
                    state.value = state.value.copy(webLink = sessionWebLink("https://menu-fixture.example", ServerProtocol.V2, id))
                }
                text(R.string.menu_open_in_web).assertIsEnabled()
            } else {
                text(R.string.menu_share_session).assertDoesNotExist()
                text(R.string.menu_open_in_web).assertDoesNotExist()
            }
        }
    }

    @Test fun everyDirectActionDispatchesOriginalRouteIncludingUnifiedTerminalAndSwitches() {
        val expanded = mutableStateOf(true)
        val compress = mutableStateOf(true)
        val fullWidth = mutableStateOf(true)
        var selected: SessionMenuAction? = null
        compose.setContent {
            MaterialTheme {
                Box {
                    ChatSessionMenu(expanded.value, { expanded.value = false }, {
                        selected = it
                        if (it == SessionMenuAction.COMPRESS_IMAGES) compress.value = !compress.value
                        if (it == SessionMenuAction.FULL_WIDTH) fullWidth.value = !fullWidth.value
                    }, sessionActions = true, connected = true,
                        desktop = true, fullWidth = fullWidth.value, v2Supported = true, persistentSupported = true,
                        compressImages = compress.value, copyState = copyState,
                        capabilities = SessionMenuCapabilities(target(), FeatureAvailability.AVAILABLE, FeatureAvailability.AVAILABLE), additionalFeatures = true)
                }
            }
        }
        val routes = listOf(
            R.string.menu_copy_session_id to SessionMenuAction.COPY_ID,
            R.string.menu_compress_images to SessionMenuAction.COMPRESS_IMAGES,
            R.string.side_question_title to SessionMenuAction.GENERATE_CONTEXT,
            R.string.menu_workspace_files to SessionMenuAction.FILES,
            R.string.tool_terminal to SessionMenuAction.TERMINAL,
            R.string.server_mcp_title to SessionMenuAction.MCP,
            R.string.extensions_title to SessionMenuAction.EXTENSIONS,
            R.string.schedules_title to SessionMenuAction.SCHEDULES,
            R.string.artifacts_title to SessionMenuAction.ARTIFACTS,
            R.string.session_details_title to SessionMenuAction.SESSION_DETAILS,
            R.string.chat_background_work_title to SessionMenuAction.BACKGROUND_WORK,
            R.string.session_move_active_work_to_background to SessionMenuAction.BACKGROUND,
            R.string.session_menu_capabilities to SessionMenuAction.CAPABILITIES,
            R.string.menu_new_session to SessionMenuAction.NEW,
            R.string.menu_rename_session to SessionMenuAction.RENAME,
            R.string.menu_fork_session to SessionMenuAction.FORK,
            R.string.menu_reload_session to SessionMenuAction.RELOAD,
            R.string.menu_compact_session to SessionMenuAction.COMPACT,
            R.string.menu_review_changes to SessionMenuAction.REVIEW,
            R.string.session_delete to SessionMenuAction.DELETE,
            R.string.menu_export_session to SessionMenuAction.EXPORT,
            R.string.menu_open_in_web to SessionMenuAction.WEB,
            R.string.gui_prototype_title to SessionMenuAction.GUI_PROTOTYPE,
            R.string.chat_use_window_width to SessionMenuAction.FULL_WIDTH,
            R.string.menu_servers_sessions to SessionMenuAction.SERVERS,
            R.string.home_add_server to SessionMenuAction.ADD_SERVER,
            R.string.settings_title to SessionMenuAction.SETTINGS,
            R.string.about_title to SessionMenuAction.ABOUT,
        )
        assertEquals(SessionMenuAction.entries.toSet(), routes.map { it.second }.toSet())
        for ((label, action) in routes) {
            compose.runOnIdle { expanded.value = true }
            text(label).performScrollTo().performClick()
            compose.runOnIdle { assertEquals(action, selected) }
        }
        compose.runOnIdle { expanded.value = true }
        text(R.string.menu_share_session).assertDoesNotExist()
        text(R.string.cmd_unshare).assertDoesNotExist()
        // Passive checkbox indicators delegate clicks to the rows and expose no ToggleableState.
        // Verify the real callback-controlled preferences and both reopened action rows.
        compose.runOnIdle {
            assertFalse(compress.value)
            assertFalse(fullWidth.value)
        }
        text(R.string.menu_compress_images).performScrollTo().assertIsDisplayed().assertHasClickAction()
        text(R.string.chat_use_window_width).performScrollTo().assertIsDisplayed().assertHasClickAction()
    }

    @Test fun onlyConfirmedCapabilitiesAppearAndRefreshTemporarilyDisablesTheirActions() {
        val state = mutableStateOf(SessionMenuCapabilities(target(), FeatureAvailability.DISABLED, FeatureAvailability.UNKNOWN))
        compose.setContent {
            MaterialTheme {
                Box {
                    ChatSessionMenu(true, {}, {}, sessionActions = true, connected = true,
                        desktop = false, fullWidth = false, v2Supported = true,
                        capabilities = state.value, additionalFeatures = true)
                }
            }
        }
        text(R.string.schedules_title).assertDoesNotExist()
        text(R.string.artifacts_title).assertDoesNotExist()
        text(R.string.session_menu_capabilities).assertExists()
        compose.runOnIdle { state.value = state.value.copy(schedules = FeatureAvailability.AVAILABLE, artifacts = FeatureAvailability.UNSUPPORTED) }
        text(R.string.schedules_title).assertIsEnabled()
        text(R.string.artifacts_title).assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(artifacts = FeatureAvailability.AVAILABLE, refreshing = true) }
        text(R.string.schedules_title).assertIsNotEnabled()
        text(R.string.artifacts_title).assertIsNotEnabled()
        compose.runOnIdle { state.value = state.value.copy(refreshing = false) }
        text(R.string.artifacts_title).assertIsEnabled()
    }

    @Test fun offlineGatesKeepLocalActionsAvailableAndPublicationStaysAbsent() {
        val connected = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                Box {
                    ChatSessionMenu(true, {}, {}, sessionActions = true, connected = connected.value,
                        desktop = true, fullWidth = false,
                        v2Supported = true, persistentSupported = true, copyState = copyState, additionalFeatures = true)
                }
            }
        }
        listOf(R.string.menu_new_session, R.string.menu_rename_session, R.string.menu_fork_session,
            R.string.menu_reload_session, R.string.menu_compact_session, R.string.menu_review_changes,
            R.string.menu_export_session, R.string.side_question_title,
            R.string.session_details_title, R.string.session_move_active_work_to_background,
            R.string.extensions_title, R.string.session_delete).forEach { text(it).assertIsNotEnabled() }
        // Native attachments live in the composer, not in this menu.
        text(R.string.chat_attach).assertDoesNotExist()
        listOf(R.string.menu_compress_images, R.string.menu_workspace_files,
            R.string.tool_terminal, R.string.menu_open_in_web, R.string.session_menu_capabilities, R.string.chat_background_work_title,
            R.string.chat_use_window_width, R.string.settings_title).forEach { text(it).assertIsEnabled() }
        compose.runOnIdle { connected.value = true }
        text(R.string.menu_rename_session).assertIsEnabled()
        text(R.string.menu_share_session).assertDoesNotExist()
        text(R.string.cmd_unshare).assertDoesNotExist()
    }

    @Test fun capabilitiesActionOpensOnlyFocusedDiagnosticsAndRefreshIsExplicit() {
        val expanded = mutableStateOf(true)
        val diagnostics = mutableStateOf(false)
        val connected = mutableStateOf(true)
        var refreshes = 0
        compose.setContent {
            MaterialTheme {
                Box {
                    ChatSessionMenu(expanded.value, { expanded.value = false }, {
                        assertEquals(SessionMenuAction.CAPABILITIES, it)
                        diagnostics.value = true
                    }, sessionActions = true, connected = connected.value,
                        desktop = false, fullWidth = false, additionalFeatures = true)
                }
                if (diagnostics.value) SessionCapabilitiesDialog(
                    state = SessionMenuCapabilities(target(), FeatureAvailability.DISABLED, FeatureAvailability.UNKNOWN),
                    sessionTitle = "Fixture session", connected = connected.value,
                    onRefresh = { refreshes++ }, onDismiss = { diagnostics.value = false },
                )
            }
        }
        text(R.string.session_menu_capabilities).performScrollTo().performClick()
        text(R.string.api_feature_disabled).assertExists()
        text(R.string.session_menu_capability_unknown).assertExists()
        listOf(R.string.chat_attach, R.string.menu_workspace_files, R.string.tool_terminal,
            R.string.menu_new_session, R.string.gui_prototype_title, R.string.settings_title).forEach { text(it).assertDoesNotExist() }
        val body = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog())).getUnclippedBoundsInRoot()
        for (action in listOf(text(R.string.usage_refresh), text(R.string.close))) {
            assertTrue(action.assertIsDisplayed().getUnclippedBoundsInRoot().top >= body.bottom)
        }
        compose.runOnIdle { assertEquals(0, refreshes) }
        text(R.string.usage_refresh).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, refreshes); connected.value = false }
        text(R.string.usage_refresh).assertIsNotEnabled()
        text(R.string.close).assertIsDisplayed().performClick()
        text(R.string.session_menu_capabilities).assertDoesNotExist()
    }
}
