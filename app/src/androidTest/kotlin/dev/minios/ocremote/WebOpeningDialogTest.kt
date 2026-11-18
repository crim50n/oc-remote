package dev.minios.ocremote

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.domain.model.WebOpeningPreference
import dev.minios.ocremote.ui.components.LocalAmoledTheme
import dev.minios.ocremote.ui.components.WebOpeningChoiceDialog
import dev.minios.ocremote.ui.components.WebOpeningPreferenceDialog
import dev.minios.ocremote.ui.navigation.SessionWebLink
import dev.minios.ocremote.ui.navigation.SessionWebOpeningController
import dev.minios.ocremote.ui.navigation.SessionWebOpeningTarget
import dev.minios.ocremote.ui.navigation.sessionWebBrowserIntent
import dev.minios.ocremote.ui.navigation.sessionWebLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Production compact dialogs/controller with injected destinations; never starts a browser/server. */
class WebOpeningDialogTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(key: Int) = compose.onNodeWithText(context.getString(key))

    @Test fun cancellationAndBothOptionRowsRespectRememberChoiceAndSettingsReset() = withFixture { fixture ->
        compose.onNodeWithText("Open fixture").performClick()
        text(R.string.web_opening_in_app).assertIsDisplayed().assertHasClickAction()
        text(R.string.web_opening_external).assertIsDisplayed().assertHasClickAction()
        compose.onNode(isToggleable()).assertIsOff().performClick().assertIsOn()
        compose.onNodeWithContentDescription(context.getString(R.string.cancel)).performClick()
        compose.runOnIdle {
            assertEquals(WebOpeningPreference.ASK, fixture.stored)
            assertEquals(0, fixture.saves)
            assertTrue(fixture.opened.isEmpty())
        }
        compose.onNodeWithText("Open fixture").performClick()
        compose.onNode(isToggleable()).assertIsOff()
        text(R.string.web_opening_in_app).performClick()
        compose.runOnIdle {
            assertEquals(listOf(WebOpeningPreference.IN_APP to fixture.target.link), fixture.opened)
            assertEquals(0, fixture.saves)
        }
        compose.onNodeWithText("Open fixture").performClick()
        compose.onNode(isToggleable()).performClick()
        text(R.string.web_opening_external).performClick()
        compose.runOnIdle { assertEquals(WebOpeningPreference.EXTERNAL_BROWSER, fixture.stored) }
        compose.onNodeWithText("Open fixture").performClick()
        text(R.string.settings_web_opening).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, fixture.saves)
            assertEquals(listOf(WebOpeningPreference.IN_APP, WebOpeningPreference.EXTERNAL_BROWSER,
                WebOpeningPreference.EXTERNAL_BROWSER), fixture.opened.map { it.first })
        }
        compose.onNodeWithText("Preference fixture").performClick()
        text(R.string.web_opening_ask).performClick()
        compose.onNodeWithText("Open fixture").performClick()
        text(R.string.web_opening_in_app).assertIsDisplayed()
        compose.runOnIdle { assertEquals(WebOpeningPreference.ASK, fixture.stored) }
    }

    @Test fun savedExternalFailureOffersRetryAndInAppWithoutChangingSavedPreference() = withFixture { fixture ->
        compose.runOnIdle {
            fixture.stored = WebOpeningPreference.EXTERNAL_BROWSER
            fixture.failExternal = true
        }
        compose.onNodeWithText("Open fixture").performClick()
        text(R.string.web_opening_failed).assertIsDisplayed()
        text(R.string.web_opening_external).performClick()
        compose.runOnIdle { assertEquals(2, fixture.externalAttempts); assertEquals(2, fixture.failures) }
        text(R.string.web_opening_in_app).performClick()
        compose.runOnIdle {
            assertEquals(WebOpeningPreference.EXTERNAL_BROWSER, fixture.stored)
            assertEquals(0, fixture.saves)
            assertEquals(listOf(WebOpeningPreference.IN_APP to fixture.target.link), fixture.opened)
        }
    }

    @Test fun browserIntentContainsSameDisplayedSessionTargetWithoutCredentialsOrExtras() {
        for (protocol in ServerProtocol.entries) for (id in listOf("root", "child with space")) {
            val link = sessionWebLink("https://username:password@server.example/proxy%20path?token=secret#private", protocol, id)!!
            val intent = sessionWebBrowserIntent(link)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(setOf(Intent.CATEGORY_BROWSABLE), intent.categories)
            assertEquals(link.url, intent.dataString)
            assertNull(intent.extras)
            assertTrue(intent.dataString!!.startsWith("https://server.example/proxy%20path/server/"))
            assertFalse(intent.dataString!!.contains("password"))
            assertFalse(intent.dataString!!.contains("?"))
            assertFalse(intent.dataString!!.contains("#"))
        }
    }

    @Test fun chooserLayoutAndScreenshots() {
        val theme = mutableStateOf(0)
        compose.setContent {
            MaterialTheme(colorScheme = if (theme.value == 0) lightColorScheme() else darkColorScheme()) {
                CompositionLocalProvider(
                    LocalAmoledTheme provides (theme.value == 2),
                ) {
                    WebOpeningChoiceDialog(onChoose = { _, _ -> }, onDismiss = {})
                }
            }
        }
        for (mode in 0..2) {
            compose.runOnIdle { theme.value = mode }
            text(R.string.web_opening_in_app).assertIsDisplayed().assertHasClickAction()
            text(R.string.web_opening_external).assertIsDisplayed().assertHasClickAction()
            val toggle = compose.onNode(isToggleable()).assertIsOff()
            text(R.string.web_opening_remember).performClick()
            toggle.assertIsOn().performClick().assertIsOff()
            val name = listOf("light", "dark", "amoled")[mode]
            saveScreenshot(name)
        }
    }

    private fun saveScreenshot(name: String) {
        compose.waitForIdle()
        val file = File(context.getExternalFilesDir(null), "web-chooser-$name.png")
        InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().also { bitmap ->
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cp ${file.absolutePath} /data/local/tmp/web-chooser-$name.png")
            .use { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes() }
    }

    private fun withFixture(test: (Fixture) -> Unit) {
        val fixture = Fixture()
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalAmoledTheme provides true) {
                    if (fixture.render.value) {
                        val state by fixture.controller.state.collectAsState()
                        Column {
                            TextButton(onClick = fixture.controller::request) { Text("Open fixture") }
                            TextButton(onClick = { fixture.settings.value = true }) { Text("Preference fixture") }
                        }
                        if (state.choosing) WebOpeningChoiceDialog(fixture.controller::choose,
                            fixture.controller::dismiss, state.busy, state.failed)
                        if (fixture.settings.value) WebOpeningPreferenceDialog(
                            fixture.stored,
                            onSelected = { fixture.stored = it; fixture.settings.value = false },
                            onDismiss = { fixture.settings.value = false },
                        )
                    }
                }
            }
        }
        try { test(fixture) } finally {
            compose.runOnIdle { fixture.render.value = false; fixture.scope.cancel() }
        }
    }

    private class Fixture {
        val render = mutableStateOf(true)
        val settings = mutableStateOf(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val target = SessionWebOpeningTarget(sessionWebLink("https://server.example/proxy", ServerProtocol.V2, "child")!!, 1)
        var stored = WebOpeningPreference.ASK
        var saves = 0
        var failures = 0
        var failExternal = false
        var externalAttempts = 0
        val opened = mutableListOf<Pair<WebOpeningPreference, SessionWebLink>>()
        val controller = SessionWebOpeningController(scope, { target }, { stored }, { stored = it; saves++ },
            { opened += WebOpeningPreference.IN_APP to it },
            {
                externalAttempts++
                if (failExternal) throw ActivityNotFoundException("Fixture has no browser handler")
                opened += WebOpeningPreference.EXTERNAL_BROWSER to it
            }, { failures++ })
    }
}
