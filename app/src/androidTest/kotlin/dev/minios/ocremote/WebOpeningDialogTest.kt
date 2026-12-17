package dev.minios.ocremote

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.domain.model.WebOpeningPreference
import dev.minios.ocremote.ui.components.LocalAmoledTheme
import dev.minios.ocremote.ui.components.WebOpeningChoiceDialog
import dev.minios.ocremote.ui.components.WebOpeningPreferenceDialog
import dev.minios.ocremote.ui.components.appDialogContainerColor
import dev.minios.ocremote.ui.navigation.SessionWebLink
import dev.minios.ocremote.ui.navigation.SessionWebOpeningController
import dev.minios.ocremote.ui.navigation.SessionWebOpeningTarget
import dev.minios.ocremote.ui.navigation.sessionWebBrowserIntent
import dev.minios.ocremote.ui.navigation.sessionWebLink
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/** Production compact dialogs/controller with injected destinations; never starts a browser/server. */
class WebOpeningDialogTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun text(key: Int) = compose.onNodeWithText(context.getString(key))
    private fun close() = action(R.string.cancel)
    private fun hasRole(role: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, role)
    private fun action(key: Int) = compose.onNode(hasText(context.getString(key)) and hasRole(Role.Button))
    private fun rememberChoice() = compose.onNode(
        hasText(context.getString(R.string.web_opening_remember)) and hasRole(Role.Checkbox),
    )

    @Test fun cancellationAndBothOptionRowsRespectRememberChoiceAndSettingsReset() = withFixture { fixture ->
        compose.onNodeWithText("Open fixture").performClick()
        action(R.string.web_opening_in_app).assertIsDisplayed().assertHasClickAction()
        action(R.string.web_opening_external).assertIsDisplayed().assertHasClickAction()
        rememberChoice().assertIsOff().performClick().assertIsOn()
        close().performClick()
        compose.runOnIdle {
            assertEquals(WebOpeningPreference.ASK, fixture.stored)
            assertEquals(0, fixture.saves)
            assertTrue(fixture.opened.isEmpty())
        }
        compose.onNodeWithText("Open fixture").performClick()
        rememberChoice().assertIsOff()
        action(R.string.web_opening_in_app).performClick()
        compose.runOnIdle {
            assertEquals(listOf(WebOpeningPreference.IN_APP to fixture.target.link), fixture.opened)
            assertEquals(0, fixture.saves)
        }
        compose.onNodeWithText("Open fixture").performClick()
        rememberChoice().performClick()
        action(R.string.web_opening_external).performClick()
        compose.runOnIdle { assertEquals(WebOpeningPreference.EXTERNAL_BROWSER, fixture.stored) }
        compose.onNodeWithText("Open fixture").performClick()
        text(R.string.settings_web_opening).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, fixture.saves)
            assertEquals(listOf(WebOpeningPreference.IN_APP, WebOpeningPreference.EXTERNAL_BROWSER,
                WebOpeningPreference.EXTERNAL_BROWSER), fixture.opened.map { it.first })
        }
        compose.onNodeWithText("Preference fixture").performClick()
        close().assertHasClickAction()
        compose.onNodeWithContentDescription(context.getString(R.string.cancel)).assertDoesNotExist()
        text(R.string.web_opening_browser_auth).assertIsDisplayed()
        text(R.string.web_opening_ask).assertDoesNotExist()
        rememberChoice().assertIsOn().performClick().assertIsOff()
        close().performClick()
        compose.runOnIdle {
            assertEquals(WebOpeningPreference.EXTERNAL_BROWSER, fixture.stored)
            assertTrue(fixture.settingsWrites.isEmpty())
        }
        compose.onNodeWithText("Preference fixture").performClick()
        rememberChoice().assertIsOn().performClick().assertIsOff()
        action(R.string.web_opening_in_app).performClick()
        compose.onNodeWithText("Open fixture").performClick()
        action(R.string.web_opening_in_app).assertIsDisplayed()
        rememberChoice().assertIsOff()
        compose.runOnIdle {
            assertEquals(WebOpeningPreference.ASK, fixture.stored)
            assertEquals(listOf(WebOpeningPreference.ASK), fixture.settingsWrites)
            assertEquals(1, fixture.saves)
            assertEquals(3, fixture.opened.size)
        }
    }

    @Test fun checkedSettingsChoicesSaveEitherDestinationWithoutOpeningIt() = withFixture { fixture ->
        compose.onNodeWithText("Preference fixture").performClick()
        rememberChoice().assertIsOff().performClick().assertIsOn()
        action(R.string.web_opening_in_app).performClick()
        compose.runOnIdle { assertEquals(WebOpeningPreference.IN_APP, fixture.stored) }

        compose.onNodeWithText("Preference fixture").performClick()
        rememberChoice().assertIsOn()
        action(R.string.web_opening_external).performClick()
        compose.runOnIdle {
            assertEquals(WebOpeningPreference.EXTERNAL_BROWSER, fixture.stored)
            assertEquals(
                listOf(WebOpeningPreference.IN_APP, WebOpeningPreference.EXTERNAL_BROWSER),
                fixture.settingsWrites,
            )
            assertTrue(fixture.opened.isEmpty())
            assertEquals(0, fixture.saves)
        }
    }

    @Test fun savedExternalFailureOffersRetryAndInAppWithoutChangingSavedPreference() = withFixture { fixture ->
        compose.runOnIdle {
            fixture.stored = WebOpeningPreference.EXTERNAL_BROWSER
            fixture.failExternal = true
        }
        compose.onNodeWithText("Open fixture").performClick()
        text(R.string.web_opening_failed).assertIsDisplayed()
        action(R.string.web_opening_external).performClick()
        compose.runOnIdle { assertEquals(2, fixture.externalAttempts); assertEquals(2, fixture.failures) }
        action(R.string.web_opening_in_app).performClick()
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
            action(R.string.web_opening_in_app).assertIsDisplayed().assertHasClickAction().assertHeightIsAtLeast(56.dp)
            action(R.string.web_opening_external).assertIsDisplayed().assertHasClickAction().assertHeightIsAtLeast(56.dp)
            close().assertIsDisplayed().assertHasClickAction()
            text(R.string.web_opening_browser_auth).assertIsDisplayed()
            text(R.string.web_opening_ask).assertDoesNotExist()
            val toggle = rememberChoice().assertIsOff()
            text(R.string.web_opening_remember).performClick()
            toggle.assertIsOn().performClick().assertIsOff()
            val name = listOf("light", "dark", "amoled")[mode]
            saveScreenshot(name)
        }
    }

    @Test fun settingsAndSessionChooserHaveTheSameBoundsAndRowPaint() {
        val settings = mutableStateOf(false)
        val accent = mutableStateOf(AppAccentColor.TEAL)
        val amoled = mutableStateOf(false)
        var dialog = Color.Unspecified
        var primary = Color.Unspecified
        var chevron = Color.Unspecified
        compose.setContent {
            OpenCodeTheme(darkTheme = true, amoledDark = amoled.value, palette = AppPalette.CLASSIC, accentColor = accent.value) {
                val container = appDialogContainerColor()
                val activePrimary = MaterialTheme.colorScheme.primary
                val activeChevron = MaterialTheme.colorScheme.onSurfaceVariant
                SideEffect {
                    dialog = container
                    primary = activePrimary
                    chevron = activeChevron
                }
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    if (settings.value) {
                        WebOpeningPreferenceDialog(WebOpeningPreference.ASK, onSelected = {}, onDismiss = {})
                    } else {
                        WebOpeningChoiceDialog(onChoose = { _, _ -> }, onDismiss = {})
                    }
                }
            }
        }
        val inApp = action(R.string.web_opening_in_app)
        val external = action(R.string.web_opening_external)
        val rows = listOf(inApp, external)
        fun layout() = listOf(
            text(R.string.settings_web_opening).assert(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
            ),
            inApp.assertHasClickAction().assertHeightIsAtLeast(56.dp),
            external.assertHasClickAction().assertHeightIsAtLeast(56.dp),
            text(R.string.web_opening_browser_auth).assertHasNoClickAction(),
            rememberChoice().assertIsOff().assertHasClickAction().assertHeightIsAtLeast(48.dp),
            close().assertHasClickAction(),
        ).map { it.assertIsDisplayed().getUnclippedBoundsInRoot() }

        fun assertParity(): Int {
            compose.runOnIdle { settings.value = false }
            val sessionLayout = layout()
            val sessionPaint = rows.map { it.captureToImage().toPixelMap().argbPixels() }
            assertTrue(sessionLayout.zipWithNext().all { (above, below) -> above.bottom <= below.top })
            compose.runOnIdle { settings.value = true }
            assertEquals(sessionLayout, layout())
            text(R.string.web_opening_ask).assertDoesNotExist()
            val fills = rows.zip(sessionPaint).map { (row, pixels) ->
                val image = row.captureToImage().toPixelMap()
                assertArrayEquals(pixels, image.argbPixels())
                // Away from the label and glyphs.
                val fill = image[image.width / 2, image.height / 8].toArgb()
                assertTrue(isNear(dialog, fill))
                assertTrue("The leading icon follows the theme's accent",
                    image.slotPixels(row.widthDp().value, leading = true).any { isNear(primary, it) })
                assertTrue("Both rows have a trailing chevron",
                    image.slotPixels(row.widthDp().value, leading = false).any { isNear(chevron, it) })
                fill
            }
            return fills.last()
        }
        val tealDialog = assertParity()
        compose.runOnIdle { accent.value = AppAccentColor.AMBER }
        assertNotEquals(tealDialog, assertParity())
        compose.runOnIdle { amoled.value = true }
        assertEquals(Color.Black.toArgb(), assertParity())
    }

    @Test fun preferenceFailureIsAnnouncedAndCanRetryWithoutChangingTheCurrentChoice() {
        val busy = mutableStateOf(false)
        val failed = mutableStateOf(false)
        var dismisses = 0
        val saves = mutableListOf<WebOpeningPreference>()
        compose.setContent {
            MaterialTheme {
                WebOpeningPreferenceDialog(
                    current = WebOpeningPreference.ASK,
                    onSelected = {
                        saves += it
                        busy.value = true
                        failed.value = false
                    },
                    onDismiss = { dismisses++ },
                    busy = busy.value,
                    failed = failed.value,
                )
            }
        }
        val external = action(R.string.web_opening_external)
        val remember = rememberChoice().assertIsOff().performClick().assertIsOn()
        external.performClick()
        compose.runOnIdle { assertEquals(listOf(WebOpeningPreference.EXTERNAL_BROWSER), saves) }
        external.assertIsNotEnabled().performTouchInput { click() }
        action(R.string.web_opening_in_app).assertIsNotEnabled()
        remember.assertIsNotEnabled().performTouchInput { click() }
        remember.assertIsOn()
        close().assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(1, saves.size)
            assertEquals(0, dismisses)
            busy.value = false
            failed.value = true
        }
        text(R.string.web_opening_save_failed).assertIsDisplayed().assert(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
        )
        remember.assertIsEnabled().assertIsOn()
        external.assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(List(2) { WebOpeningPreference.EXTERNAL_BROWSER }, saves)
            busy.value = false
        }
        close().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, dismisses) }
    }

    @Test fun preferenceWrapsLabelsAndKeepsHeadingAndCancelVisibleInCompactLtrAndRtl() {
        val label = context.getString(R.string.web_opening_external)
        val failed = mutableStateOf(false)
        val direction = mutableStateOf(LayoutDirection.Ltr)
        compose.setContent {
            key(direction.value) {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, 2.25f),
                    LocalLayoutDirection provides direction.value,
                ) {
                    WebOpeningPreferenceDialog(
                        current = WebOpeningPreference.EXTERNAL_BROWSER,
                        onSelected = {},
                        onDismiss = {},
                        failed = failed.value,
                        modifier = Modifier.requiredWidth(210.dp).heightIn(max = 320.dp),
                    )
                }
            }
        }
        for (layoutDirection in LayoutDirection.entries) {
            compose.runOnIdle {
                failed.value = false
                direction.value = layoutDirection
            }
            val heading = text(R.string.settings_web_opening).assertIsDisplayed()
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            val headingBounds = heading.getUnclippedBoundsInRoot()
            val cancelBounds = close().assertIsDisplayed().getUnclippedBoundsInRoot()
            val row = action(R.string.web_opening_external).performScrollTo().assertIsDisplayed()
            val layout = mutableListOf<TextLayoutResult>()
            val labelNode = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            labelNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
            assertTrue(layout.single().lineCount > 1)
            assertFalse(layout.single().hasVisualOverflow)
            // Two insets, a leading icon, a trailing chevron, and their gaps.
            assertTrue(row.widthDp() - labelNode.widthDp() <= 95.dp)
            val rowBounds = row.getUnclippedBoundsInRoot()
            val labelBounds = labelNode.getUnclippedBoundsInRoot()
            val leftGap = labelBounds.left - rowBounds.left
            val rightGap = rowBounds.right - labelBounds.right
            assertTrue(if (layoutDirection == LayoutDirection.Ltr) leftGap > rightGap else rightGap > leftGap)

            rememberChoice().performScrollTo().assertIsDisplayed().assertIsOn()
            assertEquals(headingBounds, heading.getUnclippedBoundsInRoot())
            assertEquals(cancelBounds, close().getUnclippedBoundsInRoot())
            compose.runOnIdle { failed.value = true }
            text(R.string.web_opening_save_failed).assertIsDisplayed()
            close().assertIsDisplayed()
        }
    }

    private fun PixelMap.argbPixels() = IntArray(width * height) { index ->
        this[index % width, index / width].toArgb()
    }

    private fun SemanticsNodeInteraction.widthDp() = getUnclippedBoundsInRoot().let { it.right - it.left }

    private fun PixelMap.slotPixels(widthDp: Float, leading: Boolean): List<Int> {
        val slotWidth = (width * (if (leading) 40 else 32) / widthDp).roundToInt()
        val columns = if (leading) 0 until slotWidth else width - slotWidth until width
        return buildList {
            for (x in columns) for (y in 0 until height) add(this@slotPixels[x, y].toArgb())
        }
    }

    private fun isNear(expected: Color, actual: Int): Boolean {
        val expectedArgb = expected.toArgb()
        return (0..24 step 8).all { shift ->
            abs((expectedArgb ushr shift and 0xFF) - (actual ushr shift and 0xFF)) <= 2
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
                            onSelected = {
                                fixture.stored = it
                                fixture.settingsWrites += it
                                fixture.settings.value = false
                            },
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
        val settingsWrites = mutableListOf<WebOpeningPreference>()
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
