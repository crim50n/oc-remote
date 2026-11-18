package dev.minios.ocremote

import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Root
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matcher
import org.hamcrest.Description
import org.hamcrest.TypeSafeMatcher
import org.hamcrest.Matchers.not
import org.junit.Assert.assertTrue

/** Native app-boundary events, scoped to the fixture's actual window (including Compose Dialogs).
 * System-wide Meta+Enter is an Android launcher shortcut; it must not steal this component test.
 * The smoke test also uses [throughSystem] to cover the full Android input-dispatch path.
 */
internal class NativeHardwareKeys(
    private val compose: ComposeContentTestRule,
    private val dialog: Boolean = false,
) {
    private val downTimes = mutableMapOf<Int, Long>()
    private val rootMatcher: Matcher<Root> get() = if (dialog) isDialog() else not(isDialog())
    private val focusedRoot = object : TypeSafeMatcher<Root>() {
        override fun describeTo(description: Description) { description.appendText("the focused fixture window") }
        override fun matchesSafely(item: Root) = item.decorView.hasWindowFocus()
    }

    fun focus(field: SemanticsNodeInteraction) {
        field.performClick()
        field.assertIsFocused()
        lateinit var fixtureRoot: View
        inWindow { root ->
            fixtureRoot = root
            // Keep the fixture in the physical-keyboard state, without changing the emulator's IME settings.
            // Otherwise Gboard can asynchronously recompose an existing word after the focus click.
            ViewCompat.getWindowInsetsController(root)?.hide(WindowInsetsCompat.Type.ime())
        }
        compose.waitUntil(5_000) {
            compose.runOnUiThread {
                ViewCompat.getRootWindowInsets(fixtureRoot)?.isVisible(WindowInsetsCompat.Type.ime()) == false
            }
        }
        inWindow { root ->
            assertTrue("The fixture window must own native keyboard focus", root.hasWindowFocus())
            val focused = checkNotNull(root.findFocus()) { "The fixture needs a focused Android view" }
            // Clicking an already populated word lets Gboard start a new composing span. These
            // submit tests concern committed input; finish it through the real InputConnection,
            // as the IME would before forwarding hardware Enter. Composition itself is tested separately.
            val connection = checkNotNull(focused.onCreateInputConnection(EditorInfo())) {
                "The focused fixture field must have a native InputConnection"
            }
            assertTrue("The fixture must accept finishing IME composition", connection.finishComposingText())
        }
        compose.waitForIdle()
    }

    fun send(code: Int, action: Int, repeat: Int = 0, modifiers: Int = 0) {
        val event = event(code, action, repeat, modifiers)
        // A successful key-down can dismiss the dialog. Its key-up belongs to the newly focused window.
        inWindow(if (action == KeyEvent.ACTION_UP) focusedRoot else rootMatcher) { root ->
            Log.i("NativeHardwareKeys", "window=${if (dialog) "dialog" else "activity"} " +
                "focused=${root.findFocus()?.javaClass?.simpleName} code=$code action=$action repeat=$repeat meta=$modifiers")
            root.dispatchKeyEvent(event)
        }
        compose.waitForIdle()
    }

    fun throughSystem(code: Int, action: Int, repeat: Int = 0) {
        inWindow { root -> assertTrue("System injection needs the fixture's native window focus", root.hasWindowFocus()) }
        InstrumentationRegistry.getInstrumentation().sendKeySync(event(code, action, repeat, 0))
        compose.waitForIdle()
    }

    private fun event(code: Int, action: Int, repeat: Int, modifiers: Int): KeyEvent {
        val now = SystemClock.uptimeMillis()
        val down = if (action == KeyEvent.ACTION_DOWN && repeat == 0) {
            now.also { downTimes[code] = it }
        } else downTimes[code] ?: now
        if (action == KeyEvent.ACTION_UP) downTimes.remove(code)
        return KeyEvent(down, now, action, code, repeat, modifiers, KeyCharacterMap.VIRTUAL_KEYBOARD,
            0, 0, InputDevice.SOURCE_KEYBOARD)
    }

    private fun inWindow(matcher: Matcher<Root> = rootMatcher, block: (View) -> Unit) {
        onView(isRoot()).inRoot(matcher).perform(object : ViewAction {
            override fun getConstraints(): Matcher<View> = isRoot()
            override fun getDescription() = "dispatch a native hardware key to the focused fixture window"
            override fun perform(uiController: UiController, view: View) {
                assertTrue("Fixture window lost focus before native dispatch", view.hasWindowFocus())
                block(view)
                uiController.loopMainThreadUntilIdle()
            }
        })
    }
}
