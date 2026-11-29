package dev.minios.ocremote.ui.screens.sessions

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.NativeHardwareKeys
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.ServerArtifact
import dev.minios.ocremote.domain.model.Session
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Authored native fixtures only: no server, model, adb setup or external browser is used. */
class ArtifactDialogTest {
    @get:Rule val compose = createComposeRule()
    private val session = Session("artifact-fixture", directory = "/fixture", time = Session.Time(1, 1))
    private lateinit var manager: ArtifactManager
    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    private class Gateway : ArtifactGateway {
        var publications = 0
        var deletions = 0
        var failPublish = false
        var failReadAfterPublish = false
        val publicationStarted = CompletableDeferred<Unit>()
        var releasePublication: CompletableDeferred<Unit>? = null
        val stored = linkedMapOf<String, ServerArtifact.Content>()
        override suspend fun requireAvailable(target: ArtifactTarget, force: Boolean) = Unit
        override suspend fun providers(target: ArtifactTarget) = listOf(ServerArtifact.Provider("local", "Local", listOf("static"), true))
        override suspend fun list(target: ArtifactTarget) = stored.values.map { it.info }
        override suspend fun read(target: ArtifactTarget, id: String): ServerArtifact.Content {
            if (failReadAfterPublish && publications > 0) throw IOException("fixture read")
            return stored.getValue(id)
        }
        override suspend fun publish(target: ArtifactTarget, id: String?, text: ArtifactDraftText): ServerArtifact {
            publications++
            publicationStarted.complete(Unit)
            releasePublication?.await()
            if (failPublish) throw IOException("fixture publish")
            return ServerArtifact(id ?: "art_fixture", "local", target.sessionId, text.title, text.entry,
                "/api/experimental/artifacts/art_fixture/view/", ServerArtifact.Time(1, 2)).also {
                stored[it.id] = ServerArtifact.Content(it, text.files)
            }
        }
        override suspend fun remove(target: ArtifactTarget, id: String) { deletions++; stored.remove(id) }
    }

    private fun fixtureManager(scope: CoroutineScope, gateway: Gateway): ArtifactManager =
        ArtifactManager(scope, gateway, { true }, emptyFlow(), MutableStateFlow(listOf(session)),
            serverUrl = "https://server.example", canOpen = { true })

