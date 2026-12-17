package dev.minios.ocremote

import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.content.IntentCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.ViewModelStore
import androidx.test.espresso.Espresso
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.repository.DiagnosticLogRepository
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.SyncRepository
import dev.minios.ocremote.data.sync.LocalSyncSecretStore
import dev.minios.ocremote.data.sync.SyncConflictNotifier
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.domain.model.CustomTheme
import dev.minios.ocremote.domain.model.InterfaceColors
import dev.minios.ocremote.domain.model.ThemeColorRole
import dev.minios.ocremote.domain.model.ThemeRgb
import dev.minios.ocremote.ui.screens.settings.SettingsScreen
import dev.minios.ocremote.ui.screens.settings.SettingsViewModel
import dev.minios.ocremote.ui.screens.settings.CustomThemeBuilderDialog
import dev.minios.ocremote.ui.screens.settings.CustomThemeSaveState
import dev.minios.ocremote.ui.screens.settings.ThemeColorPicker
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import dev.minios.ocremote.ui.theme.interfaceThemeTemplate
import dev.minios.ocremote.ui.theme.toThemeRgb
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.text.NumberFormat
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class AccentSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun globalSettingsExposesOneColorPaletteAndSavesExclusiveChoices() {
        val visible = mutableStateOf(true)
        val fixture = Fixture(compose.activity.applicationContext)
        val amoled = InstrumentationRegistry.getArguments().getString("verifyAccentAmoled") == "true"
        var surfaceArgb = 0
        try {
            compose.setContent {
                if (visible.value) {
                    val colors by fixture.settings.interfaceColors.collectAsState(InterfaceColors())
                    val dynamic by fixture.settings.dynamicColor.collectAsState(false)
                    val mode by fixture.settings.appTheme.collectAsState("system")
                    OpenCodeTheme(
                        darkTheme = when (mode) {
                            "light" -> false
                            "dark" -> true
                            else -> amoled
                        },
                        amoledDark = amoled,
                        accentColor = colors.accentColor,
                        dynamicColor = dynamic,
                        palette = colors.palette,
                    ) {
                        val surface = MaterialTheme.colorScheme.surface.toArgb()
                        SideEffect { surfaceArgb = surface }
                        SettingsScreen(onNavigateBack = {}, viewModel = fixture.viewModel)
                    }
                }
            }

            compose.onAllNodes(
                hasRole(Role.Button) and
                    (hasText(label(R.string.settings_color_palette)) or hasText(label(R.string.settings_palette_oc_mint_mono))),
            ).assertCountEquals(1)
            val row = compose.onNode(paletteRow)
            row.performScrollTo().assertIsDisplayed().assertHasClickAction()
            assertPaletteSummary(R.string.settings_palette_oc_mint_mono)
            assertTheme(R.string.settings_theme_system, enabled = true)
            openPalette()
            option(R.string.settings_palette_oc_mint_mono).assertIsSelected().assertHasClickAction()
            option(R.string.settings_accent_teal).assertIsNotSelected().activate()
            verifyChoice(fixture, AppPalette.CLASSIC, AppAccentColor.TEAL, R.string.settings_accent_teal)
            captureIfRequested(if (amoled) "accent-settings-amoled" else "accent-settings-light")

            openPalette()
            assertSelectedOption(options, R.string.settings_accent_teal)
            option(R.string.settings_accent_teal).assertIsSelected()
            captureIfRequested(if (amoled) "accent-dialog-amoled" else "accent-dialog-light")

            option(R.string.settings_palette_solarized).activate()
            verifyChoice(fixture, AppPalette.SOLARIZED_LIGHT, AppAccentColor.DEFAULT, R.string.settings_palette_solarized)
            assertTheme(R.string.settings_theme_system, enabled = true)

            openPalette()
            option(R.string.settings_palette_solarized).assertIsSelected()
            option(R.string.settings_palette_mocha).activate()
            verifyChoice(fixture, AppPalette.CATPPUCCIN_MOCHA, AppAccentColor.DEFAULT, R.string.settings_palette_mocha)
            for ((mode, labelId) in listOf(
                "light" to R.string.settings_theme_light,
                "dark" to R.string.settings_theme_dark,
                "system" to R.string.settings_theme_system,
            )) {
                compose.onNode(hasText(label(R.string.settings_theme)) and hasClickAction())
                    .performScrollTo().assertIsEnabled().activate()
                option(labelId).activate()
                assertTheme(labelId, enabled = true)
                assertEquals(mode, runBlocking { fixture.settings.appTheme.first() })
                fixture.assertColorsSaved(AppPalette.CATPPUCCIN_MOCHA, AppAccentColor.DEFAULT)
                val expectedSurface = when {
                    mode == "light" || (mode == "system" && !amoled) -> 0xFFEFF1F5
                    amoled -> 0xFF000000
                    else -> 0xFF1E1E2E
                }
                compose.runOnIdle { assertEquals(expectedSurface.toInt(), surfaceArgb) }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val dynamicRow = compose.onNode(hasText(label(R.string.settings_dynamic_color)) and hasClickAction())
                dynamicRow.performScrollTo().activate()
                assertPaletteSummary(R.string.settings_dynamic_color_desc)
                row.assertIsNotEnabled().performTouchInput { click() }
                compose.onNode(isDialog()).assertDoesNotExist()
                fixture.assertColorsSaved(AppPalette.CATPPUCCIN_MOCHA, AppAccentColor.DEFAULT)
                assertTheme(R.string.settings_theme_system, enabled = true)

                dynamicRow.performScrollTo().activate()
                assertPaletteSummary(R.string.settings_palette_mocha)
                row.assertIsEnabled()
                assertTheme(R.string.settings_theme_system, enabled = true)
            }

            openPalette()
            compose.onNode(radioOption(R.string.settings_palette_mocha)).assertIsDisplayed().assertIsSelected()
            assertSelectedOption(options, R.string.settings_palette_mocha)
            option(R.string.settings_palette_oc_mint).activate()
            verifyChoice(fixture, AppPalette.OC_MINT, AppAccentColor.DEFAULT, R.string.settings_palette_oc_mint)
            assertTheme(R.string.settings_theme_system, enabled = true)

            openPalette()
            option(R.string.settings_palette_oc_mint).assertIsSelected()
            option(R.string.settings_palette_classic).activate()
            verifyChoice(fixture, AppPalette.CLASSIC, AppAccentColor.DEFAULT, R.string.settings_palette_classic)
            assertTheme(R.string.settings_theme_system, enabled = true)

            openPalette()
            option(R.string.settings_palette_classic).assertIsSelected()
            option(R.string.settings_accent_green).activate()
            verifyChoice(fixture, AppPalette.CLASSIC, AppAccentColor.GREEN, R.string.settings_accent_green)
            assertTheme(R.string.settings_theme_system, enabled = true)

            openPalette()
            option(R.string.settings_accent_green).assertIsSelected()
            option(R.string.settings_palette_oc_mint).activate()
            verifyChoice(fixture, AppPalette.OC_MINT, AppAccentColor.DEFAULT, R.string.settings_palette_oc_mint)
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            fixture.close()
        }
    }

    private fun label(id: Int): String = compose.activity.getString(id)

    @Test
    fun builderKeepsLightAndDarkDraftsSeparateAndAppliesOnlyOnSuccessfulSave() {
        val visible = mutableStateOf(true)
        val fixture = Fixture(compose.activity.applicationContext)
        try {
            runBlocking {
                fixture.settings.setAppTheme("light")
                fixture.settings.setPalette(AppPalette.OC_MINT_MONO)
            }
            compose.setContent {
                if (visible.value) {
                    val colors by fixture.settings.interfaceColors.collectAsState(InterfaceColors())
                    OpenCodeTheme(darkTheme = false, palette = colors.palette, customTheme = colors.customTheme) {
                        SettingsScreen(onNavigateBack = {}, viewModel = fixture.viewModel)
                    }
                }
            }

            val canvas = dialogButton(R.string.settings_theme_builder_canvas)
            val apply = dialogButton(R.string.settings_theme_builder_apply)

            assertPaletteSummary(R.string.settings_palette_oc_mint_mono)
            openBuilder()
            compose.onAllNodes(hasAnyAncestor(isDialog()) and hasSetTextAction()).assertCountEquals(0)
            canvas.assertColor("#FFFFFF")
            dialogButton(R.string.settings_theme_builder_start_from).performScrollTo().activate()
            option(R.string.settings_palette_classic).activate()
            canvas.assertColor("#FCF8FF")
            dialogButton(R.string.settings_theme_dark).assertIsDisplayed().activate()
            canvas.assertColor("#121218")
            dialogButton(R.string.settings_theme_light).assertIsDisplayed().activate()
            paletteAction(R.string.settings_theme_builder_reset).activate()
            dialogButton(R.string.settings_theme_builder_reset).activate()
            canvas.assertColor("#FFFFFF")

            canvas.performScrollTo().activate()
            compose.onAllNodes(hasAnyAncestor(isDialog()) and hasSetTextAction()).assertCountEquals(0)
            compose.onNode(hasContentDescription(label(R.string.settings_theme_builder_hue)))
                .performSemanticsAction(SemanticsActions.SetProgress) { setProgress -> assertTrue(setProgress(240f)) }
            compose.onNode(hasContentDescription(label(R.string.settings_theme_builder_color_area)))
                .performScrollTo().performTouchInput { swipe(center, Offset(width - 0.1f, 0.1f)) }
            assertPickerColor("#0000FF")
            quickColor(R.string.settings_theme_builder_warm_white)
            assertPickerColor("#F3F2EC")
            val preview = compose.onNode(hasTestTag("theme_builder_chat_preview"))
                .performScrollTo().captureToImage().toPixelMap()
            assertEquals(0xFFF3F2EC.toInt(), preview[preview.width / 2, 6].toArgb())
            captureIfRequested("theme-builder-visual-picker")
            dialogButton(R.string.cancel).activate()
            dialogButton(R.string.details_ux_discard).activate()
            canvas.assertColor("#FFFFFF")

            dialogButton(R.string.settings_theme_dark).assertIsDisplayed().activate()
            canvas.performScrollTo().activate()
            quickColor(R.string.settings_theme_builder_charcoal)
            dialogButton(R.string.settings_theme_builder_use_color).activate()
            canvas.assertColor("#1B211F")

            dialogButton(R.string.settings_theme_builder_start_from).performScrollTo().activate()
            option(R.string.settings_palette_mocha).activate()
            compose.onNode(hasText(label(R.string.settings_theme_editor_replace_confirm))).assertIsDisplayed()
            dialogButton(R.string.schedule_keep_draft).activate()
            canvas.assertColor("#1B211F")
            dialogButton(R.string.settings_theme_builder_start_from).performScrollTo().activate()
            option(R.string.settings_palette_mocha).activate()
            compose.onNode(hasTestTag("theme_editor_confirm")).activate()
            // Importing both variants replaces the draft without changing its selected mode.
            canvas.assertColor("#1E1E2E")
            assertEquals(AppPalette.OC_MINT_MONO, runBlocking { fixture.settings.interfaceColors.first().palette })

            dialogButton(R.string.settings_theme_light).assertIsDisplayed().activate()
            canvas.assertColor("#EFF1F5")
            openErrors()
            val errorContainer = dialogButton(R.string.settings_theme_role_container)
            val mocha = interfaceThemeTemplate(InterfaceColors(AppPalette.CATPPUCCIN_MOCHA))
            val latte = mocha.light
            errorContainer.assertColor(latte[ThemeColorRole.ERROR_CONTAINER].toHex())
            errorContainer.performScrollTo().activate()
            quickColor(R.string.settings_theme_builder_warm_white)
            dialogButton(R.string.settings_theme_builder_use_color).activate()
            errorContainer.assertColor("#F3F2EC")
            paletteAction(R.string.settings_theme_builder_copy).activate()
            compose.onNode(hasText(label(R.string.settings_theme_builder_copied))).assertIsDisplayed()

            fixture.failNextSettingsSave()
            apply.assertIsEnabled().activate()
            val error = compose.onNode(hasText(label(R.string.settings_theme_builder_save_failed)))
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText(label(R.string.settings_theme_builder_save_failed))).fetchSemanticsNodes().size == 1
            }
            error.assertIsDisplayed()
            assertNull(runBlocking { fixture.settings.savedCustomTheme.first() })

            apply.activate()
            assertPaletteSummary(R.string.settings_palette_custom)
            compose.onNode(isDialog()).assertDoesNotExist()
            val saved = checkNotNull(runBlocking { fixture.settings.savedCustomTheme.first() })
            assertEquals(latte.withColor(ThemeColorRole.ERROR_CONTAINER, ThemeRgb(0xF3F2EC)), saved.light)
            assertEquals(mocha.dark, saved.dark)
            assertEquals(mocha.amoled, saved.amoled)
            assertEquals(saved, runBlocking { fixture.settings.interfaceColors.first().customTheme })

            openPalette()
            option(R.string.settings_palette_custom).assertIsSelected()
            option(R.string.settings_palette_oc_mint).activate()
            assertPaletteSummary(R.string.settings_palette_oc_mint)
            openBuilder()
            canvas.assertColor("#EFF1F5")
            openErrors()
            errorContainer.assertColor("#F3F2EC")
            dialogButton(R.string.settings_theme_dark).assertIsDisplayed().activate()
            canvas.assertColor("#1E1E2E")
            dialogButton(R.string.cancel).activate()
            openPalette()
            option(R.string.settings_palette_custom).activate()
            assertPaletteSummary(R.string.settings_palette_custom)
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            fixture.close()
        }
    }

    @Test
    fun colorPickerRestoresAnUnconfirmedSelectionAndOffersAccessibleSliders() {
        val visible = mutableStateOf(true)
        val fixture = Fixture(compose.activity.applicationContext)
        try {
            runBlocking {
                fixture.settings.setAppTheme("light")
                fixture.settings.setPalette(AppPalette.CLASSIC)
            }
            val restoration = StateRestorationTester(compose)
            restoration.setContent {
                if (visible.value) OpenCodeTheme(darkTheme = false) {
                    SettingsScreen(onNavigateBack = {}, viewModel = fixture.viewModel)
                }
            }
            openBuilder()
            val canvas = dialogButton(R.string.settings_theme_builder_canvas)
            canvas.performScrollTo().activate()
            quickColor(R.string.settings_theme_builder_gray)
            dialogButton(R.string.settings_theme_builder_sliders).performScrollTo().activate()
            compose.onNode(hasContentDescription(label(R.string.settings_theme_builder_brightness)))
                .performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { action ->
                    assertTrue(action(1f))
                }
            assertPickerColor("#FFFFFF")
            restoration.emulateSavedInstanceStateRestore()
            assertPickerColor("#FFFFFF")
            dialogButton(R.string.settings_theme_builder_use_color).activate()
            canvas.assertColor("#FFFFFF")
            dialogButton(R.string.cancel).activate()
            dialogButton(R.string.details_ux_discard).activate()
            assertNull(runBlocking { fixture.settings.savedCustomTheme.first() })
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            fixture.close()
        }
    }

    @Test
    fun editorProtectsWorkAndComparesAndExportsTheSameUnappliedDraft() {
        val visible = mutableStateOf(true)
        var saved = false
        var shareIntent: Intent? = null
        val context = object : ContextWrapper(compose.activity) {
            override fun startActivity(intent: Intent) {
                shareIntent = intent
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                OpenCodeTheme(darkTheme = false) {
                    if (visible.value) CustomThemeBuilderDialog(
                        savedTheme = null,
                        activeChoice = InterfaceColors(AppPalette.OC_MINT),
                        initiallyDark = false,
                        wallpaperActive = false,
                        amoledEnabled = false,
                        saveState = CustomThemeSaveState.Idle,
                        onSave = { saved = true },
                        onDismiss = { visible.value = false },
                    )
                }
            }
        }

        captureIfRequested("theme-builder-editor-after")
        val canvas = dialogButton(R.string.settings_theme_builder_canvas)
        dialogButton(R.string.settings_theme_builder_preview).assertIsDisplayed().activate()
        val originalCanvas = previewCanvas()
        dialogButton(R.string.close).activate()
        canvas.performScrollTo().activate()
        quickColor(R.string.settings_accent_rose)
        Espresso.pressBack()
        compose.onNode(hasText(label(R.string.settings_theme_editor_color_discard_confirm))).assertIsDisplayed()
        dialogButton(R.string.schedule_keep_draft).activate()
        assertPickerColor("#CE658B")
        dialogButton(R.string.settings_theme_builder_use_color).activate()
        canvas.assertColor("#CE658B")

        dialogButton(R.string.settings_theme_builder_start_from).performScrollTo().activate()
        Espresso.pressBack()
        canvas.assertColor("#CE658B")
        Espresso.pressBack()
        compose.onNode(hasText(label(R.string.settings_theme_editor_discard_confirm))).assertIsDisplayed()
        Espresso.pressBack()
        canvas.assertColor("#CE658B")

        openErrors()
        dialogButton(R.string.settings_theme_role_container).performScrollTo().assertIsDisplayed()
        dialogButton(R.string.settings_theme_builder_preview).assertIsDisplayed().activate()
        dialogButton(R.string.session_tabs_draft).assertIsSelected()
        assertEquals(0xFFCE658B.toInt(), previewCanvas())
        dialogButton(R.string.settings_theme_editor_preview_original).activate()
        dialogButton(R.string.settings_theme_editor_preview_original).assertIsSelected()
        assertEquals(originalCanvas, previewCanvas())
        dialogButton(R.string.session_tabs_draft).activate()
        captureIfRequested("theme-builder-editor-comparison")
        Espresso.pressBack()
        dialogButton(R.string.settings_theme_role_container).assertIsDisplayed()

        paletteAction(R.string.settings_theme_builder_reset).activate()
        compose.onNode(hasText(label(R.string.settings_theme_editor_reset_confirm))).assertIsDisplayed()
        dialogButton(R.string.schedule_keep_draft).activate()
        canvas.assertColor("#CE658B")
        paletteAction(R.string.settings_theme_builder_copy).activate()
        val feedback = compose.onNode(hasText(label(R.string.settings_theme_builder_copied)))
        feedback.assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        val copied = compose.runOnIdle {
            val clipboard = checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
            checkNotNull(clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }
        assertEquals("#CE658B", checkNotNull(CustomTheme.fromStoredValue(copied)).light.canvas.toHex())
        paletteAction(R.string.settings_theme_editor_share).activate()
        compose.runOnIdle {
            val chooser = checkNotNull(shareIntent)
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val send = checkNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals("text/plain", send.type)
            assertEquals(copied, send.getStringExtra(Intent.EXTRA_TEXT))
        }

        dialogButton(R.string.cancel).activate()
        dialogButton(R.string.details_ux_discard).activate()
        compose.onNode(isDialog()).assertDoesNotExist()
        assertTrue(!saved)
    }

    @Test
    fun editorActionsRemainReachableAtDoubleFontScale() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                OpenCodeTheme(darkTheme = true) {
                    CustomThemeBuilderDialog(
                        savedTheme = null,
                        activeChoice = InterfaceColors(AppPalette.OC_MINT),
                        initiallyDark = true,
                        wallpaperActive = false,
                        amoledEnabled = false,
                        saveState = CustomThemeSaveState.Idle,
                        onSave = {},
                        onDismiss = {},
                    )
                }
            }
        }

        dialogButton(R.string.settings_theme_dark).performScrollTo().assertIsDisplayed().assertIsSelected()
        openErrors()
        dialogButton(R.string.settings_theme_role_container).performScrollTo().assertIsDisplayed()
        dialogButton(R.string.settings_theme_builder_apply).assertIsDisplayed()
        captureIfRequested("theme-builder-editor-large-font")
        dialogButton(R.string.settings_theme_builder_preview).assertIsDisplayed().activate()
        compose.onNode(hasTestTag("theme_builder_chat_preview")).performScrollTo().assertIsDisplayed()
        dialogButton(R.string.close).assertIsDisplayed().activate()
        paletteAction(R.string.settings_theme_editor_share).assertIsDisplayed()
    }

    @Test
    fun fineAdjustmentTracksEveryChannelAndCopiesPendingColorWithoutOpeningTheDisclosure() {
        val visible = mutableStateOf(true)
        val fixture = Fixture(compose.activity.applicationContext)
        try {
            runBlocking { fixture.settings.setAppTheme("light") }
            compose.setContent {
                if (visible.value) OpenCodeTheme(darkTheme = false) {
                    SettingsScreen(onNavigateBack = {}, viewModel = fixture.viewModel)
                }
            }
            openBuilder()
            dialogButton(R.string.settings_theme_builder_canvas).performScrollTo().activate()
            val disclosure = dialogButton(R.string.settings_theme_builder_sliders)
            disclosure.assertColor(label(R.string.settings_theme_builder_fine_collapsed))
            compose.onNode(hasTestTag("theme_picker_fine_hue")).assertDoesNotExist()
            quickColor(R.string.settings_accent_blue)
            compose.onNode(hasContentDescription(label(R.string.settings_theme_builder_copy_color))).activate()
            val copied = compose.onNode(hasText(label(R.string.settings_theme_builder_color_copied)))
            copied.assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            compose.runOnIdle {
                val clipboard = checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
                assertEquals("#407BD6", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            }
            assertNull(runBlocking { fixture.settings.savedCustomTheme.first() })
            assertPickerColor("#407BD6")

            disclosure.performScrollTo().activate()
            disclosure.assertColor(label(R.string.settings_theme_builder_fine_expanded))
            val hue = compose.onNode(hasTestTag("theme_picker_fine_hue"))
            val saturation = compose.onNode(hasTestTag("theme_picker_fine_saturation"))
            val brightness = compose.onNode(hasTestTag("theme_picker_fine_brightness"))
            val mainHue = compose.onNode(hasTestTag("theme_picker_main_hue"))

            hue.setSliderValue(120f)
            hue.assertColor(degrees(120))
            mainHue.assertColor(degrees(120))
            saturation.setSliderValue(0.8f)
            saturation.assertColor(percent(80))
            brightness.setSliderValue(0.75f)
            brightness.assertColor(percent(75))
            assertPickerColor("#26BF26")
            hue.assertColor(degrees(120))
            saturation.assertColor(percent(80))
            val spectrum = hue.performScrollTo().captureToImage().toPixelMap()
            val yellow = spectrum[spectrum.width / 5, spectrum.height / 2]
            val cyan = spectrum[spectrum.width / 2, spectrum.height / 2]
            assertTrue(yellow.red > 0.7f && yellow.green > 0.8f && yellow.blue < 0.2f)
            assertTrue(cyan.red < 0.2f && cyan.green > 0.8f && cyan.blue > 0.8f)
            val saturationRail = saturation.performScrollTo().captureToImage().toPixelMap()
            val low = saturationRail[saturationRail.width / 5, saturationRail.height / 2]
            val high = saturationRail[saturationRail.width * 3 / 5, saturationRail.height / 2]
            assertEquals(low.green, high.green, 0.02f)
            assertTrue(low.red - high.red > 0.2f)
            mainHue.setSliderValue(240f)
            hue.assertColor(degrees(240))
            assertPickerColor("#2626BF")

            quickColor(R.string.settings_theme_builder_gray)
            hue.assertColor(degrees(0))
            saturation.assertColor(percent(0))
            brightness.assertColor(percent(50))
            hue.setSliderValue(162f)
            saturation.setSliderValue(0.71f)
            brightness.setSliderValue(0.78f)
            brightness.performScrollTo()
            captureIfRequested("theme-builder-fine-adjustment")
            disclosure.performScrollTo().activate()
            disclosure.assertColor(label(R.string.settings_theme_builder_fine_collapsed))
            hue.assertDoesNotExist()
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            fixture.close()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun fineAdjustmentMirrorsPaintTouchAndKeyboardAtLargeFontSize() {
        compose.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                OpenCodeTheme(darkTheme = true) {
                    ThemeColorPicker("Canvas", ThemeRgb(0x008080), onChoose = {}, onDismiss = {}) {}
                }
            }
        }
        compose.onNode(hasText("#008080", substring = true)).assertIsDisplayed()
        dialogButton(R.string.settings_theme_builder_sliders).performScrollTo().activate()
        val brightness = compose.onNode(hasTestTag("theme_picker_fine_brightness"))
        brightness.performScrollTo().assertIsDisplayed().assertColor(percent(50))
        val rail = brightness.captureToImage().toPixelMap()
        assertTrue(
            "The bright end of the rail must be on the left in RTL",
            rail[rail.width / 4, rail.height / 2].luminance() > rail[rail.width * 3 / 4, rail.height / 2].luminance(),
        )
        brightness.performTouchInput { click(Offset(width / 4f, center.y)) }
        val beforeArrow = brightness.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        assertTrue("A touch left of center must increase brightness in RTL", beforeArrow in 0.65f..0.9f)
        brightness.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        brightness.assertIsFocused()
        brightness.performKeyInput { pressKey(Key.DirectionRight) }
        val afterArrow = brightness.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current
        assertEquals(0.01f, beforeArrow - afterArrow, 0.001f)
    }

    @Test
    @SdkSuppress(minSdkVersion = 31)
    fun wallpaperTemplateIsAvailableAndOnlyAnExplicitApplyTurnsWallpaperOff() {
        val visible = mutableStateOf(true)
        val fixture = Fixture(compose.activity.applicationContext)
        try {
            runBlocking {
                fixture.settings.setAppTheme("light")
                fixture.settings.setDynamicColor(true)
            }
            compose.setContent {
                if (visible.value) {
                    val colors by fixture.settings.interfaceColors.collectAsState(InterfaceColors())
                    val wallpaper by fixture.settings.dynamicColor.collectAsState(false)
                    OpenCodeTheme(darkTheme = false, dynamicColor = wallpaper, palette = colors.palette,
                        customTheme = colors.customTheme) {
                        SettingsScreen(onNavigateBack = {}, viewModel = fixture.viewModel)
                    }
                }
            }
            assertPaletteSummary(R.string.settings_dynamic_color_desc)
            openBuilder()
            dialogButton(R.string.settings_theme_builder_start_from).performScrollTo().activate()
            option(R.string.settings_dynamic_color).activate()
            val expectedCanvas = dynamicLightColorScheme(compose.activity).surface.toThemeRgb()
            dialogButton(R.string.settings_theme_builder_canvas).assertColor(expectedCanvas.toHex())
            dialogButton(R.string.cancel).activate()
            assertEquals(true, runBlocking { fixture.settings.dynamicColor.first() })
            assertNull(runBlocking { fixture.settings.savedCustomTheme.first() })
            openBuilder()
            dialogButton(R.string.settings_theme_builder_apply).activate()
            assertPaletteSummary(R.string.settings_palette_custom)
            assertEquals(false, runBlocking { fixture.settings.dynamicColor.first() })
            assertEquals(expectedCanvas, runBlocking { fixture.settings.savedCustomTheme.first()?.light?.canvas })
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            fixture.close()
        }
    }

    private fun openBuilder() =
        compose.onNode(hasText(label(R.string.settings_theme_builder)) and hasClickAction()).performScrollTo().activate()

    private fun openErrors() {
        val advanced = dialogButton(R.string.settings_theme_builder_advanced)
        advanced.performScrollTo().assertColor(label(R.string.settings_theme_builder_fine_collapsed)).activate()
        advanced.assertColor(label(R.string.settings_theme_builder_fine_expanded))
        val errors = dialogButton(R.string.settings_theme_builder_group_errors)
        errors.performScrollTo().assertColor(label(R.string.settings_theme_builder_fine_collapsed)).activate()
        errors.assertColor(label(R.string.settings_theme_builder_fine_expanded))
    }

    private fun paletteAction(id: Int): SemanticsNodeInteraction {
        compose.onNode(hasContentDescription(label(R.string.more_options)) and hasAnyAncestor(isDialog()))
            .assertIsDisplayed().activate()
        return compose.onNode(hasText(label(id)) and hasClickAction()).assertIsDisplayed()
    }

    private fun previewCanvas(): Int {
        val pixels = compose.onNode(hasTestTag("theme_builder_chat_preview")).performScrollTo().captureToImage().toPixelMap()
        return pixels[pixels.width / 2, 6].toArgb()
    }

    private fun dialogButton(id: Int) = compose.onNode(
        hasText(label(id)) and hasClickAction() and hasAnyAncestor(isDialog()),
    )

    private fun quickColor(id: Int) =
        compose.onNode(hasContentDescription(label(id)) and hasRole(Role.RadioButton)).performScrollTo().activate()

    private fun assertPickerColor(hex: String) {
        compose.onNode(hasText(compose.activity.getString(R.string.settings_theme_builder_hex, hex))).assertIsDisplayed()
    }

    private fun SemanticsNodeInteraction.assertColor(hex: String) =
        assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, hex))

    private fun SemanticsNodeInteraction.setSliderValue(value: Float) = performScrollTo()
        .performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(value)) }

    private fun degrees(value: Int): String =
        NumberFormat.getIntegerInstance(compose.activity.resources.configuration.locales[0]).format(value) + "°"

    private fun percent(value: Int): String =
        NumberFormat.getPercentInstance(compose.activity.resources.configuration.locales[0]).format(value / 100.0)

    @Test
    fun darkTealSettingsPickersPresentTheirCurrentChoiceAndDismissWithoutChangingIt() {
        val visible = mutableStateOf(true)
        val fixture = Fixture(compose.activity.applicationContext)
        try {
            runBlocking {
                fixture.settings.setAppTheme("dark")
                fixture.seedLegacyAccent(AppAccentColor.TEAL)
            }
            compose.setContent {
                val theme by fixture.settings.appTheme.collectAsState("dark")
                val colors by fixture.settings.interfaceColors.collectAsState(InterfaceColors())
                if (visible.value) OpenCodeTheme(
                    darkTheme = theme == "dark",
                    palette = colors.palette,
                    accentColor = colors.accentColor,
                ) {
                    SettingsScreen(onNavigateBack = {}, viewModel = fixture.viewModel)
                }
            }

            assertPaletteSummary(R.string.settings_accent_teal)
            openPalette()
            option(R.string.settings_accent_teal).assertIsSelected()
            option(R.string.settings_palette_oc_mint).assertIsNotSelected()
            option(R.string.settings_palette_classic).assertIsNotSelected()
            Espresso.pressBack()
            compose.onNode(isDialog()).assertDoesNotExist()
            assertPaletteSummary(R.string.settings_accent_teal)
            fixture.assertLegacyAccentUnchanged(AppAccentColor.TEAL)

            for ((id, capture) in listOf(
                R.string.settings_language to "language",
                R.string.settings_recent_directories to "recent-directories",
                R.string.settings_web_opening to "web-opening",
            )) {
                compose.onNode(hasText(label(id)) and hasClickAction()).performScrollTo().activate()
                val dialog = hasAnyAncestor(isDialog())
                if (id == R.string.settings_web_opening) {
                    compose.onNode(dialog and hasText(label(R.string.web_opening_remember)) and hasRole(Role.Checkbox))
                        .assertIsOff()
                } else {
                    compose.onNode(dialog and SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
                        .assertIsSelected()
                }
                captureIfRequested("accent-dark-teal-$capture")
                val cancel = label(R.string.cancel)
                compose.onNode(dialog and (hasText(cancel) or hasContentDescription(cancel)) and hasClickAction()).activate()
                compose.onNode(isDialog()).assertDoesNotExist()
            }
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            fixture.close()
        }
    }

    @Test
    fun failedColorPaletteWriteLeavesThePreviousChoiceAndCanBeRetried() {
        val visible = mutableStateOf(true)
        val fixture = Fixture(compose.activity.applicationContext)
        try {
            runBlocking { fixture.settings.setInterfaceColors(AppPalette.CLASSIC, AppAccentColor.BLUE) }
            compose.setContent {
                if (visible.value) OpenCodeTheme {
                    SettingsScreen(onNavigateBack = {}, viewModel = fixture.viewModel)
                }
            }

            assertPaletteSummary(R.string.settings_accent_blue)
            openPalette()
            fixture.failNextSettingsSave()
            option(R.string.settings_palette_dracula).activate()
            assertPaletteSummary(R.string.error_unknown)
            verifyChoice(fixture, AppPalette.CLASSIC, AppAccentColor.BLUE, R.string.settings_accent_blue)

            openPalette()
            option(R.string.settings_accent_blue).assertIsSelected()
            option(R.string.settings_palette_dracula).activate()
            verifyChoice(fixture, AppPalette.DRACULA, AppAccentColor.DEFAULT, R.string.settings_palette_dracula)
            compose.onNode(paletteRow and hasText(label(R.string.error_unknown))).assertDoesNotExist()
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            fixture.close()
        }
    }

    private val paletteRow: SemanticsMatcher
        get() = hasText(label(R.string.settings_color_palette)) and hasRole(Role.Button)

    private fun hasRole(role: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, role)

    private fun openPalette() {
        compose.onNode(paletteRow).performScrollTo().activate()
        compose.onAllNodes(isDialog()).assertCountEquals(1)
        compose.onNode(hasAnyAncestor(isDialog()) and hasText(label(R.string.settings_color_palette)))
            .assertIsDisplayed()
    }

    private fun assertSelectedOption(options: List<Int>, selected: Int) {
        options.forEach { id ->
            if (id == selected) option(id).assertIsSelected()
            else option(id).assertIsNotSelected()
        }
    }

    private fun radioOption(id: Int) =
        hasAnyAncestor(isDialog()) and hasText(label(id)) and hasRole(Role.RadioButton) and hasClickAction()

    private val options = listOf(
        R.string.settings_palette_oc_mint, R.string.settings_palette_oc_mint_mono, R.string.settings_palette_classic,
        R.string.settings_accent_blue, R.string.settings_accent_teal,
        R.string.settings_accent_rose, R.string.settings_accent_amber, R.string.settings_accent_purple,
        R.string.settings_accent_green, R.string.settings_palette_frappe,
        R.string.settings_palette_macchiato, R.string.settings_palette_mocha, R.string.settings_palette_dracula,
        R.string.settings_palette_nord, R.string.settings_palette_solarized, R.string.settings_palette_gruvbox,
    )

    private fun option(id: Int): SemanticsNodeInteraction {
        val matcher = radioOption(id)
        compose.onNode(hasAnyAncestor(isDialog()) and hasScrollAction()).performScrollToNode(
            hasText(label(id)) and hasRole(Role.RadioButton),
        )
        return compose.onNode(matcher).assertIsDisplayed()
    }

    // Exercise the screen-reader action rather than injecting a touch into a newly scrolled dialog.
    private fun SemanticsNodeInteraction.activate() {
        performSemanticsAction(SemanticsActions.OnClick) { onClick ->
            assertTrue("The control did not handle its accessibility click", onClick())
        }
    }

    private fun verifyChoice(
        fixture: Fixture,
        palette: AppPalette,
        accent: AppAccentColor,
        labelId: Int,
    ) {
        compose.onNode(isDialog()).assertDoesNotExist()
        fixture.assertColorsSaved(palette, accent)
        assertPaletteSummary(labelId)
    }

    private fun assertPaletteSummary(labelId: Int) {
        val matcher = paletteRow and hasText(label(labelId))
        compose.waitUntil("Color palette row displays ${label(labelId)}", 5_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1
        }
        compose.onNode(matcher).performScrollTo().assertIsDisplayed()
    }

    private fun assertTheme(labelId: Int, enabled: Boolean) {
        val matcher = hasText(label(R.string.settings_theme)) and hasText(label(labelId))
        compose.waitUntil("Theme row displays ${label(labelId)}", 5_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1
        }
        val row = compose.onNode(matcher)
        row.performScrollTo().assertIsDisplayed()
        if (enabled) row.assertIsEnabled() else row.assertIsNotEnabled()
    }

    private fun captureIfRequested(name: String) {
        if (InstrumentationRegistry.getArguments().getString("captureAccentSettings") != "true") return
        compose.waitForIdle()
        val screenshot = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            File(compose.activity.cacheDir, "$name.png").outputStream().use {
                check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            screenshot.recycle()
        }
    }

    /** The real screen, ViewModel and repositories with private test storage and no HTTP. */
    private class Fixture(private val app: Context) {
        private val name = "accent-settings-${UUID.randomUUID()}"
        private val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("${this@Fixture.name}-$name", mode)
        }
        private val file = File(app.cacheDir, "$name.preferences_pb")
        private val owner = SupervisorJob()
        private val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(owner + Dispatchers.IO)) { file }
        private val failNextWrite = AtomicBoolean(false)
        private val committedSettings = MutableStateFlow<Preferences?>(null)
        private val settingsStore = object : DataStore<Preferences> by store {
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                if (failNextWrite.getAndSet(false)) throw IOException("Fixture rejected a settings write")
                return store.updateData(transform).also { committedSettings.value = it }
            }
        }
        private val json = NetworkModule.provideJson()
        private val client = HttpClient(OkHttp) {
            engine { addInterceptor { error("Accent settings must not make HTTP requests") } }
        }
        private val viewModels = ViewModelStore()
        val settings = SettingsRepository(settingsStore, json, context)
        private val sync = SyncRepository(
            dataStore = store,
            settingsRepository = settings,
            serverRepository = ServerRepository(store, OpenCodeApi(client, json, settings, MessageImageCache(context)), json),
            diagnosticLogRepository = DiagnosticLogRepository(store, json, context),
            secretStore = LocalSyncSecretStore(context),
            client = client,
            json = json,
            conflictNotifier = SyncConflictNotifier(context),
            context = context,
        )
        val viewModel = runBlocking(Dispatchers.Main.immediate) {
            SettingsViewModel(settings, sync).also { viewModels.put("settings", it) }
        }

        fun failNextSettingsSave() {
            failNextWrite.set(true)
        }

        suspend fun seedLegacyAccent(accent: AppAccentColor) {
            store.edit { it[SettingsRepository.ACCENT_COLOR_KEY] = accent.id }
        }

        fun assertLegacyAccentUnchanged(accent: AppAccentColor) = runBlocking {
            val preferences = store.data.first()
            assertNull(preferences[SettingsRepository.PALETTE_KEY])
            assertEquals(accent.id, preferences[SettingsRepository.ACCENT_COLOR_KEY])
        }

        fun assertColorsSaved(palette: AppPalette, accent: AppAccentColor): Unit = runBlocking {
            // DataStore's data flow can emit before the temporary file is renamed on the first write.
            // updateData returns only after the write commits.
            checkNotNull(withTimeoutOrNull(5_000) {
                committedSettings.filterNotNull().first {
                    it[SettingsRepository.PALETTE_KEY] == palette.id && it[SettingsRepository.ACCENT_COLOR_KEY] == accent.id
                }
            }) { "DataStore did not save palette ${palette.id} and accent ${accent.id} together" }
            assertTrue("The color choice was not written to the test DataStore file", file.isFile)
            assertEquals(InterfaceColors(palette, accent), settings.interfaceColors.first())
        }

        fun close() = runBlocking {
            withContext(Dispatchers.Main.immediate) { viewModels.clear() }
            owner.cancelAndJoin()
            client.close()
            app.deleteSharedPreferences("$name-sync_secrets")
            if (file.exists()) check(file.delete())
        }
    }
}
