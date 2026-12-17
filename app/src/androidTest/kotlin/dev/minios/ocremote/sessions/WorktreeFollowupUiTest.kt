package dev.minios.ocremote.sessions

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.FloatingWindow
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.repository.SavedServerRegistry
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.Project
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.WorkspaceWorktree
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.navigation.SavedServerRecovery
import dev.minios.ocremote.ui.navigation.Screen
import dev.minios.ocremote.ui.navigation.ServerRouteArgument
import dev.minios.ocremote.ui.navigation.SessionChatChrome
import dev.minios.ocremote.ui.navigation.SharedDraftNavigation
import dev.minios.ocremote.SharedAttachmentIntent
import dev.minios.ocremote.ui.navigation.openSharedSessionCreation
import dev.minios.ocremote.ui.navigation.serverViewModelKey
import dev.minios.ocremote.ui.navigation.sessionDestinations
import dev.minios.ocremote.ui.screens.sessions.SessionListViewModel
import dev.minios.ocremote.ui.screens.sessions.WorktreeAction
import dev.minios.ocremote.ui.screens.sessions.WorktreeDialog
import dev.minios.ocremote.ui.screens.sessions.WorktreeMoveOutcome
import dev.minios.ocremote.ui.screens.sessions.WorktreeOperation
import dev.minios.ocremote.ui.screens.sessions.WorktreeOperationFailure
import dev.minios.ocremote.ui.screens.sessions.WorktreeUiState
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.InternalAPI
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class WorktreeFollowupUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val first = Project(id = "first", worktree = "/repos/one", name = "Fixture project")
    private val second = Project(id = "second", worktree = "/repos/two", name = "Fixture project")
    private val checkout = WorkspaceWorktree("/worktrees/feature", "Feature checkout", "feature/widget")
    private val session = Session(id = "s", title = "Review sidebar", projectId = first.id,
        directory = first.worktree, time = Session.Time(1L, 1L))
    private val loaded = WorktreeUiState(
        visible = true, v2 = true, canMove = true, catalogLoaded = true, entriesLoaded = true,
        projects = listOf(first, second), projectId = first.id, worktrees = listOf(checkout),
    )
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val captureEnabled get() = InstrumentationRegistry.getArguments().getString("captureFollowupUi") == "true"
    private fun text(id: Int, vararg args: Any) = compose.activity.getString(id, *args)
    private fun action(id: Int) = compose.onNode(hasText(text(id)) and hasClickAction())

    // A focused IME can underline its composing span in EditableText. Drafts persist only the text.
    private fun hasEditableValue(expected: String) = SemanticsMatcher("Editable text exactly '$expected'") {
        it.config.getOrNull(SemanticsProperties.EditableText)?.text == expected
    }

    @Test fun unreadSessionFilterAndServerSettingsFollowTheCurrentProfile() =
        withSessionNavigation(desktop = false, expectWorktreeRequest = false) { nav, fixture ->
            val options = compose.onNodeWithContentDescription(text(R.string.sessions_sort_filter))
            compose.onNodeWithContentDescription(text(R.string.sessions_unread_reply)).assertDoesNotExist()
            compose.runOnIdle {
                val now = System.currentTimeMillis()
                fixture.events.setSessions(fixture.server.id, listOf(
                    session.copy(time = Session.Time(now - 3600000, now - 60000)),
                    session.copy(id = "docs", title = "API reference", time = Session.Time(now - 7200000, now - 600000)),
                    session.copy(id = "build", title = "Android build", time = Session.Time(now - 86400000, now - 7200000)),
                ))
                fixture.unread.value = mapOf(fixture.server.id to setOf(session.id))
            }
            awaitOne(hasText("Android build"))
            compose.onNodeWithContentDescription(text(R.string.sessions_unread_reply)).assertIsDisplayed()
            capture("sessions-unread")
            options.performClick()
            capture("sessions-sort")
            action(R.string.sessions_sort_title).performClick()
            compose.waitUntil(5_000) { fixture.latestSessionListModel?.sessionSort?.value?.name == "TITLE" }
            options.performClick()
            action(R.string.sessions_filter_unread).performClick()
            compose.onNodeWithText(session.title!!).assertIsDisplayed()
            compose.onNodeWithText("Android build").assertDoesNotExist()
            compose.runOnIdle { fixture.unread.value = mapOf("other" to setOf(session.id)) }
            compose.onNodeWithText(text(R.string.sessions_no_unread)).assertIsDisplayed()
            compose.onNodeWithText(session.title!!).assertDoesNotExist()
            action(R.string.sessions_filter_unread).performClick()
            compose.onNodeWithText(session.title!!).assertIsDisplayed()
            compose.onNodeWithContentDescription(text(R.string.session_import_more)).performClick()
            action(R.string.server_settings_title).performClick()
            compose.runOnIdle {
                assertEquals(Screen.ServerSettings.routePattern, nav.currentDestination?.route)
                assertEquals(fixture.server.id, nav.currentBackStackEntry?.arguments?.getString(ServerRouteArgument.SERVER_ID.key))
            }
        }

    @Test fun phoneSessionListNavigatesToAWorktreePageAndRetainsDraftAcrossBackAndReopen() =
        withSessionNavigation(desktop = false) { nav, fixture ->
            val launcher = compose.onNodeWithContentDescription(text(R.string.worktrees_title))
            val root = compose.onNodeWithTag("worktreePage")
            val row = compose.onNodeWithText(session.title!!)
            val heading = compose.onNodeWithTag("worktreeHeading")
            val name = compose.onNodeWithTag("worktreeCreateName")
            val back = compose.onNodeWithContentDescription(text(R.string.back))
            val sessionEntryId = compose.runOnIdle { requireNotNull(nav.currentBackStackEntry).id }

            fun openWorktrees(): String {
                launcher.assertIsDisplayed().performClick()
                awaitOne(hasText(checkout.name!!) and hasAnyAncestor(hasTestTag("worktreePage")))
                awaitOne(hasText(text(R.string.worktree_create)) and hasClickAction() and isEnabled())
                root.assertIsDisplayed()
                compose.onNode(isDialog()).assertDoesNotExist()
                row.assertDoesNotExist()
                heading.assertTextContains(text(R.string.worktrees_title))
                name.assertDoesNotExist()
                return compose.runOnIdle {
                    val entry = requireNotNull(nav.currentBackStackEntry)
                    assertTrue(entry.destination is ComposeNavigator.Destination)
                    assertFalse(entry.destination is FloatingWindow)
                    assertEquals(Screen.Worktrees.routePattern, entry.destination.route)
                    assertEquals(fixture.server.id, entry.arguments?.getString(ServerRouteArgument.SERVER_ID.key))
                    assertEquals(sessionEntryId, nav.previousBackStackEntry?.id)
                    entry.id
                }
            }

            val firstPageId = openWorktrees()
            action(R.string.worktree_create).assertIsEnabled().performClick()
            name.assertIsDisplayed().performTextReplacement("unsubmitted-checkout")
            heading.assertTextContains(text(R.string.worktree_create))

            // Dispatch system Back independently of the IME: the form handles it within the same page.
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            heading.assertTextContains(text(R.string.worktrees_title))
            name.assertDoesNotExist()
            compose.runOnIdle { assertEquals(firstPageId, nav.currentBackStackEntry?.id) }

            back.performClick()
            row.assertIsDisplayed()
            root.assertDoesNotExist()
            compose.runOnIdle { assertEquals(sessionEntryId, nav.currentBackStackEntry?.id) }

            val reopenedPageId = openWorktrees()
            assertNotEquals(firstPageId, reopenedPageId)
            action(R.string.worktree_create).assertIsEnabled().performClick()
            name.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("unsubmitted-checkout")))
            back.performClick()
            heading.assertTextContains(text(R.string.worktrees_title))
            compose.runOnIdle { assertEquals(reopenedPageId, nav.currentBackStackEntry?.id) }

            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            row.assertIsDisplayed()
            root.assertDoesNotExist()
            compose.runOnIdle { assertEquals(sessionEntryId, nav.currentBackStackEntry?.id) }
        }

    @Test fun phoneMoveChooserIsADialogOnTheOriginatingSessionList() =
        withSessionNavigation(desktop = false) { nav, _ ->
            val sessionEntryId = compose.runOnIdle { requireNotNull(nav.currentBackStackEntry).id }
            compose.onNodeWithContentDescription(text(R.string.more_options)).performClick()
            action(R.string.session_move).performClick()

            val inDialog = hasAnyAncestor(isDialog())
            val heading = hasTestTag("worktreeHeading") and inDialog
            awaitOne(hasText(checkout.name!!) and inDialog)
            compose.onNode(heading).assertIsDisplayed().assertTextContains(text(R.string.worktree_move_title, session.title!!))
            awaitOne(hasText(text(R.string.session_move_here)) and inDialog and isEnabled())
            compose.onNodeWithTag("worktreePage").assertDoesNotExist()
            compose.runOnIdle { assertEquals(sessionEntryId, nav.currentBackStackEntry?.id) }

            compose.onNode(hasContentDescription(text(R.string.close)) and inDialog).performClick()
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.worktrees_title)).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.worktree_move_title, session.title!!)).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.session_move_here)).assertDoesNotExist()
            compose.onNodeWithText(session.title!!).assertIsDisplayed()
            compose.runOnIdle { assertEquals(sessionEntryId, nav.currentBackStackEntry?.id) }
        }

    @Test fun desktopSessionListOpensTheManagerAsAModalWithoutChangingEntry() =
        withSessionNavigation(desktop = true) { nav, _ ->
            val sessionEntryId = compose.runOnIdle { requireNotNull(nav.currentBackStackEntry).id }
            compose.onNodeWithContentDescription(text(R.string.worktrees_title)).performClick()
            val inDialog = hasAnyAncestor(isDialog())
            awaitOne(hasText(checkout.name!!) and inDialog)
            compose.onNode(hasTestTag("worktreeHeading") and inDialog)
                .assertTextContains(text(R.string.worktrees_title))
            compose.onNodeWithTag("worktreePage").assertDoesNotExist()
            compose.runOnIdle { assertEquals(sessionEntryId, nav.currentBackStackEntry?.id) }
            compose.onNode(hasContentDescription(text(R.string.close)) and inDialog).performClick()
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNodeWithText(session.title!!).assertIsDisplayed()
            compose.runOnIdle { assertEquals(sessionEntryId, nav.currentBackStackEntry?.id) }
        }

    @Test fun restoredOwnerReopensExactProjectAndFormButNeverCopiesDraftToRecycledProjectId() =
        withSessionNavigation(desktop = false, projects = listOf(first, second)) { nav, fixture ->
            val page = hasAnyAncestor(hasTestTag("worktreePage"))
            val heading = compose.onNodeWithTag("worktreeHeading")
            val name = compose.onNodeWithTag("worktreeCreateName")
            val branch = compose.onNode(hasSetTextAction() and hasText(text(R.string.worktree_branch)))
            val create = hasText(text(R.string.worktree_create)) and hasClickAction() and isEnabled()
            val savedName = hasEditableValue("second-checkout")
            val savedBranch = hasEditableValue("feature/second")
            val blank = hasEditableValue("")

            fun chooseProject(project: Project) {
                compose.onNode(hasText(project.displayName) and hasClickAction() and page).performClick()
                compose.onNode(hasText(project.worktree) and hasClickAction() and hasAnyAncestor(isPopup())).performClick()
                awaitOne(hasText(project.worktree) and page)
                awaitOne(create)
            }

            compose.onNodeWithContentDescription(text(R.string.worktrees_title)).performClick()
            awaitOne(create)
            chooseProject(second)
            action(R.string.worktree_create).performClick()
            name.performTextReplacement("second-checkout")
            action(R.string.schedule_advanced_show).performScrollTo().performClick()
            branch.performScrollTo().performTextReplacement("feature/second")
            name.assert(savedName)
            branch.assert(savedBranch)

            val entryId = compose.runOnIdle { requireNotNull(nav.currentBackStackEntry).id }
            val initialModels = compose.runOnIdle { fixture.modelsCreated }
            compose.runOnIdle { fixture.recreateOwner() }
            awaitOne(hasTestTag("worktreeCreateName") and savedName)
            heading.assertTextContains(text(R.string.worktree_create))
            compose.onNode(hasText(second.worktree) and page).assertExists()
            branch.assert(savedBranch)
            compose.runOnIdle {
                assertEquals(entryId, fixture.nav.currentBackStackEntry?.id)
                assertEquals(initialModels + 1, fixture.modelsCreated)
            }

            // The saved ID and label are not enough to identify a repository.
            val recycled = second.copy(worktree = "/repos/different-repository")
            compose.runOnIdle { fixture.recreateOwner(listOf(first, recycled)) }
            awaitOne(create)
            heading.assertTextContains(text(R.string.worktrees_title))
            name.assertDoesNotExist()
            compose.onNode(hasText(first.worktree) and page).assertExists()
            chooseProject(recycled)
            action(R.string.worktree_create).performClick()
            name.assert(blank)
            action(R.string.schedule_advanced_show).performScrollTo().performClick()
            branch.assert(blank)
            compose.runOnIdle {
                assertEquals(entryId, fixture.nav.currentBackStackEntry?.id)
                assertEquals(initialModels + 2, fixture.modelsCreated)
            }
        }

    @Test fun lateWorktreeSessionCannotClaimAnIncomingSharedNewSessionOnTheSameServer() =
        withSessionNavigation(desktop = false, raceSessionCreates = true) { nav, fixture ->
            val race = requireNotNull(fixture.createRace)
            val oldOwner = compose.runOnIdle { requireNotNull(nav.currentBackStackEntry) }
            val oldModel = compose.runOnIdle { requireNotNull(fixture.latestSessionListModel) }
            val worktreePage = hasAnyAncestor(hasTestTag("worktreePage"))
            val newSessions = hasText(text(R.string.sessions_new)) and hasClickAction() and worktreePage and isEnabled()
            compose.onNodeWithContentDescription(text(R.string.worktrees_title)).performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(newSessions).fetchSemanticsNodes().size == 2 }
            // The root row comes first; use the checked-out branch for the already admitted POST.
            compose.onAllNodes(newSessions)[1].performScrollTo().performClick()
            compose.waitUntil(10_000) { race.requestDirectories.isNotEmpty() }
            assertEquals(listOf(checkout.directory), race.requestDirectories.toList())
            val worktreeEntry = compose.runOnIdle { requireNotNull(nav.currentBackStackEntry) }

            val attachment = Uri.parse("content://fixture/new-attachment")
            val shareOwnerId = compose.runOnIdle {
                fixture.shares.receive(SharedAttachmentIntent("incoming-share", listOf(attachment)))
                nav.openSharedSessionCreation(fixture.server.id, fixture.shares)
                val freshOwner = requireNotNull(nav.currentBackStackEntry)
                assertEquals(Screen.SessionList.routePattern, freshOwner.destination.route)
                assertNotEquals(oldOwner.id, freshOwner.id)
                assertEquals(freshOwner.id, fixture.shares.delivery?.creationEntryId)
                assertNull(fixture.shares.delivery?.sessionId)
                freshOwner.id
            }

            awaitOne(hasText(session.title!!))
            compose.onNodeWithContentDescription(text(R.string.sessions_new)).performClick()
            compose.onNode(hasText(first.worktree) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
            compose.waitUntil(10_000) { race.requestDirectories.size == 2 }
            assertEquals(listOf(checkout.directory, first.worktree), race.requestDirectories.toList())

            race.releaseEarlier.complete(Unit)
            compose.waitUntil(10_000) {
                !oldModel.worktreeSessionCreation.value.inProgress &&
                    fixture.events.sessions.value.any { it.id == race.earlier.id }
            }
            compose.runOnIdle {
                assertEquals(shareOwnerId, nav.currentBackStackEntry?.id)
                assertNull(fixture.shares.forSession(fixture.server.id, race.earlier.id))
                assertEquals("incoming-share", fixture.shares.delivery?.id)
                assertEquals(listOf(attachment), fixture.shares.delivery?.uris)
                assertNull(fixture.shares.delivery?.sessionId)
            }

            race.releaseIntended.complete(Unit)
            awaitOne(hasText(fixtureChat(race.intended.id)))
            compose.runOnIdle {
                val delivery = requireNotNull(fixture.shares.forSession(fixture.server.id, race.intended.id))
                assertEquals("incoming-share", delivery.id)
                assertEquals(listOf(attachment), delivery.uris)
                assertNull(fixture.shares.forSession(fixture.server.id, race.earlier.id))
                assertEquals(listOf(checkout.directory, first.worktree), race.requestDirectories.toList())
                assertTrue(nav.popBackStack())
                assertEquals(shareOwnerId, nav.currentBackStackEntry?.id)
                assertTrue(nav.popBackStack())
            }

            compose.onNodeWithTag("worktreePage").assertIsDisplayed()
            compose.waitUntil(10_000) { oldModel.createdSessions.value.isEmpty() }
            compose.runOnIdle {
                assertEquals(worktreeEntry.id, nav.currentBackStackEntry?.id)
                assertNull(fixture.shares.forSession(fixture.server.id, race.earlier.id))
            }
        }

    private fun fixtureChat(sessionId: String) = "Fixture chat $sessionId"

    @Test fun listFirstAndMoveDestinationStates() {
        val state = mutableStateOf(loaded)
        var newSessions = 0
        var dismissals = 0
        var refreshes = 0
        var requestedDirectory: String? = null
        compose.setContent {
            MaterialTheme {
                WorktreeDialog(
                    state.value, true, onDismiss = { dismissals++ }, onProject = {
                        state.value = state.value.copy(projectId = it.id, projectSelectionRevision = 1)
                    }, onRefresh = { refreshes++ }, onCreate = { _, _, _, _ -> }, onRemove = {}, onReset = {},
                    onNewSession = { newSessions++ }, onMove = { directory, _ ->
                        requestedDirectory = directory
                        state.value = state.value.copy(
                            moveOutcome = WorktreeMoveOutcome.REQUESTED,
                            completedOperation = WorktreeOperation(WorktreeAction.MOVE, directory),
                        )
                    }, onUpdateProject = { _, _, _, _ -> }, onInitializeGit = {},
                )
            }
        }
        compose.onNodeWithText(text(R.string.worktrees_title)).assertIsDisplayed()
        val close = compose.onNodeWithContentDescription(text(R.string.close))
        close.assertDoesNotExist()
        compose.onNodeWithContentDescription(text(R.string.back)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.worktree_root)).assertIsDisplayed()
        compose.onNodeWithText(checkout.name!!).assertExists()
        compose.onNodeWithTag("worktreeCreateName").assertDoesNotExist()
        action(R.string.worktree_create).assertIsDisplayed()
        val refresh = compose.onNodeWithContentDescription(text(R.string.usage_refresh))
        val page = hasTestTag("worktreePage")
        compose.onNode(page).assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        val listViewport = compose.onNode(hasScrollAction() and hasAnyAncestor(page))
        assertTrue(refresh.assertIsDisplayed().getUnclippedBoundsInRoot().bottom <= listViewport.getUnclippedBoundsInRoot().top)
        assertTrue(action(R.string.worktree_create).getUnclippedBoundsInRoot().top >= listViewport.getUnclippedBoundsInRoot().bottom)
        refresh.assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, refreshes)
            state.value = loaded.copy(operation = WorktreeOperation(WorktreeAction.CREATE, first.worktree))
        }
        refresh.assertIsNotEnabled()
        compose.runOnIdle { state.value = loaded }
        capture("worktree-list")
        compose.onNodeWithText(first.displayName).performClick()
        compose.onNodeWithText(second.worktree).assertIsDisplayed().performClick()
        compose.onNodeWithText(second.worktree).assertExists()

        compose.runOnIdle {
            state.value = loaded.copy(projects = listOf(first), movingSession = session, openRevision = 1)
        }
        compose.onNodeWithTag("worktreeHeading").assertTextContains(text(R.string.worktree_move_title, session.title!!))
        compose.onNodeWithContentDescription(text(R.string.back)).assertDoesNotExist()
        compose.onNode(page).assertDoesNotExist()
        val moveViewport = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
        assertTrue(close.assertIsDisplayed().getUnclippedBoundsInRoot().top >= moveViewport.getUnclippedBoundsInRoot().bottom)
        compose.onNodeWithText(text(R.string.worktree_move_source, first.worktree)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.worktree_current)).assertIsDisplayed()
        compose.onAllNodesWithText(text(R.string.session_move_here)).assertCountEquals(1)
        compose.onNodeWithText(text(R.string.session_move_changes)).assertDoesNotExist()
        capture("worktree-move")
        action(R.string.session_move_here).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.session_move_queued)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.session_move_complete)).assertDoesNotExist()
        action(R.string.session_move_here).assertDoesNotExist()
        capture("worktree-move-requested")

        compose.runOnIdle {
            assertEquals(checkout.directory, requestedDirectory)
            assertEquals(0, newSessions)
            state.value = loaded.copy(projects = listOf(first), movingSession = session, worktrees = emptyList(),
                openRevision = 2)
        }
        compose.onNodeWithText(text(R.string.worktree_no_move_destination)).performScrollTo().assertIsDisplayed()
        action(R.string.session_move_here).assertDoesNotExist()
        close.performClick()
        compose.runOnIdle { assertEquals(1, dismissals) }
    }

    @Test fun desktopManagerClosesFromTheHeaderButBackFromCreateReturnsToTheList() {
        val state = mutableStateOf(loaded)
        var creations = 0
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSettingsDesktopLayout provides true) {
                    WorktreeDialog(
                        state.value, true,
                        onDismiss = { state.value = state.value.copy(visible = false) },
                        onProject = {}, onRefresh = {}, onCreate = { _, _, _, _ -> creations++ },
                        onRemove = {}, onReset = {}, onNewSession = {}, onMove = { _, _ -> },
                        onUpdateProject = { _, _, _, _ -> }, onInitializeGit = {},
                    )
                }
            }
        }
        val closeMatch = hasContentDescription(text(R.string.close))
        compose.onAllNodes(closeMatch).assertCountEquals(1)
        compose.onNodeWithTag("worktreePage").assertDoesNotExist()
        val close = compose.onNode(closeMatch)
        val viewport = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
        assertTrue(close.assertIsDisplayed().getUnclippedBoundsInRoot().bottom <= viewport.getUnclippedBoundsInRoot().top)
        action(R.string.worktree_create).performClick()
        close.assertDoesNotExist()
        compose.onNodeWithContentDescription(text(R.string.back)).assertIsDisplayed().performClick()
        close.assertIsDisplayed().performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, creations) }
    }

    @Test fun compactCreateKeepsHeadingAndActionsAboveIme() {
        val state = mutableStateOf(loaded)
        var modes = 0
        var submitted: List<String>? = null
        var sessions = 0
        val created = WorkspaceWorktree("/worktrees/new", "New checkout", "feature/new")
        compose.setContent {
            MaterialTheme {
                WorktreeDialog(
                    state.value, true, onDismiss = {}, onProject = {}, onRefresh = {}, onCreate = { name, branch, from, parent ->
                        submitted = listOf(name, branch, from, parent)
                        modes++
                        state.value = if (modes == 1) state.value.copy(operationFailure = WorktreeOperationFailure(
                            WorktreeOperation(WorktreeAction.CREATE, first.worktree), "Fixture conflict",
                        )) else state.value.copy(
                            operationFailure = null, worktrees = state.value.worktrees + created,
                            creationRevision = 1, createdDirectory = created.directory,
                            completedOperation = WorktreeOperation(WorktreeAction.CREATE, created.directory),
                        )
                    }, onRemove = {}, onReset = {}, onNewSession = { sessions++ }, onMove = { _, _ -> },
                    onUpdateProject = { _, _, _, _ -> }, onInitializeGit = {},
                )
            }
        }
        action(R.string.worktree_create).performClick()
        compose.onNodeWithText(text(R.string.worktree_branch)).assertDoesNotExist()
        action(R.string.schedule_advanced_show).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.worktree_branch)).assertExists()
        val name = compose.onNodeWithTag("worktreeCreateName")
        name.performScrollTo()
        if (captureEnabled) name.performTouchInput { click() }
        name.performTextReplacement("user-checkout")
        if (captureEnabled) {
            compose.waitUntil(10_000, ::imeVisible)
            compose.onNodeWithTag("worktreeHeading").assertIsDisplayed()
            compose.onNodeWithTag("worktreeFormActions").assertIsDisplayed()
            action(R.string.worktree_create).assertIsDisplayed()
            capture("worktree-create-ime")
        }
        compose.onNodeWithTag("worktreeHeading").assertTextContains(text(R.string.worktree_create))
        action(R.string.worktree_create).performClick()
        name.assertTextContains("user-checkout")
        compose.runOnIdle { assertEquals(listOf("user-checkout", "", "", ""), submitted) }
        action(R.string.retry).performClick()
        compose.onNodeWithTag("worktreeHeading").assertTextContains(text(R.string.worktrees_title))
        compose.onNodeWithText(text(R.string.worktree_created)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, modes); assertEquals(0, sessions) }
        action(R.string.worktree_create).performClick()
        name.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }

    @Test fun failedReadAndDisconnectNeverPretendTheProjectListIsEmpty() {
        val state = mutableStateOf(WorktreeUiState(visible = true, readError = "Fixture read failed"))
        val connected = mutableStateOf(true)
        var retries = 0
        var connections = 0
        compose.setContent {
            MaterialTheme {
                WorktreeDialog(
                    state.value, connected.value, onDismiss = {}, onProject = {}, onRefresh = {}, onCreate = { _, _, _, _ -> },
                    onRemove = {}, onReset = {}, onNewSession = {}, onMove = { _, _ -> }, onUpdateProject = { _, _, _, _ -> },
                    onInitializeGit = {}, onRetryRead = {
                        retries++
                        state.value = state.value.copy(readError = null, catalogLoaded = true, entriesLoaded = true)
                    }, onConnect = { connections++ },
                )
            }
        }
        compose.onNodeWithText(text(R.string.worktree_load_failed)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.worktree_no_projects)).assertDoesNotExist()
        compose.runOnIdle { connected.value = false }
        compose.onNodeWithText(text(R.string.chat_server_disconnected)).assertIsDisplayed()
        action(R.string.retry).assertDoesNotExist()
        action(R.string.connect).performClick()
        compose.runOnIdle {
            assertEquals(1, connections)
            assertEquals(0, retries)
            connected.value = true
        }
        action(R.string.retry).performClick()
        compose.onNodeWithText(text(R.string.worktree_load_failed)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.worktree_no_projects)).assertIsDisplayed()
    }

    @Test fun destructiveActionsShowOnlyTheSelectedBackendAndNeverApplyToTheRoot() {
        val state = mutableStateOf(loaded.copy(v2 = false, projects = listOf(first)))
        val resets = mutableListOf<String>()
        val removals = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                WorktreeDialog(
                    state.value, true, onDismiss = {}, onProject = {}, onRefresh = {}, onCreate = { _, _, _, _ -> },
                    onRemove = { removals += it.directory }, onReset = { resets += it.directory },
                    onNewSession = {}, onMove = { _, _ -> }, onUpdateProject = { _, _, _, _ -> }, onInitializeGit = {},
                )
            }
        }
        fun rowMenu() = compose.onNodeWithContentDescription(text(R.string.worktree_row_actions, checkout.name!!))
            .performScrollTo().performClick()
        compose.onNodeWithContentDescription(text(R.string.worktree_row_actions, text(R.string.worktree_root)))
            .assertDoesNotExist()
        compose.onNodeWithText(text(R.string.worktree_reset)).assertDoesNotExist()
        rowMenu()
        action(R.string.worktree_reset).performClick()
        compose.onNodeWithText(text(R.string.worktree_reset_confirm)).assertIsDisplayed()
        compose.onNodeWithText(checkout.directory).assertIsDisplayed()
        action(R.string.cancel).performClick()
        rowMenu()
        action(R.string.delete).performClick()
        compose.onNodeWithText(text(R.string.worktree_remove_confirm_v1)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.worktree_remove_confirm_v2)).assertDoesNotExist()
        action(R.string.cancel).performClick()
        compose.runOnIdle { state.value = loaded.copy(projects = listOf(first), openRevision = 1) }
        rowMenu()
        action(R.string.worktree_reset).assertDoesNotExist()
        action(R.string.delete).performClick()
        compose.onNodeWithText(text(R.string.worktree_remove_confirm_v2)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.worktree_remove_confirm_v1)).assertDoesNotExist()
        compose.runOnIdle { assertTrue(resets.isEmpty()); assertTrue(removals.isEmpty()) }
        action(R.string.delete).performClick()
        compose.runOnIdle { assertEquals(listOf(checkout.directory), removals) }
    }

    private fun awaitOne(matcher: SemanticsMatcher) {
        compose.waitUntil(10_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
    }

    private fun withSessionNavigation(
        desktop: Boolean,
        projects: List<Project> = listOf(first),
        raceSessionCreates: Boolean = false,
        expectWorktreeRequest: Boolean = true,
        verify: (NavHostController, NavigationFixture) -> Unit,
    ) {
        val fixture = NavigationFixture(projects, raceSessionCreates)
        val render = mutableStateOf(true)
        try {
            compose.setContent {
                if (render.value) fixture.Host(desktop)
            }
            compose.runOnIdle { fixture.nav.navigate(Screen.SessionList.createRoute(fixture.server.id)) }
            awaitOne(hasText(session.title!!))
            verify(fixture.nav, fixture)
            fixture.assertExpectedRequests(expectWorktreeRequest)
        } finally {
            compose.runOnIdle { render.value = false }
            compose.runOnIdle { fixture.close() }
        }
    }

    private class NavigationOwner(val restoredState: Bundle? = null) : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    /** Shares the production destinations' saved-server binding; no sockets. */
    private inner class NavigationFixture(initialProjects: List<Project>, raceSessionCreates: Boolean) {
        val unread = mutableStateOf<Map<String, Set<String>>>(emptyMap())
        private val owner = mutableStateOf(NavigationOwner())
        lateinit var nav: NavHostController
            private set
        lateinit var shares: SharedDraftNavigation
            private set
        var modelsCreated = 0
            private set
        var latestSessionListModel: SessionListViewModel? = null
            private set
        @Volatile private var projects = initialProjects
        val createRace = if (raceSessionCreates) SessionCreateRace() else null

        @Composable
        fun Host(desktop: Boolean) {
            val generation = owner.value
            key(generation) {
                val controller = rememberNavController()
                nav = controller
                if (runCatching { controller.graph }.isFailure) generation.restoredState?.let(controller::restoreState)
                val shareState = SharedDraftNavigation.remember()
                shares = shareState
                dev.minios.ocremote.ui.theme.OpenCodeTheme(darkTheme = true) {
                    CompositionLocalProvider(
                        LocalSettingsDesktopLayout provides desktop,
                        dev.minios.ocremote.ui.components.LocalUnreadSessions provides unread.value,
                        LocalViewModelStoreOwner provides generation,
                    ) {
                        NavHost(
                            controller,
                            startDestination = "worktree-fixture-home",
                            enterTransition = { EnterTransition.None },
                            exitTransition = { ExitTransition.None },
                        ) {
                            composable("worktree-fixture-home") { Text("Fixture home") }
                            composable(Screen.ServerSettings.routePattern, Screen.ServerSettings.arguments) { Text("Settings") }
                            sessionDestinations(
                                nav = controller,
                                savedServers = savedServers,
                                recovery = recovery,
                                isConnected = { it == server.id },
                                isConnecting = { false },
                                connect = { _, _ -> error("Fixture is already connected") },
                                shares = shareState,
                                settings = settings,
                                sessions = { events.sessions.value },
                                isForeground = { true },
                                currentEntryId = { controller.currentBackStackEntry?.id },
                                ownerTabKey = { null },
                                voiceCallRuntime = null,
                                voiceAssistantConfigured = null,
                                openVoice = { error("No voice in the worktree fixture") },
                                chrome = SessionChatChrome(
                                    desktopTabs = false,
                                    tabsOverlayVisible = { false },
                                    openTabCount = { 0 },
                                    requestedTabAction = { null },
                                    onTabActionHandled = {},
                                    onTerminalFocusChange = {},
                                    onOpenTabs = {},
                                    onAddServer = {},
                                ),
                                onWebOpeningFailed = { error("No web navigation in the worktree fixture") },
                                sessionListViewModel = { model() },
                            )
                            if (createRace != null) {
                                // The production callbacks still navigate using the real Chat route.
                                // Don't mount the unrelated Chat/Hilt stack or consume the tested share.
                                composable(Screen.Chat.routePattern, Screen.Chat.arguments) { entry ->
                                    val sessionId = requireNotNull(entry.arguments?.getString(ServerRouteArgument.SESSION_ID.key))
                                    Text(fixtureChat(sessionId))
                                }
                            }
                        }
                    }
                }
            }
        }

        // A fresh controller/store with only parcelled nav and SavedStateHandle data retained.
        fun recreateOwner(newProjects: List<Project> = projects) {
            val snapshot = requireNotNull(nav.saveState())
            val parcel = Parcel.obtain()
            val restored = try {
                parcel.writeBundle(snapshot)
                parcel.setDataPosition(0)
                requireNotNull(parcel.readBundle(javaClass.classLoader))
            } finally {
                parcel.recycle()
            }
            owner.value.viewModelStore.clear()
            projects = newProjects
            owner.value = NavigationOwner(restored)
        }

        private val context = instrumentation.targetContext
        private val json = NetworkModule.provideJson()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val requests = CopyOnWriteArrayList<Pair<HttpMethod, String>>()
        val server = ServerConfig(
            id = "worktree-${UUID.randomUUID()}",
            url = "https://${UUID.randomUUID()}.invalid",
            name = "Workstation",
            localConnectionRevision = UUID.randomUUID().toString(),
        )
        val savedServers = MutableStateFlow<SavedServerRegistry>(SavedServerRegistry.Available(listOf(server)))
        val events = ServerEventStore(scope)
        private val connection = ServerConnectionStateRepository().apply {
            updateConfigurations(listOf(server))
            updateConnectedServerIds(setOf(server.id))
        }
        val recovery = SavedServerRecovery(
            retryRead = { error("No saved-server read failure") },
            authenticationRequired = connection.authenticationRequired,
            edit = { error("No authentication failure") },
            reconnect = { _, _ -> error("Fixture is already connected") },
        )
        val settings = SettingsRepository(object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                transform(data.value).also { data.value = it }
        }, json, context)

        private fun projectPayload() = JsonArray(projects.map { project ->
            buildJsonObject {
                put("id", project.id)
                put("canonical", project.worktree)
                put("name", project.name)
                put("vcs", "git")
            }
        }).toString()
        private val sessionPayload = """{"data":[${json.encodeToJsonElement(session)}]}"""
        private val engine = object : HttpClientEngineBase("worktree-navigation-fixture") {
            override val config = HttpClientEngineConfig()
            override val dispatcher = Dispatchers.IO

            @OptIn(InternalAPI::class)
            override suspend fun execute(data: HttpRequestData): HttpResponseData {
                val path = data.url.encodedPath
                requests += data.method to path
                val body = if (data.method == HttpMethod.Post && path == "/api/session" && createRace != null) {
                    createdSessionPayload(data, createRace)
                } else {
                    check(data.method == HttpMethod.Get) { "Unexpected mutation: ${data.method.value} $path" }
                    when (path) {
                        "/api/info" -> """{"version":"2.2.5"}"""
                        "/api/location" -> """{"home":"/repos","directory":"${first.worktree}"}"""
                        "/api/project" -> projectPayload()
                        "/api/session" -> sessionPayload
                        "/api/session/active" -> """{"data":{}}"""
                        "/api/worktree" -> if (data.url.parameters["projectID"] == first.id) {
                            """[${json.encodeToJsonElement(checkout)}]"""
                        } else {
                            "[]"
                        }
                        else -> error("Unexpected fixture request: $path")
                    }
                }
                return HttpResponseData(
                    HttpStatusCode.OK, GMTDate(), headersOf(HttpHeaders.ContentType, "application/json"),
                    HttpProtocolVersion.HTTP_1_1, ByteReadChannel(body), callContext(),
                )
            }
        }
        private val client = HttpClient(engine) { install(ContentNegotiation) { json(json) } }
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(context))

        private suspend fun createdSessionPayload(request: HttpRequestData, race: SessionCreateRace): String {
            val body = String((request.body as OutgoingContent.ByteArrayContent).bytes(), Charsets.UTF_8)
            val directory = requireNotNull(json.parseToJsonElement(body).jsonObject["location"]
                ?.jsonObject?.get("directory")?.jsonPrimitive?.content)
            race.requestDirectories += directory
            val result = when (directory) {
                checkout.directory -> {
                    race.releaseEarlier.await()
                    race.earlier
                }
                first.worktree -> {
                    race.releaseIntended.await()
                    race.intended
                }
                else -> error("Unexpected session directory: $directory")
            }
            return """{"data":${json.encodeToJsonElement(result)}}"""
        }

        // Use exactly the destination-provided owner/key, replacing only Hilt construction.
        @Composable
        fun model(): SessionListViewModel = viewModel<SessionListViewModel>(key = serverViewModelKey<SessionListViewModel>()) {
            modelsCreated++
            SessionListViewModel(createSavedStateHandle(), events, api, settings, connection, context, json, server)
                .also { latestSessionListModel = it }
        }

        fun assertExpectedRequests(expectWorktreeRequest: Boolean) {
            if (expectWorktreeRequest) assertTrue("Expected the real worktree API to load: $requests", (HttpMethod.Get to "/api/worktree") in requests)
            assertTrue("Unexpected fixture requests: $requests", requests.all { (method, path) ->
                if (method == HttpMethod.Post) createRace != null && path == "/api/session"
                else method == HttpMethod.Get && path in setOf(
                    "/api/info", "/api/location", "/api/project", "/api/session", "/api/session/active", "/api/worktree",
                )
            })
        }

        fun close() {
            owner.value.viewModelStore.clear()
            scope.cancel()
            client.close()
            engine.close()
        }
    }

    private inner class SessionCreateRace {
        val earlier = session.copy(id = "earlier-worktree-session", directory = checkout.directory)
        val intended = session.copy(id = "intended-shared-session")
        val requestDirectories = CopyOnWriteArrayList<String>()
        val releaseEarlier = CompletableDeferred<Unit>()
        val releaseIntended = CompletableDeferred<Unit>()
    }

    private fun imeVisible(): Boolean = ParcelFileDescriptor.AutoCloseInputStream(
        instrumentation.uiAutomation.executeShellCommand("dumpsys input_method"),
    ).bufferedReader().use { output ->
        output.lineSequence().any { it.contains("mInputShown=true") }
    }

    private fun capture(name: String) {
        if (!captureEnabled) return
        compose.waitForIdle()
        val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(instrumentation.targetContext.cacheDir, "followup-$name.png").outputStream().use {
                assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            screenshot.recycle()
        }
    }
}
