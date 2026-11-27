package dev.minios.ocremote

import android.app.Application
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.ResultReceiver
import androidx.activity.ComponentActivity
import androidx.compose.material3.Button
import androidx.compose.material3.SnackbarHostState
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.repository.*
import dev.minios.ocremote.data.update.UpdateRepository
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure
import dev.minios.ocremote.service.AndroidServerConnectionCommands
import dev.minios.ocremote.service.OpenCodeConnectionService
import dev.minios.ocremote.ui.navigation.savedServerConnect
import dev.minios.ocremote.ui.screens.home.HOME_TOOLBAR_OVERFLOW_TAG
import dev.minios.ocremote.ui.screens.home.HomeScreen
import dev.minios.ocremote.ui.screens.home.HomeViewModel
import dev.minios.ocremote.ui.screens.home.LOCAL_RUNTIME_OVERFLOW_TAG
import dev.minios.ocremote.ui.screens.home.LOCAL_RUNTIME_RUN_COMMAND_PERMISSION
import io.ktor.client.request.HttpRequestPipeline
import io.ktor.http.URLProtocol
import io.ktor.http.encodedPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Emulator fixture with production Home, navigation, runtime manager and callback receiver.
 * Termux package identity, permission and command output are simulated in-process.
 */
class LocalRuntimeHomeNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private fun text(id: Int, vararg args: Any) = compose.activity.getString(id, *args)
    private fun runtimeOverflow() = compose.onNodeWithTag(LOCAL_RUNTIME_OVERFLOW_TAG)
    private fun menuItem(label: Int) = compose.onNode(hasText(text(label)) and hasAnyAncestor(isPopup()))
    private fun openHomeSettings() {
        compose.onNodeWithTag(HOME_TOOLBAR_OVERFLOW_TAG).performClick()
        menuItem(R.string.settings_title).assertIsDisplayed().performClick()
    }
    private fun capture(name: String) {
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        android.os.SystemClock.sleep(200) // Wait for the compositor, including popup windows.
        instrumentation.uiAutomation.takeScreenshot().let { image ->
            File(instrumentation.targetContext.cacheDir, name).outputStream().use {
                image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            image.recycle()
        }
    }

    @Test fun offlineSavedTabStartsVerifiedRuntimeAndAttachesOnceWithoutHome() {
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"))
        val fixture = Fixture(compose.activity, allowLegacyActions = true, holdConnectionAdmission = true)
        val store = ViewModelStore()
        val profile = fixture.saveSecondProfile(LocalServerManager.LOCAL_SERVER_URL)
        val snackbar = SnackbarHostState()
        lateinit var home: HomeViewModel
        try {
            compose.runOnIdle { home = fixture.createHome(); store.put("home", home) }
            compose.setContent {
                OpenCodeTheme(darkTheme = false) {
                    val registry = checkNotNull(LocalActivityResultRegistryOwner.current)
                    CompositionLocalProvider(LocalContext provides fixture, LocalActivityResultRegistryOwner provides registry) {
                        val nav = rememberNavController()
                        val connect = savedServerConnect(nav, home, fixture.connectionCommands, snackbar)
                        NavHost(nav, startDestination = "saved-offline-tab") {
                            composable("saved-offline-tab") { entry ->
                                Button(onClick = { connect(entry, profile); connect(entry, profile) }) {
                                    Text(text(R.string.connect))
                                }
                            }
                        }
                    }
                }
            }
            compose.onNodeWithText(text(R.string.connect)).assertIsDisplayed()
            assertEquals(0, fixture.legacyStarts.get())
            assertTrue(fixture.connectionIntents.isEmpty())
            compose.onNodeWithText(text(R.string.connect)).performClick()
            compose.waitUntil(20_000) { fixture.connectionIntents.isNotEmpty() || snackbar.currentSnackbarData != null }
            assertNull("Explicit Connect failed", snackbar.currentSnackbarData?.visuals?.message)
            val command = fixture.connectionIntents.single()
            assertEquals(OpenCodeConnectionService.ACTION_CONNECT, command.action)
            assertEquals(profile.id, command.getStringExtra(OpenCodeConnectionService.EXTRA_SERVER_ID))
            assertEquals(
                checkNotNull(fixture.savedProfile(profile.id).localConnectionRevision),
                command.getStringExtra(OpenCodeConnectionService.EXTRA_CONNECTION_REVISION),
            )
            assertEquals("Readiness must precede attachment", "1.18.4", home.uiState.value.localControl.runningVersion)
            assertEquals(1, fixture.legacyStarts.get())
            fixture.acknowledgeConnection(command)
            compose.waitUntil(5_000) { home.savedLocalConnect.value == null }
            assertEquals(1, fixture.connectionIntents.size)
            assertEquals(1, fixture.legacyStarts.get())
            compose.onNodeWithText(text(R.string.connect)).assertIsDisplayed()
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            fixture.close()
        }
    }

    @Test fun homeStartsLegacyAndFreshManagerCanStopItWithoutInstallingController() {
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"))
        val fixture = Fixture(compose.activity, allowLegacyActions = true)
        val visible = mutableStateOf(true)
        val store = ViewModelStore()
        lateinit var home: HomeViewModel
        try {
            compose.runOnIdle { home = fixture.createHome(); store.put("home", home) }
            compose.setContent { if (visible.value) OpenCodeTheme(darkTheme = true) {
                val registry = checkNotNull(LocalActivityResultRegistryOwner.current)
                CompositionLocalProvider(LocalContext provides fixture, LocalActivityResultRegistryOwner provides registry) {
                    HomeScreen(viewModel = home)
                }
            } }
            compose.waitUntil(15_000) { home.uiState.value.localControl.canStart }
            assertFalse(home.uiState.value.localControl.installed.controllerReady)
            compose.onNodeWithText(text(R.string.home_local_start)).assertIsEnabled().performClick()
            compose.waitUntil(15_000) { home.uiState.value.localControl.legacyRunning }
            assertEquals(1, fixture.legacyStarts.get())
            assertEquals("Legacy Start must not repeat full version discovery", 1, fixture.commands.get())
            assertFalse(home.uiState.value.localControl.ownedRunning)
            assertEquals("1.18.4", home.uiState.value.localControl.runningVersion)
            capture("local-server-running.png")
            runBlocking { fixture.settings.setLocalServerAutoStart(true) }
            // Recreate both the ViewModel and singleton manager, as after application process death.
            compose.runOnIdle { visible.value = false; store.clear() }
            compose.waitForIdle()
            compose.runOnIdle {
                fixture.recreateManager()
                assertEquals("Cold app restart must restore the confirmed installation immediately",
                    "1.18.4", fixture.manager.observations.snapshot?.installation?.version)
                assertFalse("The restored hint must still allow a fresh background probe", fixture.manager.observations.hasObservation)
                assertNull(fixture.manager.observations.snapshot?.ownedProcess)
                home = fixture.createHome()
                store.put("reopened-home", home)
                visible.value = true
            }
            compose.waitUntil(15_000) { home.uiState.value.localControl.canStop }
            assertEquals(1, fixture.legacyStarts.get())
            compose.onNodeWithText(text(R.string.local_runtime_optional_launch_scripts)).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.home_local_stop)).assertIsEnabled().performClick()
            compose.waitUntil(15_000) { fixture.legacyStops.get() == 1 &&
                home.uiState.value.localRuntimeStatus == dev.minios.ocremote.ui.screens.home.LocalRuntimeStatus.Stopped }
            assertFalse(home.uiState.value.localControl.ownedRunning)
            // A manual Stop must survive a Home recreation even with automatic launch enabled.
            compose.runOnIdle { visible.value = false; store.clear() }
            compose.waitForIdle()
            compose.runOnIdle {
                home = fixture.createHome()
                store.put("after-manual-stop", home)
                visible.value = true
            }
            compose.waitUntil(15_000) { home.uiState.value.localControl.canStart && !home.uiState.value.localControl.checking }
            compose.onNodeWithText(text(R.string.home_local_start)).assertIsDisplayed()
            assertEquals("Home reentry must not undo a manual Stop", 1, fixture.legacyStarts.get())
            assertEquals("Stop and Home returns must not repeat full discovery", 2, fixture.commands.get())
            assertEquals(0, fixture.httpAttempts.get())
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "Legacy Home actions: Start=1; scoped Stop=1; controller bootstrap=0; managed owner=false; matching HTTP=1.18.4.\n")
            })
        } finally {
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "Legacy fixture final counters: starts=${fixture.legacyStarts.get()}; stops=${fixture.legacyStops.get()}; status=${home.uiState.value.localRuntimeStatus}; legacy=${home.uiState.value.localControl.legacyRunning}; content=${fixture.httpAttempts.get()}.\n")
            })
            instrumentation.runOnMainSync { visible.value = false; store.clear() }
            fixture.close()
        }
    }

    @Test fun homeNavigationRecreationAndExplicitChecksHaveCountedDiscovery() {
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk")) {
            "Run this simulated Termux fixture only on the emulator"
        }
        val fixture = Fixture(compose.activity)
        var creations = 0
        lateinit var current: HomeViewModel
        val visible = mutableStateOf(true)
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = fixture.createHome().also {
                creations++
            } as T
        }
        try {
            compose.setContent {
                if (visible.value) {
                OpenCodeTheme(darkTheme = true) {
                    val nav = rememberNavController()
                    NavHost(nav, startDestination = "home") {
                        composable("home") { entry ->
                            val home: HomeViewModel = viewModel(entry, factory = factory)
                            SideEffect { current = home }
                            HomeScreen(viewModel = home, onNavigateToSettings = {
                                nav.navigate("away") { popUpTo("home") { inclusive = true } }
                            })
                        }
                        composable("away") {
                            Button(onClick = { nav.navigate("home") { popUpTo("away") { inclusive = true } } }) {
                                Text("Return Home")
                            }
                        }
                    }
                }
                }
            }
            fun settled() {
                compose.waitUntil(15_000) { creations > 0 &&
                    current.uiState.value.localControl.installed.version == "1.18.4" &&
                    !current.uiState.value.localControl.checking }
                compose.waitForIdle()
            }
            settled()
            assertEquals(1, fixture.commands.get())
            repeat(5) {
                openHomeSettings()
                compose.onNodeWithText("Return Home").assertIsDisplayed().performClick()
                settled()
                assertEquals("Home return ${it + 1} must reuse installation discovery", 1, fixture.commands.get())
            }
            assertEquals("Navigation must really recreate the ViewModel", 6, creations)
            compose.onNodeWithText(text(R.string.local_runtime_version_summary, "1.18.4", "V1"))
                .assertIsDisplayed()
            compose.onNodeWithText(text(R.string.local_runtime_legacy_upgrade_hint)).assertDoesNotExist()
            capture("local-server-stopped.png")
            compose.onNodeWithContentDescription(text(R.string.home_local_launch_options)).performClick()
            compose.onNodeWithText(text(R.string.home_local_server_username_label)).assertIsDisplayed()
            compose.onNodeWithText(text(R.string.local_runtime_choose_branch)).assertDoesNotExist()
            capture("local-server-launch-options.png")
            compose.onNodeWithText(text(R.string.home_local_startup_timeout_label)).performScrollTo()
            capture("local-server-launch-options-more.png")
            compose.onNodeWithText(text(R.string.cancel)).performClick()
            assertEquals("Opening launch options must not dispatch a runtime command", 1, fixture.commands.get())

            runtimeOverflow().performClick()
            capture("local-server-menu.png")
            menuItem(R.string.local_runtime_more_actions).performClick()
            compose.onNodeWithText(text(R.string.local_runtime_copy_check)).assertDoesNotExist()
            capture("local-server-more-actions.png")
            compose.onNodeWithText(text(R.string.local_runtime_technical_details)).performClick()
            compose.onNodeWithText(text(R.string.local_runtime_copy_check)).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.local_runtime_info_address)).assertIsDisplayed()
            compose.onNodeWithText(text(R.string.local_runtime_info_storage)).assertIsDisplayed()
            capture("local-server-technical-details.png")
            compose.onNodeWithContentDescription(text(R.string.close)).performClick()
            assertEquals("More actions must not run a check or update", 1, fixture.commands.get())
            // Check is a direct menu action; a failed probe retains the confirmed installation.
            fixture.hold = true
            runtimeOverflow().performClick()
            menuItem(R.string.local_runtime_check).performClick()
            compose.waitUntil(10_000) { fixture.commands.get() == 2 && fixture.pending != null }
            compose.runOnIdle {
                assertEquals("1.18.4", current.uiState.value.localControl.installed.version)
                assertTrue(current.uiState.value.localControl.checking)
                fixture.reply("""{"schemaVersion":1,"installed":true,"version":null,"channel":null,"source":"legacy","integrity":"unknown","busy":false,"controllerReady":false,"legacyLauncher":true,"running":"unknown","availableBytes":51754355916}""")
            }
            compose.waitUntil(10_000) { current.uiState.value.localProbeFailure == LocalRuntimeProbeFailure.UNAVAILABLE }
            compose.onNodeWithText(text(R.string.local_runtime_version_summary, "1.18.4", "V1"))
                .assertIsDisplayed()
            openHomeSettings()
            compose.onNodeWithText("Return Home").performClick()
            settled()
            assertEquals("Failed Check must not trigger another discovery on reentry", 2, fixture.commands.get())
            fixture.hold = false
            runBlocking { fixture.settings.setLocalServerAllowLan(true) }
            compose.waitUntil(10_000) { fixture.commands.get() == 3 }
            settled()
            compose.runOnIdle { current.expectExternalLocalMaintenance(); current.refreshLocalRuntimeState() }
            compose.waitUntil(10_000) { fixture.commands.get() == 4 }
            settled()
            // A forced Check begins on warm A. B and A arrive while its HTTP read is held.
            fixture.holdHealth = true
            val revision = current.uiState.value.localLaunchRevision
            compose.runOnIdle { current.checkLocalInstallation() }
            assertTrue(fixture.healthEntered.await(5, TimeUnit.SECONDS))
            runBlocking { fixture.settings.setLocalServerAllowLan(false) }
            compose.waitUntil(5_000) { current.uiState.value.localLaunchRevision > revision }
            runBlocking { fixture.settings.setLocalServerAllowLan(true) }
            compose.waitUntil(5_000) { current.uiState.value.localLaunchRevision > revision + 1 }
            assertEquals(4, fixture.commands.get())
            fixture.healthRelease.countDown()
            compose.waitUntil(15_000) { fixture.commands.get() == 5 }
            settled()
            assertTrue(current.uiState.value.localControl.canStart)
            assertEquals(0, fixture.httpAttempts.get())
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "Discovery counts: first=1; five Home recreations=1; explicit failed Check=2; reentry=2; changed config=3; controller invalidation=4; forced Check across warm-cache ABA=5. Legacy Start enabled without controller. Home creations=$creations; content HTTP=0.\n")
            })
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            fixture.close()
        }
    }

    @Test fun externallyStartedServerWithWrongCredentialsStillHasProcessVerifiedStop() {
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"))
        val fixture = Fixture(compose.activity, allowLegacyActions = true, initiallyRunning = true,
            rejectHttpAuth = true, managedControl = true)
        val store = ViewModelStore()
        val visible = mutableStateOf(true)
        lateinit var home: HomeViewModel
        try {
            compose.runOnIdle { home = fixture.createHome(); store.put("home", home) }
            compose.setContent { if (visible.value) OpenCodeTheme(darkTheme = true) {
                val registry = checkNotNull(LocalActivityResultRegistryOwner.current)
                CompositionLocalProvider(LocalContext provides fixture, LocalActivityResultRegistryOwner provides registry) {
                    HomeScreen(viewModel = home)
                }
            } }
            compose.waitUntil(15_000) { home.uiState.value.localControl.canStop &&
                home.uiState.value.localControlMessage == text(R.string.local_runtime_auth_failed) }
            compose.onNodeWithText(text(R.string.home_local_start)).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.home_local_stop)).assertIsEnabled().performClick()
            compose.waitUntil(15_000) { fixture.legacyStops.get() == 1 &&
                home.uiState.value.localRuntimeStatus == dev.minios.ocremote.ui.screens.home.LocalRuntimeStatus.Stopped }
            assertEquals(0, fixture.legacyStarts.get())
            assertFalse(home.uiState.value.localControl.ownedRunning)
        } finally {
            instrumentation.runOnMainSync { visible.value = false; store.clear() }
            fixture.close()
        }
    }

    @Test fun failedLegacyStartCanRetryAfterProcessCheckAndDoublePressSendsOneCommand() {
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"))
        val fixture = Fixture(compose.activity, allowLegacyActions = true).apply { failNextLegacyStart = true }
        val store = ViewModelStore()
        val visible = mutableStateOf(true)
        lateinit var home: HomeViewModel
        try {
            compose.runOnIdle { home = fixture.createHome(); store.put("home", home) }
            compose.setContent { if (visible.value) OpenCodeTheme(darkTheme = true) {
                val registry = checkNotNull(LocalActivityResultRegistryOwner.current)
                CompositionLocalProvider(LocalContext provides fixture, LocalActivityResultRegistryOwner provides registry) {
                    HomeScreen(viewModel = home)
                }
            } }
            compose.waitUntil(15_000) { home.uiState.value.localControl.canStart }
            compose.onNodeWithText(text(R.string.home_local_start)).performClick()
            compose.waitUntil(15_000) { fixture.legacyStarts.get() == 1 &&
                home.uiState.value.localControlOutcomeMessage != null && home.uiState.value.localControl.canStart }
            assertEquals("1.18.4", home.uiState.value.localControl.installed.version)
            assertFalse(home.uiState.value.localControl.installed.lifecycleBusy)
            compose.onNodeWithText(text(R.string.home_local_start)).assertIsEnabled()
            capture("local-server-action-error.png")
            compose.runOnIdle {
                home.startLocalServer(fixture)
                home.startLocalServer(fixture)
            }
            compose.waitUntil(15_000) { home.uiState.value.localControl.legacyRunning }
            assertEquals("One failed command and exactly one retry", 2, fixture.legacyStarts.get())
            compose.onNodeWithText(text(R.string.home_local_stop)).performClick()
            compose.waitUntil(15_000) { fixture.legacyStops.get() == 1 && home.uiState.value.localControl.canStart }
        } finally {
            instrumentation.runOnMainSync { visible.value = false; store.clear() }
            fixture.close()
        }
    }

    @Test fun legacyUpdateUsesOneConfirmationAndRetainsRunningServerOnFailureOrNoop() {
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"))
        val fixture = Fixture(compose.activity, allowLegacyActions = true, initiallyRunning = true)
        val visible = mutableStateOf(true)
        val store = ViewModelStore()
        lateinit var home: HomeViewModel
        try {
            compose.runOnIdle { home = fixture.createHome(); store.put("home", home) }
            compose.setContent { if (visible.value) OpenCodeTheme(darkTheme = false) {
                val registry = checkNotNull(LocalActivityResultRegistryOwner.current)
                CompositionLocalProvider(LocalContext provides fixture, LocalActivityResultRegistryOwner provides registry) {
                    HomeScreen(viewModel = home)
                }
            } }
            compose.waitUntil(15_000) { home.uiState.value.localControl.canUpdate && home.uiState.value.localControl.legacyRunning }
            fun openUpdate() {
                runtimeOverflow().performClick()
                menuItem(R.string.local_runtime_update_opencode).performClick()
                compose.onNodeWithText(text(R.string.local_runtime_optional_launch_scripts)).assertDoesNotExist()
                compose.onNodeWithText(text(R.string.local_runtime_choose_branch)).assertDoesNotExist()
                compose.onNodeWithText(text(R.string.local_runtime_confirm_update)).assertIsDisplayed().assertIsEnabled()
            }
            openUpdate()
            capture("local-server-legacy-update-confirm.png")
            assertEquals(0, fixture.legacyUpdates.get())
            fixture.failNextLegacyUpdate = true
            compose.onNodeWithText(text(R.string.local_runtime_confirm_update)).performClick()
            compose.waitUntil(15_000) { fixture.legacyUpdates.get() == 1 && home.uiState.value.localControl.canUpdate }
            assertEquals(text(R.string.update_prepare_error), home.uiState.value.localControlOutcomeMessage)
            assertTrue(home.uiState.value.localControl.legacyRunning)
            assertEquals("1.18.4", home.uiState.value.localControl.installed.version)
            compose.onNodeWithContentDescription(text(R.string.close)).performClick()
            openUpdate()
            compose.onNodeWithText(text(R.string.local_runtime_confirm_update)).performClick()
            compose.waitUntil(15_000) { home.uiState.value.localControl.installed.version == "1.19.5" &&
                home.uiState.value.localControl.canUpdate && home.uiState.value.localControl.canStart }
            assertEquals(2, fixture.legacyUpdates.get())
            assertFalse(home.uiState.value.localControl.installed.controllerReady)
            assertEquals(dev.minios.ocremote.domain.model.LocalServerChannel.V1, home.uiState.value.localControl.installed.channel)
            assertEquals(dev.minios.ocremote.ui.screens.home.LocalRuntimeStatus.Stopped, home.uiState.value.localRuntimeStatus)
            compose.onNodeWithContentDescription(text(R.string.close)).performClick()
            capture("local-server-legacy-updated-stopped.png")
            compose.onNodeWithText(text(R.string.home_local_start)).performClick()
            compose.waitUntil(15_000) { home.uiState.value.localControl.legacyRunning }
            assertEquals("1.19.5", home.uiState.value.localControl.runningVersion)
            compose.runOnIdle {
                val snapshot = home.uiState.value.localControl
                repeat(2) { home.maintainLocalRuntime(dev.minios.ocremote.domain.model.LocalRuntimeMaintenance.UPDATE, snapshot) }
            }
            compose.waitUntil(15_000) { fixture.legacyUpdates.get() == 3 && home.uiState.value.localControl.canUpdate }
            assertEquals("Double submission must produce one command", 3, fixture.legacyUpdates.get())
            assertEquals(text(R.string.update_up_to_date), home.uiState.value.localControlOutcomeMessage)
            assertTrue("An already-current server must stay running", home.uiState.value.localControl.legacyRunning)
            assertEquals(0, fixture.legacyStops.get())
            compose.onNodeWithText(text(R.string.home_local_stop)).assertIsDisplayed().assertIsEnabled()
        } finally {
            instrumentation.runOnMainSync { visible.value = false; store.clear() }
            fixture.close()
        }
    }


    @Test fun oneWayUpgradeUsesExistingLegacyInstallationAndV2LaunchKeepsSavedCredentials() {
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"))
        val fixture = Fixture(compose.activity, allowLegacyActions = true, initiallyRunning = true,
            initialVersion = "1.19.5", requireV2Auth = true)
        val visible = mutableStateOf(true)
        val dark = mutableStateOf(false)
        val store = ViewModelStore()
        lateinit var home: HomeViewModel
        try {
            runBlocking { fixture.settings.setLocalServerUsername("retained-v1-user") }
            compose.runOnIdle { home = fixture.createHome(); store.put("home", home) }
            compose.setContent { if (visible.value) OpenCodeTheme(darkTheme = dark.value) {
                val registry = checkNotNull(LocalActivityResultRegistryOwner.current)
                CompositionLocalProvider(LocalContext provides fixture, LocalActivityResultRegistryOwner provides registry) {
                    HomeScreen(viewModel = home)
                }
            } }
            compose.waitUntil(15_000) { home.uiState.value.localControl.canUpgradeToV2 && home.uiState.value.localControl.legacyRunning }
            runtimeOverflow().performClick()
            menuItem(R.string.server_settings_title).assertDoesNotExist()
            capture("local-server-v1-menu.png")
            menuItem(R.string.local_runtime_switch).performClick()
            compose.onNodeWithText(text(R.string.local_runtime_choose_branch)).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.local_runtime_optional_launch_scripts)).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.local_runtime_upgrade_warning)).assertIsDisplayed()
            capture("local-server-v2-upgrade-confirm.png")
            assertEquals(0, fixture.legacyUpdates.get())
            compose.onNodeWithText(text(R.string.local_runtime_confirm_switch)).performScrollTo().performClick()
            compose.waitUntil(15_000) { home.uiState.value.localControl.installed.version == "2.2.5" &&
                home.uiState.value.localControl.canStart && !home.uiState.value.localControl.checking }
            assertEquals(1, fixture.legacyUpdates.get())
            assertFalse(home.uiState.value.localControl.canUpgradeToV2)
            assertFalse(home.uiState.value.localControl.installed.controllerReady)
            compose.onNodeWithContentDescription(text(R.string.close)).performClick()
            compose.runOnIdle { repeat(2) { home.startLocalServer(fixture) } }
            compose.waitUntil(15_000) { home.uiState.value.localControl.legacyRunning }
            assertEquals(1, fixture.legacyStarts.get())
            val password = home.uiState.value.localServerPassword
            assertTrue(password.length >= 32)
            assertEquals("retained-v1-user", home.uiState.value.localServerUsername)
            assertEquals(password, runBlocking { fixture.settings.localServerPassword.first() })
            compose.waitUntil(10_000) { home.uiState.value.servers.any {
                it.url.contains("127.0.0.1:4096") && it.username == "opencode" && it.password == password
            } }
            capture("local-server-v2-running.png")
            runtimeOverflow().performClick()
            menuItem(R.string.local_runtime_switch).assertDoesNotExist()
            menuItem(R.string.local_runtime_more_actions).performClick()
            compose.onNodeWithText(text(R.string.local_runtime_technical_details)).performClick()
            compose.onNodeWithText(text(R.string.local_runtime_copy_check)).assertDoesNotExist()
            compose.onNodeWithText(text(R.string.local_runtime_info_storage)).assertIsDisplayed()
            compose.waitUntil(10_000) { home.uiState.value.localResidentBytes == fixture.residentBytes }
            compose.onNodeWithText(text(R.string.local_runtime_info_memory)).assertIsDisplayed()
            compose.onNodeWithText(android.text.format.Formatter.formatShortFileSize(
                compose.activity, fixture.residentBytes)).assertIsDisplayed()
            val previousChecks = fixture.commands.get()
            fixture.residentBytes = 512_000_000L
            compose.onNodeWithText(text(R.string.local_runtime_check)).performScrollTo().performClick()
            compose.waitUntil(10_000) { home.uiState.value.localResidentBytes == fixture.residentBytes &&
                !home.uiState.value.localControl.checking }
            assertEquals(previousChecks + 1, fixture.commands.get())
            compose.onNodeWithText(android.text.format.Formatter.formatShortFileSize(
                compose.activity, fixture.residentBytes)).assertIsDisplayed()
            capture("local-server-v2-information-light.png")
            compose.runOnIdle { dark.value = true }
            capture("local-server-v2-information-dark.png")
            compose.onNodeWithContentDescription(text(R.string.close)).performClick()
            compose.onNodeWithContentDescription(text(R.string.home_local_launch_options)).performClick()
            compose.onNodeWithText(text(R.string.local_runtime_v2_auth_hint)).assertIsDisplayed()
            capture("local-server-v2-launch-options.png")
            compose.onNodeWithText(text(R.string.cancel)).performClick()
            compose.onNodeWithText(text(R.string.home_local_stop)).performClick()
            compose.waitUntil(15_000) { fixture.legacyStops.get() == 1 && home.uiState.value.localControl.canStart }
            compose.onNodeWithText(text(R.string.home_local_start)).performClick()
            compose.waitUntil(15_000) { fixture.legacyStarts.get() == 2 && home.uiState.value.localControl.legacyRunning }
            assertEquals(password, home.uiState.value.localServerPassword)
            compose.runOnIdle {
                home.maintainLocalRuntime(dev.minios.ocremote.domain.model.LocalRuntimeMaintenance.UPGRADE_V2,
                    home.uiState.value.localControl, dev.minios.ocremote.domain.model.LocalServerChannel.V1)
            }
            assertEquals("A stale/reverse upgrade cannot dispatch", 1, fixture.legacyUpdates.get())
        } finally {
            instrumentation.runOnMainSync { visible.value = false; store.clear() }
            fixture.close()
        }
    }

    @Test fun healthyLegacyEndpointDoesNotNeedProcessDiscoveryOrAnotherStart() {
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk"))
        val fixture = Fixture(compose.activity, initiallyRunning = true)
        try {
            val configuration = LocalRuntimeLaunchConfiguration(dev.minios.ocremote.domain.model.LocalServerChannel.V1,
                false, "", "localhost,127.0.0.1", false, "", "", true, 10)
            val result = runBlocking { fixture.manager.startExistingRuntime(fixture, configuration, "1.18.4") { true } }
            assertEquals("1.18.4", result.getOrThrow())
            assertEquals("No proot/version probe is needed for an already healthy endpoint", 0, fixture.commands.get())
            assertEquals(0, fixture.processChecks.get())
            assertEquals(0, fixture.legacyStarts.get())
        } finally { fixture.close() }
    }

    @Test fun connectAdmissionAndDisconnectUseTheSelectedProfileAndDoNotClearAnotherSpinner() {
        val fixture = Fixture(compose.activity, initiallyRunning = true, holdConnectionAdmission = true)
        val store = ViewModelStore()
        lateinit var home: HomeViewModel
        try {
            compose.runOnIdle { home = fixture.createHome(); store.put("home", home) }
            compose.waitUntil(15_000) { fixture.connectionIntents.size == 1 }
            val first = home.uiState.value.servers.single()
            val second = fixture.saveSecondProfile(first.url)
            compose.waitUntil(5_000) { home.uiState.value.servers.any { it.id == second.id } }

            compose.runOnIdle {
                home.connectToServer(second.id)
                home.connectToServer(second.id)
            }
            compose.waitUntil(15_000) { fixture.connectionIntents.size == 2 }
            assertEquals(setOf(first.id, second.id), home.uiState.value.connectingServerIds)
            assertEquals(second.id, fixture.connectionIntents[1].getStringExtra(OpenCodeConnectionService.EXTRA_SERVER_ID))

            compose.runOnIdle {
                home.disconnectFromServer(second.id)
                home.connectToServer(second.id)
            }
            compose.waitUntil(15_000) { fixture.connectionIntents.size == 4 }
            val disconnect = fixture.connectionIntents[2]
            assertEquals(OpenCodeConnectionService.ACTION_DISCONNECT, disconnect.action)
            assertEquals(second.id, disconnect.getStringExtra(OpenCodeConnectionService.EXTRA_SERVER_ID))
            fixture.acknowledgeConnection(fixture.connectionIntents[1]) // Retired attempt.
            compose.waitForIdle()
            assertEquals(setOf(first.id, second.id), home.uiState.value.connectingServerIds)
            fixture.acknowledgeConnection(fixture.connectionIntents[3])
            compose.waitUntil(5_000) { home.uiState.value.connectingServerIds == setOf(first.id) }
            fixture.acknowledgeConnection(fixture.connectionIntents[0])
            compose.waitUntil(5_000) { home.uiState.value.connectingServerIds.isEmpty() }
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            fixture.close()
        }
    }

    @Test fun rediscoveringTheSameRunningLocalProfileDoesNotReplayAnUnacceptedConnection() {
        val fixture = Fixture(compose.activity, initiallyRunning = true)
        val store = ViewModelStore()
        lateinit var home: HomeViewModel
        try {
            compose.runOnIdle { home = fixture.createHome(); store.put("home", home) }
            compose.waitUntil(15_000) {
                fixture.connectionIntents.isNotEmpty() && home.uiState.value.localControl.legacyRunning &&
                    home.uiState.value.connectingServerIds.isEmpty()
            }
            val discoveries = fixture.commands.get()
            compose.runOnIdle { home.refreshLocalRuntimeState(force = true) }
            compose.waitUntil(15_000) {
                fixture.commands.get() > discoveries && !home.uiState.value.localControl.checking
            }
            assertEquals(1, fixture.connectionIntents.size)
        } finally {
            instrumentation.runOnMainSync { store.clear() }
            fixture.close()
        }
    }

    private class MemoryPreferences : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }

    private class Fixture(
        base: Context,
        private val allowLegacyActions: Boolean = false,
        initiallyRunning: Boolean = false,
        private val rejectHttpAuth: Boolean = false,
        private val managedControl: Boolean = false,
        initialVersion: String = "1.18.4",
        private val requireV2Auth: Boolean = false,
        private val holdConnectionAdmission: Boolean = false,
    ) : ContextWrapper(base) {
        val commands = AtomicInteger()
        val httpAttempts = AtomicInteger()
        val legacyStarts = AtomicInteger()
        val processChecks = AtomicInteger()
        val memoryChecks = AtomicInteger()
        @Volatile var residentBytes = 384_000_000L
        val legacyStops = AtomicInteger()
        val legacyUpdates = AtomicInteger()
        val connectionIntents = CopyOnWriteArrayList<Intent>()
        @Volatile private var installedVersion = initialVersion
        @Volatile var failNextLegacyUpdate = false
        @Volatile private var healthy = initiallyRunning
        @Volatile var failNextLegacyStart = false
        @Volatile var hold = false
        @Volatile var pending: PendingIntent? = null
        @Volatile var holdHealth = false
        val healthEntered = CountDownLatch(1)
        val healthRelease = CountDownLatch(1)
        private val healthServer = ServerSocket(4096, 0, InetAddress.getByName("127.0.0.1"))
        private val healthThread = Thread {
            while (!healthServer.isClosed) {
                try {
                    healthServer.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        reader.readLine()
                        val headers = mutableListOf<String>()
                        while (true) {
                            val line = reader.readLine()
                            if (line.isNullOrEmpty()) break
                            headers += line
                        }
                        val v2Password = runBlocking { settings.localServerPassword.first() }
                        val v2Auth = "Basic " + java.util.Base64.getEncoder()
                            .encodeToString(("opencode:" + v2Password).toByteArray())
                        val badV2Auth = requireV2Auth && installedVersion.startsWith("2.") &&
                            (v2Password.isBlank() || headers.none { it.equals("Authorization: " + v2Auth, ignoreCase = true) })
                        if (holdHealth) { holdHealth = false; healthEntered.countDown(); healthRelease.await(10, TimeUnit.SECONDS) }
                        val body = if (healthy) """{"healthy":true,"version":"$installedVersion"}""" else """{"healthy":false}"""
                        val status = if (healthy && (rejectHttpAuth || badV2Auth)) "401 Unauthorized" else "200 OK"
                        socket.getOutputStream().write(("HTTP/1.1 $status\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: ${body.length}\r\n\r\n" + body).toByteArray())
                    }
                } catch (_: IOException) { if (!healthServer.isClosed) throw IllegalStateException("Fixture health socket failed") }
            }
        }.apply { isDaemon = true; start() }
        private val root = File(cacheDir, "runtime-home-${System.nanoTime()}").apply { mkdirs() }
        override fun getFilesDir() = root
        override fun getDatabasePath(name: String) = File(root, name)

        // ContextCompat checks the caller through checkPermission; installation caching uses
        // checkSelfPermission. Only the simulated Termux permission is granted by this wrapper.
        override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
            if (permission == LOCAL_RUNTIME_RUN_COMMAND_PERMISSION &&
                pid == android.os.Process.myPid() && uid == android.os.Process.myUid()
            ) PackageManager.PERMISSION_GRANTED else super.checkPermission(permission, pid, uid)

        override fun checkSelfPermission(permission: String): Int =
            if (permission == LOCAL_RUNTIME_RUN_COMMAND_PERMISSION) PackageManager.PERMISSION_GRANTED
            else super.checkSelfPermission(permission)

        private val installedTermux = PackageInfo().apply {
            packageName = "com.termux"
            firstInstallTime = 1L
            lastUpdateTime = firstInstallTime
            applicationInfo = ApplicationInfo().apply {
                uid = 10_000
                flags = ApplicationInfo.FLAG_INSTALLED
            }
        }
        private val json = NetworkModule.provideJson()
        private val preferences = MemoryPreferences()
        val settings = SettingsRepository(preferences, json, this)
        var manager = createManager()
            private set
        private fun createManager() = LocalServerManager(this, json) { installedTermux }
        fun recreateManager() { manager = createManager() }
        private val client = NetworkModule.provideHttpClient(json).also {
            it.requestPipeline.intercept(HttpRequestPipeline.Before) {
                if (context.url.protocol == URLProtocol.HTTP && context.url.host == "127.0.0.1" &&
                    context.url.port == 4096 && context.url.encodedPath in setOf("/api/info", "/global/health")
                ) return@intercept
                httpAttempts.incrementAndGet()
                throw IOException("Content requests forbidden in Home fixture")
            }
        }
        private val api = OpenCodeApi(client, json, settings, MessageImageCache(this))
        private val servers = ServerRepository(preferences, api, json)
        private val logs = DiagnosticLogRepository(preferences, json, this)
        private val updates = UpdateRepository(this, client, json, preferences)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val events = ServerEventStore(scope)
        private val app = object : Application() {
            init { attachBaseContext(this@Fixture) }
            override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int) = false
            override fun unbindService(connection: ServiceConnection) = Unit
        }
        val connectionCommands = AndroidServerConnectionCommands(app)
        fun createHome() = HomeViewModel(app, servers, api, manager, settings, logs, updates, events, connectionCommands)

        fun saveSecondProfile(url: String) = runBlocking { servers.addServer(url, username = "second", name = "Second") }
        fun savedProfile(id: String) = runBlocking { servers.servers.first().single { it.id == id } }

        @Suppress("DEPRECATION")
        fun acknowledgeConnection(intent: Intent) =
            intent.getParcelableExtra<ResultReceiver>(OpenCodeConnectionService.EXTRA_COMMAND_COMPLETED)?.send(
                if (intent.hasExtra(OpenCodeConnectionService.EXTRA_CONNECTION_REVISION))
                    OpenCodeConnectionService.RESULT_CONNECTION_ADMITTED else 0,
                null,
            )

        override fun startForegroundService(service: Intent): ComponentName {
            if (service.component?.className == OpenCodeConnectionService::class.java.name) {
                connectionIntents += service
                if (!holdConnectionAdmission || service.action != OpenCodeConnectionService.ACTION_CONNECT) {
                    acknowledgeConnection(service)
                }
                return service.component!!
            }
            check(service.component?.packageName == "com.termux")
            val args = service.getStringArrayExtra("com.termux.RUN_COMMAND_ARGUMENTS")!!
            check(args.first() == "--noprofile") { "Only read-only discovery may be dispatched" }
            @Suppress("DEPRECATION")
            pending = service.getParcelableExtra("com.termux.RUN_COMMAND_PENDING_INTENT")
            if (args.last().contains("# OC_REMOTE_LEGACY_UPDATE")) {
                check(allowLegacyActions)
                check(!args.last().contains("upgrade-control"))
                val installsV1 = "https://opencode.ai/install" in args.last()
                val installsV2 = "https://opencode.ai/v2/install" in args.last()
                check(installsV1 != installsV2) { "Legacy update must target exactly one official installer" }
                legacyUpdates.incrementAndGet()
                when {
                    failNextLegacyUpdate -> {
                        failNextLegacyUpdate = false
                        reply("""{"result":"failed","reason":"download"}""")
                    }
                    installedVersion == "1.19.5" && installsV1 ->
                        reply("""{"result":"unchanged","version":"$installedVersion"}""")
                    else -> {
                        installedVersion = if (installsV2) "2.2.5" else "1.19.5"
                        healthy = false
                        reply("""{"result":"updated","version":"$installedVersion"}""")
                    }
                }
                return service.component!!
            }
            if (args.last().contains("# OC_REMOTE_MEMORY_CHECK")) {
                memoryChecks.incrementAndGet()
                reply(if (healthy) residentBytes.toString() else "null")
                return service.component!!
            }
            if (args.last().contains("# OC_REMOTE_PROCESS_CHECK")) {
                processChecks.incrementAndGet()
                reply(if (healthy) "running\n" else "stopped\n")
                return service.component!!
            }
            if (args.last().contains("# OC_REMOTE_LEGACY_START") || args.last().contains("# OC_REMOTE_PROCESS_STOP")) {
                check(allowLegacyActions)
                check(!args.last().contains("upgrade-control") && !args.last().contains("curl -fsSL"))
                if (args.last().contains("# OC_REMOTE_LEGACY_START")) {
                    legacyStarts.incrementAndGet()
                    if (requireV2Auth && installedVersion.startsWith("2.")) {
                        val password = runBlocking { settings.localServerPassword.first() }
                        check(password.isNotBlank() && args.last().contains(password))
                    }
                    if (failNextLegacyStart) {
                        failNextLegacyStart = false
                        reply("fixture launch failure", exitCode = 1)
                    } else {
                        healthy = true
                        pending = null
                    }
                } else {
                    legacyStops.incrementAndGet()
                    healthy = false
                    reply("stopped\n")
                }
                return service.component!!
            }
            commands.incrementAndGet()
            val status = STATUS.replace("1.18.4", installedVersion)
                .replace("\"channel\":\"v1\"", "\"channel\":\"v" + installedVersion.substringBefore(".") + "\"")
            if (!hold) reply(if (managedControl) status.replace("\"source\":\"legacy\"", "\"source\":\"managed\"")
                .replace("\"controllerReady\":false", "\"controllerReady\":true") else status)
            return service.component!!
        }
        fun reply(stdout: String, exitCode: Int = 0) {
            val callback = checkNotNull(pending)
            pending = null
            callback.send(this, 0, Intent().putExtra("result", Bundle().apply {
                putInt("exitCode", exitCode)
                putInt("err", -1) // Actual Termux success contract, including Samsung diagnosis.
                putString("stdout", stdout)
            }))
        }
        fun close() {
            healthRelease.countDown(); healthServer.close(); healthThread.join(2000)
            pending?.cancel(); scope.cancel(); client.close(); root.deleteRecursively()
        }
        companion object {
            const val STATUS = """{"schemaVersion":1,"installed":true,"version":"1.18.4","channel":"v1","source":"legacy","integrity":"ok","busy":false,"controllerReady":false,"legacyLauncher":true,"running":"unknown","availableBytes":51754355916}"""
        }
    }
}
