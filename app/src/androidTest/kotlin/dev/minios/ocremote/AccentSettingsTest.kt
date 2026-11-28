package dev.minios.ocremote

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.ViewModelStore
import androidx.test.espresso.Espresso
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
import dev.minios.ocremote.ui.screens.settings.SettingsScreen
import dev.minios.ocremote.ui.screens.settings.SettingsViewModel
import dev.minios.ocremote.ui.theme.OpenCodeTheme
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class AccentSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun globalSettingsExposesOneColorPaletteAndSavesExclusiveChoices() {
        val visible = mutableStateOf(true)
        val fixture = Fixture(compose.activity.applicationContext)
        val amoled = InstrumentationRegistry.getArguments().getString("verifyAccentAmoled") == "true"
        try {
            compose.setContent {
                if (visible.value) {
                    val accent by fixture.settings.accentColor.collectAsState(AppAccentColor.DEFAULT)
                    val dynamic by fixture.settings.dynamicColor.collectAsState(false)
                    val palette by fixture.settings.palette.collectAsState(AppPalette.DEFAULT)
                    OpenCodeTheme(
                        darkTheme = amoled,
                        amoledDark = amoled,
                        accentColor = accent,
                        dynamicColor = dynamic,
                        palette = palette,
                    ) {
                        SettingsScreen(onNavigateBack = {}, viewModel = fixture.viewModel)
                    }
                }
            }

            compose.onAllNodes(
                hasRole(Role.Button) and
                    (hasText(label(R.string.settings_color_palette)) or hasText(label(R.string.settings_accent_default))),
            ).assertCountEquals(1)
            val row = compose.onNode(paletteRow)
            row.performScrollTo().assertIsDisplayed().assertHasClickAction()
            assertPaletteSummary(R.string.settings_accent_default)
            openPalette()
            option(R.string.settings_accent_default).assertIsSelected().assertHasClickAction()
            option(R.string.settings_accent_teal).assertIsNotSelected().activate()
            verifyChoice(fixture, AppPalette.DEFAULT, AppAccentColor.TEAL, R.string.settings_accent_teal)
            captureIfRequested(if (amoled) "accent-settings-amoled" else "accent-settings-light")

            openPalette()
            val options = listOf(
                R.string.settings_accent_default,
                R.string.settings_accent_blue,
                R.string.settings_accent_teal,
                R.string.settings_accent_rose,
                R.string.settings_accent_amber,
                R.string.settings_accent_purple,
                R.string.settings_accent_green,
                R.string.settings_palette_latte,
                R.string.settings_palette_frappe,
                R.string.settings_palette_macchiato,
                R.string.settings_palette_mocha,
                R.string.settings_palette_dracula,
                R.string.settings_palette_nord,
                R.string.settings_palette_solarized_light,
                R.string.settings_palette_solarized_dark,
                R.string.settings_palette_gruvbox_dark,
            )
            assertSelectedOption(options, R.string.settings_accent_teal)
            option(R.string.settings_accent_teal).assertIsSelected()
            captureIfRequested(if (amoled) "accent-dialog-amoled" else "accent-dialog-light")

            option(R.string.settings_palette_solarized_light).activate()
            verifyChoice(fixture, AppPalette.SOLARIZED_LIGHT, AppAccentColor.DEFAULT, R.string.settings_palette_solarized_light)
            assertTheme(R.string.settings_theme_light, enabled = false)

            openPalette()
            option(R.string.settings_palette_solarized_light).assertIsSelected()
            option(R.string.settings_palette_mocha).activate()
            verifyChoice(fixture, AppPalette.CATPPUCCIN_MOCHA, AppAccentColor.DEFAULT, R.string.settings_palette_mocha)
            assertTheme(R.string.settings_theme_dark, enabled = false)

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
                assertTheme(R.string.settings_theme_dark, enabled = false)
            }

            openPalette()
            compose.onNode(radioOption(R.string.settings_palette_mocha)).assertIsDisplayed().assertIsSelected()
            assertSelectedOption(options, R.string.settings_palette_mocha)
            option(R.string.settings_accent_green).activate()
            verifyChoice(fixture, AppPalette.DEFAULT, AppAccentColor.GREEN, R.string.settings_accent_green)
            assertTheme(R.string.settings_theme_system, enabled = true)

            openPalette()
            option(R.string.settings_accent_green).assertIsSelected()
            option(R.string.settings_accent_default).activate()
            verifyChoice(fixture, AppPalette.DEFAULT, AppAccentColor.DEFAULT, R.string.settings_accent_default)
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            fixture.close()
        }
    }

    private fun label(id: Int): String = compose.activity.getString(id)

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
                val accent by fixture.settings.accentColor.collectAsState(AppAccentColor.TEAL)
                if (visible.value) OpenCodeTheme(darkTheme = theme == "dark", accentColor = accent) {
                    SettingsScreen(onNavigateBack = {}, viewModel = fixture.viewModel)
                }
            }

            assertPaletteSummary(R.string.settings_accent_teal)
            openPalette()
            option(R.string.settings_accent_teal).assertIsSelected()
            option(R.string.settings_accent_default).assertIsNotSelected()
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
                compose.onNode(dialog and SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
                    .assertIsSelected()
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
            runBlocking { fixture.settings.setInterfaceColors(AppPalette.DEFAULT, AppAccentColor.BLUE) }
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
            verifyChoice(fixture, AppPalette.DEFAULT, AppAccentColor.BLUE, R.string.settings_accent_blue)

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

    private fun option(id: Int): SemanticsNodeInteraction {
        val matcher = radioOption(id)
        compose.onNode(hasAnyAncestor(isDialog()) and hasScrollAction()).performScrollToNode(matcher)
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
        val row = compose.onNode(hasText(label(R.string.settings_theme)) and hasText(label(labelId)))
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
            assertEquals(palette, settings.palette.first())
            assertEquals(accent, settings.accentColor.first())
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
