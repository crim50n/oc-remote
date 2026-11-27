package dev.minios.ocremote

import android.view.KeyEvent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key as formKey
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.PairingCredentials
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.ui.screens.home.ServerDialog
import dev.minios.ocremote.ui.screens.home.ServerFormController
import dev.minios.ocremote.ui.screens.home.ServerFormSaveStatus
import dev.minios.ocremote.ui.screens.home.ServerFormValues
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ServerDialogHardwareSubmitTest {
    @get:Rule val compose = createComposeRule()
    private fun label(id: Int, vararg args: String) =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(id, *args)
    private fun field(id: Int) = compose.onNodeWithText(label(id)).performScrollTo()
    private val keys by lazy { NativeHardwareKeys(compose, dialog = true) }
    private fun key(code: Int, action: Int, repeat: Int = 0) = keys.send(code, action, repeat)

    private fun verifyManualField(fieldId: Int, code: Int, editing: Boolean = false) {
        val saved = mutableListOf<List<String>>()
        val saving = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                ServerDialog(
                    server = if (editing) ServerConfig(id = "fixture", url = "https://before.example") else null,
                    onDismiss = {},
                    onSave = { name, url, username, password, _ ->
                        if (!saving.value) {
                            saving.value = true // Fake owner holds persistence until after this test.
                            saved += listOf(name, url, username, password)
                        }
                    },
                    onPair = { _, _ -> error("Manual Save must not redeem a pairing token") },
                    saving = saving.value,
                )
            }
        }
        field(R.string.server_name).performTextReplacement("Fixture")
        field(R.string.server_url).performTextReplacement("https://fixture.example:4096")
        field(R.string.server_username).performTextReplacement("fixture-user")
        field(R.string.server_password).performTextReplacement("fixture-password")
        keys.focus(field(fieldId))
        key(code, KeyEvent.ACTION_DOWN)
        key(code, KeyEvent.ACTION_DOWN, repeat = 1)
        key(code, KeyEvent.ACTION_UP)
        compose.onNodeWithText(label(R.string.server_save)).assertIsNotEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf(listOf("Fixture", "https://fixture.example:4096", "fixture-user", "fixture-password")), saved)
        }
    }

    @Test fun newServerUrlEnterSubmitsExactlyOnce() = verifyManualField(R.string.server_url, KeyEvent.KEYCODE_ENTER)
    @Test fun newServerNameNumpadEnterSubmitsExactlyOnce() = verifyManualField(R.string.server_name, KeyEvent.KEYCODE_NUMPAD_ENTER)
    @Test fun newServerUsernameEnterSubmitsExactlyOnce() = verifyManualField(R.string.server_username, KeyEvent.KEYCODE_ENTER)
    @Test fun editedServerPasswordNumpadEnterSubmitsExactlyOnce() =
        verifyManualField(R.string.server_password, KeyEvent.KEYCODE_NUMPAD_ENTER, editing = true)

    @Test fun invalidHardwareSubmitShowsButtonValidationAndCanRetryWithNormalizedDefaults() {
        val saved = mutableListOf<List<String>>()
        compose.setContent {
            MaterialTheme {
                ServerDialog(null, {}, { name, url, username, _, _ -> saved += listOf(name, url, username) },
                    onPair = { _, _ -> error("No pairing expected") })
            }
        }
        val example = label(R.string.server_url_example,
            if (BuildConfig.IS_PLAY) "https://my-server.example" else "http://192.168.0.10:4096")
        compose.onNodeWithText(example).performScrollTo().assertIsDisplayed()
        keys.focus(field(R.string.server_url))
        key(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN)
        key(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP)
        compose.onNodeWithText(label(R.string.server_url_required)).assertIsDisplayed()
        compose.onNodeWithText(example).assertDoesNotExist()
        field(R.string.server_url).performTextReplacement("http://")
        compose.onNodeWithText(label(R.string.server_save)).performClick()
        compose.onNodeWithText(label(R.string.server_invalid_url)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.server_save)).assertIsEnabled()
        compose.runOnIdle { assertEquals(0, saved.size) }
        if (BuildConfig.IS_PLAY) {
            field(R.string.server_url).performTextReplacement("http://retry.example:4096")
            compose.onNodeWithText(label(R.string.server_save)).performClick()
            compose.onNodeWithText(label(R.string.server_url_https_required)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(example).assertDoesNotExist()
            compose.runOnIdle { assertEquals(0, saved.size) }
        }
        // Omitted schemes default to HTTP, allowed for an exact loopback host in both flavors.
        field(R.string.server_url).performTextReplacement("127.0.0.1:4096")
        field(R.string.server_username).performTextReplacement("")
        keys.focus(field(R.string.server_username))
        key(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_DOWN)
        key(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle {
            assertEquals(listOf(listOf("127.0.0.1:4096", "http://127.0.0.1:4096", "opencode")), saved)
        }
    }

    @Test fun pairingEnterRedeemsOnceBlocksSaveWhilePendingAndStillRequiresExplicitSave() {
        val release = CompletableDeferred<PairingCredentials>()
        var redemptions = 0
        val saved = mutableListOf<List<String>>()
        compose.setContent {
            MaterialTheme {
                ServerDialog(null, {}, { _, url, _, password, _ -> saved += listOf(url, password) },
                    onPair = { _, _ -> redemptions++; release.await() })
            }
        }
        field(R.string.server_url).performTextReplacement("https://fixture.example")
        field(R.string.server_pairing_input).performTextInput("fixture-code")
        keys.focus(field(R.string.server_pairing_input))
        key(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN)
        key(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_DOWN, repeat = 2)
        key(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP)
        compose.onNodeWithText(label(R.string.server_save)).assertIsNotEnabled().performClick()
        compose.onNodeWithText(label(R.string.server_pairing_redeem)).assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(1, redemptions)
            assertEquals(0, saved.size)
            release.complete(PairingCredentials("https://paired.example", "fixture-token"))
        }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(0, saved.size) }
        keys.focus(field(R.string.server_name))
        key(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_DOWN)
        key(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle {
            assertEquals(1, redemptions)
            assertEquals(listOf(listOf("https://paired.example", "fixture-token")), saved)
        }
    }

    @Test fun persistenceFailureKeepsTypedCredentialsAndHardwareRetryCanSucceed() {
        var attempts = 0
        val submitted = mutableListOf<ServerFormValues>()
        compose.setContent {
            val scope = rememberCoroutineScope()
            val controller = remember {
                ServerFormController(scope, { _, values ->
                    submitted += values
                    if (++attempts == 1) throw IOException("Fixture credential-bearing error must not be displayed")
                }, {}).apply { open() }
            }
            val form by controller.state.collectAsState()
            MaterialTheme {
                if (form.visible) formKey(form.generation) {
                    val generation = form.generation
                    ServerDialog(form.editingServer, { controller.close(generation) },
                        onSave = { name, url, username, password, autoConnect ->
                            controller.submit(generation, ServerFormValues(name, url, username, password, autoConnect))
                        },
                        onPair = { _, _ -> error("No pairing expected") },
                        saving = form.isSaving, saveFailed = form.saveStatus == ServerFormSaveStatus.ERROR)
                }
            }
        }
        val retryUrl = "https://retry.example:4096"
        field(R.string.server_url).performTextReplacement(retryUrl)
        field(R.string.server_password).performTextReplacement("retained-fixture-secret")
        compose.onNodeWithText(label(R.string.server_save)).performClick()
        compose.onNodeWithText(label(R.string.error_unknown)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Fixture credential-bearing error must not be displayed").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.server_save)).assertIsEnabled()
        keys.focus(field(R.string.server_url).assertTextContains(retryUrl))
        key(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_DOWN)
        key(KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.ACTION_UP)
        compose.runOnIdle {
            assertEquals(2, attempts)
            assertEquals(submitted[0], submitted[1])
            assertEquals("retained-fixture-secret", submitted[1].password)
        }
        compose.onNodeWithText(label(R.string.server_save)).assertDoesNotExist()
    }
}