    private fun show(gateway: Gateway = Gateway()): Gateway {
        compose.setContent {
            val scope = rememberCoroutineScope()
            val current = remember(scope, gateway) { fixtureManager(scope, gateway) }
            SideEffect { manager = current }
            val state by current.state.collectAsState()
            LaunchedEffect(current) { current.open(session) }
            CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                override fun openUri(uri: String) { throw IllegalStateException("fixture has no browser") }
            }) {
                MaterialTheme { if (state.visible) ArtifactDialog(state, true, current) }
            }
        }
        compose.waitForIdle()
        return gateway
    }

    private fun createDraft() {
        compose.onNodeWithTag("artifact-create").performScrollTo().performClick()
        compose.onNodeWithTag("artifact-title").performScrollTo().performTextInput("Result")
        compose.onNodeWithTag("artifact-settings-toggle").performClick()
        compose.onNodeWithTag("artifact-file-editor").performTextInput("<h1>Keep this</h1>")
    }

    @Test fun switchingSelectedFileAndDismissingPreservesCompleteEditorText() {
        show(); createDraft()
        compose.onNodeWithContentDescription(label(R.string.artifacts_add_file)).performClick()
        compose.onNodeWithTag("artifact-new-file").performTextInput("second.txt")
        // Heading and action share text; only the button has a click action.
        compose.onNode(hasText(label(R.string.artifacts_add_file)) and hasClickAction()).performClick()
        compose.onNodeWithTag("artifact-file-editor").performTextInput("Second file text")
        if (compose.onAllNodesWithTag("artifact-files-toggle").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("artifact-files-toggle").performClick()
        }
        compose.onNodeWithTag("artifact-file:index.html").performScrollTo().performClick()
        compose.onNodeWithTag("artifact-file-editor").assertTextContains("<h1>Keep this</h1>")
        compose.onNodeWithText(label(R.string.close)).performClick()
        compose.runOnIdle { manager.open(session) }
        compose.onNodeWithTag("artifact-settings-toggle").performClick()
        compose.onNodeWithTag("artifact-file-editor").assertTextContains("<h1>Keep this</h1>")
        compose.runOnIdle { assertEquals("Second file text", manager.state.value.files["second.txt"]) }
    }

    @Test fun failedPublicationKeepsEditorAndNeverEnablesAnUncertainReplay() {
        val release = CompletableDeferred<Unit>()
        val gateway = show(Gateway().also { it.failPublish = true; it.releasePublication = release })
        createDraft()
        // Settle the native keyboard before scrolling: Compose idle alone does not stabilize IME insets.
        NativeHardwareKeys(compose, dialog = true).hideIme()
        val publish = compose.onNodeWithTag("artifact-publish")
        publish.performScrollTo().assertIsEnabled().performClick()
        compose.waitUntil(5_000) { gateway.publicationStarted.isCompleted }
        publish.assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(1, gateway.publications)
            assertTrue(manager.state.value.working)
            release.complete(Unit)
        }
        compose.waitUntil(5_000) {
            val state = manager.state.value
            !state.working && state.draft?.uncertain == true
        }
        compose.onNodeWithText(label(R.string.artifact_publication_uncertain)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("artifact-file-editor").assertTextContains("<h1>Keep this</h1>")
        publish.performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        // Check the manager guard independently of the disabled button, even after Refresh.
        compose.runOnIdle { manager.refresh(force = true) }
        compose.waitUntil(5_000) {
            val state = manager.state.value
            !state.loading && state.availability == FeatureAvailability.AVAILABLE
        }
        publish.assertIsNotEnabled()
        compose.runOnIdle { manager.publish() }
        compose.runOnIdle {
            assertEquals(1, gateway.publications)
            assertTrue(manager.state.value.draft!!.uncertain)
        }
    }

    @Test fun acknowledgedPublicationAndRefreshErrorAreBothPresented() {
        val gateway = show(Gateway().also { it.failReadAfterPublish = true })
        createDraft()
        compose.onNodeWithTag("artifact-publish").performScrollTo().performClick()
        compose.onNodeWithTag("artifact-published-ack").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.artifact_refresh_failed)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("artifact-publish").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(1, gateway.publications)
            assertNotNull(manager.state.value.acknowledged)
            assertFalse(manager.state.value.error)
        }
    }

    @Test fun fileDeletionRequiresConfirmationAndCancelPreservesTheFile() {
        show(); createDraft()
        compose.onNodeWithContentDescription(label(R.string.artifacts_remove_file)).performClick()
        compose.onNodeWithText(label(R.string.cancel)).performClick()
        compose.onNodeWithTag("artifact-file-editor").assertTextContains("<h1>Keep this</h1>")
        compose.onNodeWithContentDescription(label(R.string.artifacts_remove_file)).performClick()
        compose.onNode(hasText(label(R.string.artifacts_remove_file)) and hasClickAction()).performClick()
        compose.runOnIdle { assertTrue(manager.state.value.files.isEmpty()); assertEquals("", manager.state.value.entry) }
    }

    @Test fun publicationDeletionIsConfirmedAndBrowserFailureOffersCopyFallback() {
        val gateway = Gateway().also {
            val info = ServerArtifact("art_existing", "local", session.id, "Existing", "index.html",
                "/api/experimental/artifacts/art_existing/view/", ServerArtifact.Time(1, 1))
            it.stored[info.id] = ServerArtifact.Content(info, mapOf("index.html" to "Existing"))
        }
        show(gateway)
        compose.onNodeWithText("Existing").performClick()
        compose.onNodeWithText(label(R.string.artifacts_open_url)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.artifact_url_failed)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.artifact_copy_url)).performScrollTo().assertHasClickAction()
        compose.onNodeWithText(label(R.string.delete)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(0, gateway.deletions) }
        compose.onNodeWithText(label(R.string.cancel)).performClick()
        compose.onNodeWithText(label(R.string.delete)).performScrollTo().performClick()
        compose.onAllNodesWithText(label(R.string.delete)).onLast().performClick()
        compose.runOnIdle { assertEquals(1, gateway.deletions) }
    }
}
