package dev.minios.ocremote

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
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
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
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
import dev.minios.ocremote.ui.screens.settings.SettingsScreen
import dev.minios.ocremote.ui.screens.settings.SettingsViewModel
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

class AccentSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun globalSettingsExposesTheAccentAndExactlyOneSelectedRadioOption() {
        val visible = mutableStateOf(true)
        val fixture = Fixture(compose.activity.applicationContext)
        val amoled = InstrumentationRegistry.getArguments().getString("verifyAccentAmoled") == "true"
        try {
            compose.setContent {
                if (visible.value) {
                    val accent by fixture.settings.accentColor.collectAsState(AppAccentColor.DEFAULT)
                    val dynamic by fixture.settings.dynamicColor.collectAsState(false)
                    OpenCodeTheme(darkTheme = amoled, amoledDark = amoled, accentColor = accent, dynamicColor = dynamic) {
                        SettingsScreen(onNavigateBack = {}, viewModel = fixture.viewModel)
                    }
                }
            }

            val accentRow = hasText(label(R.string.settings_accent_color)) and hasRole(Role.Button)
            val row = compose.onNode(accentRow)
            row.performScrollTo().assertIsDisplayed().assertHasClickAction()
            compose.onNode(accentRow and hasText(label(R.string.settings_accent_default))).assertIsDisplayed()
            row.activate()
            option(R.string.settings_accent_default).assertIsSelected().assertHasClickAction()
            option(R.string.settings_accent_teal).assertIsNotSelected().activate()
            verifyChoice(fixture, accentRow, null, AppAccentColor.TEAL, R.string.settings_accent_teal)
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                runBlocking { fixture.settings.setDynamicColor(true) }
                compose.waitUntil(5_000) {
                    compose.onAllNodes(accentRow and hasText(label(R.string.settings_dynamic_color_desc)))
                        .fetchSemanticsNodes().isNotEmpty()
                }
                row.assertIsNotEnabled()
                assertEquals(AppAccentColor.TEAL, runBlocking { fixture.settings.accentColor.first() })
                runBlocking { fixture.settings.setDynamicColor(false) }
                compose.waitUntil(5_000) {
                    compose.onAllNodes(accentRow and hasText(label(R.string.settings_accent_teal)))
                        .fetchSemanticsNodes().isNotEmpty()
                }
                row.assertIsEnabled()
            }
            captureIfRequested(if (amoled) "accent-settings-amoled" else "accent-settings-light")

            row.activate()
            val options = listOf(
                R.string.settings_accent_default,
                R.string.settings_accent_blue,
                R.string.settings_accent_teal,
                R.string.settings_accent_rose,
                R.string.settings_accent_amber,
            )
            options.forEach { id ->
                if (id == R.string.settings_accent_teal) option(id).assertIsSelected()
                else option(id).assertIsNotSelected()
            }
            option(R.string.settings_accent_teal).assertIsSelected()
            captureIfRequested(if (amoled) "accent-dialog-amoled" else "accent-dialog-light")

            option(R.string.settings_accent_default).activate()
            verifyChoice(fixture, accentRow, AppAccentColor.TEAL.id, AppAccentColor.DEFAULT, R.string.settings_accent_default)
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
                fixture.settings.setAccentColor(AppAccentColor.TEAL)
            }
            compose.setContent {
                val theme by fixture.settings.appTheme.collectAsState("dark")
                val accent by fixture.settings.accentColor.collectAsState(AppAccentColor.TEAL)
                if (visible.value) OpenCodeTheme(darkTheme = theme == "dark", accentColor = accent) {
                    SettingsScreen(onNavigateBack = {}, viewModel = fixture.viewModel)
                }
            }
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

    private fun hasRole(role: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, role)

    private fun option(id: Int): SemanticsNodeInteraction {
        val dialog = hasAnyAncestor(isDialog())
        val matcher = dialog and hasText(label(id)) and hasRole(Role.RadioButton) and hasClickAction()
        compose.onNode(dialog and hasScrollAction()).performScrollToNode(matcher)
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
        row: SemanticsMatcher,
        previousId: String?,
        accent: AppAccentColor,
        labelId: Int,
    ) {
        compose.onNode(isDialog()).assertDoesNotExist()
        fixture.assertAccentSaved(previousId, accent)
        val matcher = row and hasText(label(labelId))
        compose.waitUntil("Settings row displays accent ${accent.id}", 5_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1
        }
        compose.onNode(matcher).assertIsDisplayed()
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
        private val json = NetworkModule.provideJson()
        private val client = HttpClient(OkHttp) {
            engine { addInterceptor { error("Accent settings must not make HTTP requests") } }
        }
        private val viewModels = ViewModelStore()
        val settings = SettingsRepository(store, json, context)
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

        fun assertAccentSaved(previousId: String?, expected: AppAccentColor): Unit = runBlocking {
            val key = SettingsRepository.ACCENT_COLOR_KEY
            val preferences = checkNotNull(withTimeoutOrNull(5_000) {
                store.data.first { it[key] != previousId }
            }) { "DataStore accent did not change from $previousId after selecting ${expected.id}" }
            assertEquals("Unexpected accent ID written to DataStore", expected.id, preferences[key])
            assertEquals(expected, settings.accentColor.first())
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
