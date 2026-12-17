package dev.minios.ocremote.ui.screens.server

import android.app.Activity
import android.app.Instrumentation
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.testing.RussianFixtureActivity
import dev.minios.ocremote.ui.screens.server.ProviderAuthHttpFixture.Companion.ATTEMPT_ID
import dev.minios.ocremote.ui.screens.server.ProviderAuthHttpFixture.Companion.BROWSER_URL
import dev.minios.ocremote.ui.screens.server.ProviderAuthHttpFixture.Companion.DEVICE_CODE
import dev.minios.ocremote.ui.screens.server.ProviderAuthHttpFixture.Companion.ENV_LABEL
import dev.minios.ocremote.ui.screens.server.ProviderAuthHttpFixture.Companion.INTEGRATION_PATH
import dev.minios.ocremote.ui.screens.server.ProviderAuthHttpFixture.Companion.METHOD_ID
import dev.minios.ocremote.ui.screens.server.ProviderAuthHttpFixture.Mode
import dev.minios.ocremote.ui.screens.server.ProviderAuthHttpFixture.Status
import dev.minios.ocremote.ui.screens.server.ProviderAuthHttpFixture.Write
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

class ProviderAuthDialogTest {
    @get:Rule val compose = createAndroidComposeRule<RussianFixtureActivity>()

