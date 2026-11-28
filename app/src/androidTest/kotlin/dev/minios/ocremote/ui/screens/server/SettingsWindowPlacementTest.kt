package dev.minios.ocremote.ui.screens.server

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.SavedPermission
import dev.minios.ocremote.testing.RussianFixtureActivity
import dev.minios.ocremote.ui.navigation.NavigationWindow
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class SettingsWindowPlacementTest {
    @get:Rule val compose = createAndroidComposeRule<RussianFixtureActivity>()

    /** Run at phone and desktop window sizes; the modal itself is narrow in both. */
    @Test fun managerCloseBelongsToTheHostLayoutAndStaysOutsideTheList() {
        val rules = List(12) { SavedPermission("id-$it", "project", "read", "src/$it", SavedPermission.Time(1, 1)) }
        val state = SavedPermissionsUiState(visible = true, loaded = true, projectId = "project", permissions = rules)
        val visible = mutableStateOf(true)
        var refreshes = 0
        compose.setContent {
            OpenCodeTheme(darkTheme = true, dynamicColor = false) {
                NavigationWindow {
                    if (visible.value) SavedPermissionsDialog(state, true, false, {}, { visible.value = false },
                        {}, { refreshes++ }, {}, { _, _ -> }, {}, {}, {})
                }
            }
        }
        val desktop = compose.activity.resources.configuration.screenWidthDp >= 840
        val close = hasContentDescription(compose.activity.getString(R.string.close))
        compose.onAllNodes(close).assertCountEquals(1)
        val button = compose.onNode(close).assertIsDisplayed().assertHasClickAction()
        val initial = button.getUnclippedBoundsInRoot()
        val refresh = compose.onNodeWithText(compose.activity.getString(R.string.usage_refresh)).assertIsDisplayed()
        val refreshBounds = refresh.getUnclippedBoundsInRoot()
        val list = compose.onNode(hasScrollAction() and hasAnyDescendant(hasText("src/11"))).getUnclippedBoundsInRoot()
        if (desktop) assertTrue("Desktop X must be above the list", initial.bottom <= list.top)
        else {
            assertTrue("Phone X must be below the list", initial.top >= list.bottom)
            assertTrue("Phone Refresh must be below the list", refreshBounds.top >= list.bottom)
        }
        compose.onNodeWithText("src/11").performScrollTo().assertIsDisplayed()
        assertEquals(initial, button.getUnclippedBoundsInRoot())
        if (!desktop) {
            assertEquals(refreshBounds, refresh.assertIsDisplayed().getUnclippedBoundsInRoot())
            refresh.performClick()
            compose.runOnIdle { assertEquals(1, refreshes) }
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (InstrumentationRegistry.getArguments().getString("captureSettingsWindows") == "true") {
            val mode = if (desktop) "desktop" else "phone"
            fun capture(name: String) {
                val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    File(instrumentation.targetContext.cacheDir, "$name.png").outputStream().use {
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { bitmap.recycle() }
            }
            capture("permissions-$mode")
            if (!desktop) {
                compose.onNode(hasSetTextAction()).performScrollTo().performTouchInput { click() }
                compose.waitUntil(10_000) {
                    ParcelFileDescriptor.AutoCloseInputStream(
                        instrumentation.uiAutomation.executeShellCommand("dumpsys input_method"),
                    ).bufferedReader().use { it.lineSequence().any { line -> "mInputShown=true" in line } }
                }
                button.assertIsDisplayed()
                refresh.assertIsDisplayed()
                capture("permissions-phone-ime")
            }
        }
        button.performTouchInput { click() }
        compose.onNode(isDialog()).assertDoesNotExist()
    }
}