    private lateinit var fixture: ProviderAuthHttpFixture
    private var primary = Color.Unspecified
    private var browserUnavailable = false
    private val openedUrls = mutableListOf<String>()
    // Platform dialog windows provide their own Compose URI handler and clipboard.
    // Observe and block the actual browser intent before it can leave the test process.
    private val browser = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
            if (intent.action != Intent.ACTION_VIEW) return null
            if (browserUnavailable) throw ActivityNotFoundException("Fixture: no browser")
            openedUrls += checkNotNull(intent.dataString)
            return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        }
    }

    @Before fun interceptBrowser() {
        InstrumentationRegistry.getInstrumentation().addMonitor(browser)
    }

    @After fun closeFixture() {
        InstrumentationRegistry.getInstrumentation().removeMonitor(browser)
        if (::fixture.isInitialized) {
            fixture.close()
            assertEquals(emptyList<String>(), fixture.unexpectedRequests.toList())
        }
    }

    @Test fun deviceCodeIsProminentCopyableAndCompletesThroughStatus() {
        show(Mode.DEVICE)
        select(Mode.DEVICE)
        waitForText(DEVICE_CODE)

        assertEquals("Введите этот код на сайте:", label(R.string.server_settings_oauth_device_code_hint))
        assertEquals("Открыть в браузере", label(R.string.server_settings_oauth_open_browser))
        val hint = textLayout(label(R.string.server_settings_oauth_device_code_hint))
        val code = textLayout(DEVICE_CODE)
        assertTrue("The device code must be larger than its hint", code.layoutInput.style.fontSize > hint.layoutInput.style.fontSize)
        assertFalse("The device code must fit without clipping", code.hasVisualOverflow)
        val openBrowser = browserAction()
        assertPrimaryFill(openBrowser)
        val copyCode = compose.onNode(hasContentDescription(label(R.string.server_settings_oauth_copy_code)) and hasClickAction())
        copyCode.reveal().assertIsEnabled()
        assertNoManualEntry()
        capture("device-code")

        assertCopy(copyCode, DEVICE_CODE)
        openBrowser.reveal().performClick()
        compose.runOnIdle { assertEquals(listOf(BROWSER_URL), openedUrls) }

        fixture.status = Status.COMPLETE
        assertCompleted()
        assertEquals(listOf(methodWrite("oauth")), fixture.writesSnapshot)
    }

    @Test fun browserOnlyAuthorizationHasNoCodeEntryOrSubmit() {
        show(Mode.BROWSER)
        select(Mode.BROWSER)
        waitForText(label(R.string.server_settings_oauth_open_browser))
        node(R.string.server_settings_oauth_browser_hint).reveal()
        node(R.string.server_settings_oauth_device_code_hint).assertDoesNotExist()
        assertNoManualEntry()
        capture("browser")

        compose.runOnIdle { browserUnavailable = true }
        browserAction().performClick()
        node(R.string.websearch_open_error).reveal()
        assertCopy(compose.onNodeWithContentDescription(label(R.string.provider_auth_copy_link)).reveal(), BROWSER_URL)
        compose.runOnIdle {
            assertTrue(openedUrls.isEmpty())
            browserUnavailable = false
        }
        browserAction().performClick()
        compose.runOnIdle { assertEquals(listOf(BROWSER_URL), openedUrls) }
        fixture.status = Status.COMPLETE
        assertCompleted()
        assertEquals(listOf(methodWrite("oauth")), fixture.writesSnapshot)
    }

    @Test fun manualCodeHasCompleteActionAndDoesNotResendWhileAwaitingStatus() {
        show(Mode.MANUAL)
        select(Mode.MANUAL)
        waitForText(label(R.string.server_settings_oauth_complete))
        val complete = node(R.string.server_settings_oauth_complete).reveal().assertIsNotEnabled()
        val field = compose.onNode(hasSetTextAction()).reveal()
        node(R.string.question_submit).assertDoesNotExist()
        capture("manual-code")

        assertEquals(listOf(methodWrite("oauth")), fixture.writesSnapshot)
        field.performTextReplacement("http://127.0.0.1/callback?code=demo%2Bcallback&state=fixture-state")
        complete.reveal().assertIsEnabled().performClick()
        waitForText(label(R.string.mcp_oauth_pending))
        compose.onNode(isDialog()).assertExists()
        assertNoManualEntry()
        fixture.status = Status.COMPLETE
        assertCompleted()
        assertEquals(
            listOf(
                methodWrite("oauth"),
                Write("$INTEGRATION_PATH/connect/oauth/$ATTEMPT_ID/complete", buildJsonObject { put("code", "demo+callback") }),
            ),
            fixture.writesSnapshot,
        )
    }

    @Test fun commandRetryReadsStatusWithoutStartingTheCommandAgain() {
        show(Mode.COMMAND)
        select(Mode.COMMAND)
        compose.waitUntil(5_000) { fixture.statusReads.get() > 0 }
        node(R.string.provider_auth_command_wait).reveal()
        node(R.string.server_settings_oauth_open_browser).assertDoesNotExist()
        assertNoManualEntry()
        capture("command")

        fixture.status = Status.UNAVAILABLE
        waitForText(label(R.string.retry), timeoutMillis = 20_000)
        val retry = node(R.string.retry).reveal().assertIsEnabled()
        assertNoManualEntry()
        val failedReads = fixture.statusReads.get()
        assertEquals(listOf(methodWrite("command")), fixture.writesSnapshot)
        capture("command-status-retry")

        fixture.status = Status.COMPLETE
        retry.performClick()
        assertCompleted()
        assertTrue("Retry must read the same attempt status", fixture.statusReads.get() > failedReads)
        assertEquals(listOf(methodWrite("command")), fixture.writesSnapshot)
    }

    @Test fun apiKeyIsPasswordProtectedAndConnectsWithoutGenericSubmit() {
        show(Mode.KEY)
        waitForText(label(R.string.server_settings_api_key_placeholder))
        val key = compose.onNode(hasSetTextAction()).reveal()
            .assert(passwordField)
        val connect = node(R.string.connect).reveal().assertIsNotEnabled()
        node(R.string.question_submit).assertDoesNotExist()
        capture("api-key")

        val dummyKey = "fixture-secret-not-a-real-key"
        key.performTextReplacement(dummyKey)
        key.assert(passwordField)
        val displayed = layout(key).layoutInput.text.text
        assertTrue("The credential must render as masked glyphs", displayed.isNotEmpty() && displayed != dummyKey)
        capture("api-key-masked")
        connect.reveal().assertIsEnabled().performClick()
        assertCompleted()
        assertEquals(
            listOf(Write("$INTEGRATION_PATH/connect/key", buildJsonObject { put("key", dummyKey) })),
            fixture.writesSnapshot,
        )
    }

    @Test fun apiKeyWithExtraFieldsRequiresBothAndSendsOneRequest() {
        show(Mode.KEY_FORM)
        waitForText(label(R.string.server_settings_api_key_placeholder))
        val key = compose.onNode(hasSetTextAction() and passwordField).reveal()
        val connect = node(R.string.connect).reveal().assertIsNotEnabled()
        node(R.string.question_submit).assertDoesNotExist()
        node(R.string.form_yes).reveal().performClick()
        capture("api-key-extra-form")

        val dummyKey = "fixture-key-with-form"
        key.reveal().performTextReplacement(dummyKey)
        connect.reveal().assertIsNotEnabled()
        assertTrue(fixture.writesSnapshot.isEmpty())
        compose.onNode(hasSetTextAction() and !passwordField).reveal().performTextReplacement("fixture-org")
        connect.reveal().assertIsEnabled().performClick()
        assertCompleted()
        assertEquals(
            listOf(Write("$INTEGRATION_PATH/connect/key", buildJsonObject {
                put("key", dummyKey)
                put("answer", organizationAnswer())
            })),
            fixture.writesSnapshot,
        )
    }

    @Test fun extraFormValidatesConditionalFieldsAndSendsTypedAnswers() {
        show(Mode.FORM)
        select(Mode.FORM)
        val requiredOrganization = compose.onNodeWithText("Организация *")
        val submit = node(R.string.connect).reveal().assertIsNotEnabled()
        requiredOrganization.assertDoesNotExist()
        node(R.string.question_submit).assertDoesNotExist()
        assertTrue(fixture.writesSnapshot.isEmpty())

        node(R.string.form_yes).reveal().performClick()
        requiredOrganization.reveal()
        submit.reveal().assertIsNotEnabled()
        capture("extra-form")
        compose.onNode(hasSetTextAction()).reveal().performTextReplacement("fixture-org")
        submit.reveal().assertIsEnabled().performClick()
        assertCompleted()
        assertEquals(
            listOf(Write("$INTEGRATION_PATH/connect/external", buildJsonObject {
                put("methodID", METHOD_ID)
                put("answer", organizationAnswer())
            })),
            fixture.writesSnapshot,
        )
    }

    private fun show(mode: Mode) {
        fixture = ProviderAuthHttpFixture(compose.activity.applicationContext, mode)
        compose.setContent {
            OpenCodeTheme(darkTheme = true, dynamicColor = false) {
                val accent = MaterialTheme.colorScheme.primary
                SideEffect { primary = accent }
                Surface(Modifier.fillMaxSize()) {}
                val state by fixture.controller.state.collectAsState()
                if (state.visible) McpOAuthDialog(state, fixture.controller, connected = true)
            }
        }
        compose.runOnIdle { fixture.open() }
    }

    private fun select(mode: Mode) {
        waitForText(mode.label)
        compose.onNodeWithText(ENV_LABEL).assertDoesNotExist()
        compose.onNodeWithText(mode.label).reveal().assertIsEnabled().performClick()
    }

    private fun browserAction() = node(R.string.server_settings_oauth_open_browser).reveal().assertIsEnabled()
        .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)).assertHasClickAction()

    private fun assertCopy(action: SemanticsNodeInteraction, expected: String) {
        val clipboard = checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
        val empty = ClipData.newPlainText("Provider auth test", "")
        val previous = compose.runOnIdle {
            clipboard.primaryClip.also { clipboard.setPrimaryClip(empty) }
        }
        try {
            action.performClick()
            compose.runOnIdle { assertEquals(expected, clipboard.primaryClip?.getItemAt(0)?.text?.toString()) }
        } finally {
            compose.runOnIdle {
                if (previous != null) clipboard.setPrimaryClip(previous)
                else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) clipboard.clearPrimaryClip()
                else clipboard.setPrimaryClip(empty)
            }
        }
    }

    private fun assertPrimaryFill(action: SemanticsNodeInteraction) {
        val expected = compose.runOnIdle { primary.toArgb() }
        val pixels = action.captureToImage().toPixelMap()
        var fill = 0
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
            if (pixels[x, y].toArgb() == expected) fill++
        }
        assertTrue("Open in browser must be a filled primary action", fill > pixels.width * pixels.height / 5)
    }

    private fun assertNoManualEntry() {
        node(R.string.question_submit).assertDoesNotExist()
        node(R.string.server_settings_oauth_complete).assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
    }

    private fun assertCompleted() {
        compose.waitUntil(10_000) { fixture.completions.get() > 0 && !fixture.controller.state.value.visible }
        compose.onNode(isDialog()).assertDoesNotExist()
        assertEquals(1, fixture.completions.get())
    }

    private fun methodWrite(type: String) =
        Write("$INTEGRATION_PATH/connect/$type", buildJsonObject { put("methodID", METHOD_ID) })

    private fun organizationAnswer() = buildJsonObject {
        put("company", true)
        put("organization", "fixture-org")
    }

    private val passwordField get() = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)

    private fun label(id: Int) = compose.activity.getString(id)

    private fun node(id: Int) = compose.onNodeWithText(label(id))

    private fun waitForText(value: String, timeoutMillis: Long = 5_000) {
        compose.waitUntil(timeoutMillis) {
            compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun SemanticsNodeInteraction.reveal(): SemanticsNodeInteraction {
        if (!isDisplayed()) performScrollTo()
        return assertIsDisplayed()
    }

    private fun textLayout(text: String): TextLayoutResult =
        layout(compose.onNodeWithText(text, useUnmergedTree = true).reveal())

    private fun layout(node: SemanticsNodeInteraction): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
        return results.single()
    }

    private fun capture(mode: String) {
        if (InstrumentationRegistry.getArguments().getString("captureProviderAuthUi") != "true") return
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val configuration = compose.activity.resources.configuration
        val directory = File(instrumentation.targetContext.cacheDir, "provider-auth-ui").apply { mkdirs() }
        val profile = "${configuration.screenWidthDp}dp-${(configuration.fontScale * 100).toInt()}pct"
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(directory, "ru-$mode-$profile.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }
}
