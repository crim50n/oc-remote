package dev.minios.ocremote

import dev.minios.ocremote.ui.theme.OpenCodeTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.domain.model.LocalRuntimeControlState
import dev.minios.ocremote.domain.model.LocalRuntimeInstallation
import dev.minios.ocremote.domain.model.LocalServerChannel
import dev.minios.ocremote.ui.screens.home.LocalRuntimeCard
import dev.minios.ocremote.ui.screens.home.LOCAL_RUNTIME_OVERFLOW_TAG
import dev.minios.ocremote.ui.screens.home.LocalRuntimeStatus
import dev.minios.ocremote.ui.screens.home.LocalRuntimeDialog
import dev.minios.ocremote.domain.model.LocalRuntimeMaintenance
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class LocalRuntimeCardTest {
    @get:Rule val compose = createComposeRule()
    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    private fun show(control: LocalRuntimeControlState, status: LocalRuntimeStatus, onStart: () -> Unit = {}, onManage: () -> Unit = {}) {
        compose.setContent {
            OpenCodeTheme(darkTheme = true) {
                LocalRuntimeCard(control, onManage, true, status,
                    false, false, false, onStart, {}, {}, {}, {})
            }
        }
    }

    @Test fun unknownStateShowsOneRecoveryEntryWithoutRawDiagnosticsOrDeadStart() {
        var management = 0
        show(LocalRuntimeControlState(), LocalRuntimeStatus.Error, onManage = { management++ })
        compose.onNodeWithText(label(R.string.local_runtime_check_failed_short)).assertIsDisplayed()
        compose.onNodeWithText("verbose diagnostic").assertDoesNotExist()
        compose.onNodeWithText("private diagnostic command").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.home_local_start)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.local_runtime_check)).performClick()
        compose.runOnIdle { assertEquals(1, management) }
    }

    @Test fun presentTermuxDuringRuntimeProbeNeverOffersReinstallation() {
        show(LocalRuntimeControlState(checking = true), LocalRuntimeStatus.Unavailable)
        compose.onNodeWithText(label(R.string.home_local_install_termux)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.local_runtime_checking_short)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.home_local_start)).assertDoesNotExist()
    }

    @Test fun recognizedLegacyInstallationOffersStartAndManagement() {
        var starts = 0
        show(LocalRuntimeControlState(installed = LocalRuntimeInstallation("1.19.3", LocalServerChannel.V1, "legacy"), processState = "stopped"),
            LocalRuntimeStatus.Stopped, onStart = { starts++ })
        compose.onNodeWithText(label(R.string.home_local_start)).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, starts) }
        compose.onNodeWithContentDescription(label(R.string.home_local_launch_options)).assertIsDisplayed()
    }

    @Test fun legacyWithoutNewControllerOffersStartAndOptionalSettings() {
        var upgrades = 0
        show(LocalRuntimeControlState(installed = LocalRuntimeInstallation("1.19.3", LocalServerChannel.V1,
            "legacy", controllerReady = false, legacyLauncher = true), legacyOffline = true),
            LocalRuntimeStatus.Stopped, onManage = { upgrades++ })
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithText(context.getString(R.string.local_runtime_version_summary, "1.19.3", "V1")).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.home_local_install_termux)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.home_local_setup)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.home_local_start)).assertIsEnabled()
        compose.onNodeWithText(label(R.string.local_runtime_legacy_upgrade_hint)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.home_local_launch_options)).assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, upgrades) }
    }

    @Test fun failedProcessCheckDoesNotHideStopOrPretendTheServerIsRunning() {
        val state = LocalRuntimeControlState(installed = LocalRuntimeInstallation("1.18.4", LocalServerChannel.V1,
            "legacy", controllerReady = false, legacyLauncher = true), processState = "unavailable")
        show(state, LocalRuntimeStatus.Error)
        compose.onNodeWithText(label(R.string.home_local_start)).assertIsEnabled()
        compose.onNodeWithText(label(R.string.home_local_stop)).assertIsEnabled()
        compose.onNodeWithText(label(R.string.home_local_open_sessions)).assertDoesNotExist()
    }

    @Test fun externallyStartedServerOffersStopForProcessVerification() {
        show(LocalRuntimeControlState(runningVersion = "1.19.3", ownedRunning = false), LocalRuntimeStatus.Running)
        compose.onNodeWithText(label(R.string.home_local_stop)).assertIsEnabled()
        compose.onNodeWithContentDescription(label(R.string.home_local_launch_options)).assertIsDisplayed()
    }

    @Test fun localSettingsMenuRequiresTheProfileToBeReady() {
        val ready = mutableStateOf(false)
        var opens = 0
        compose.setContent {
            OpenCodeTheme {
                LocalRuntimeCard(
                    LocalRuntimeControlState(), {}, true, LocalRuntimeStatus.Running,
                    false, false, ready.value, {}, {}, {}, { opens++ }, {},
                )
            }
        }
        compose.onNodeWithTag(LOCAL_RUNTIME_OVERFLOW_TAG).performClick()
        val settings = compose.onNode(hasText(label(R.string.server_settings_title)) and hasAnyAncestor(isPopup()))
        settings.assertDoesNotExist()
        compose.runOnIdle { ready.value = true }
        settings.assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, opens) }
    }

    @Test fun explicitRecheckKeepsKnownVersionAndEnabledStart() {
        show(LocalRuntimeControlState(installed = LocalRuntimeInstallation("1.18.4", LocalServerChannel.V1, "managed"),
            processState = "stopped", checking = true), LocalRuntimeStatus.Stopped)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.onNodeWithText(context.getString(R.string.local_runtime_version_summary, "1.18.4", "V1")).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.local_runtime_checking_short)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.home_local_start)).assertIsEnabled()
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo)).assertCountEquals(0)
    }

    @Test fun explicitRecheckDoesNotDisableKnownOwnedStop() {
        show(LocalRuntimeControlState(installed = LocalRuntimeInstallation("1.18.4", LocalServerChannel.V1),
            runningVersion = "1.18.4", ownedRunning = true, checking = true), LocalRuntimeStatus.Running)
        compose.onNodeWithText(label(R.string.home_local_stop)).assertIsEnabled()
    }

    @Test fun optionalLegacyControlsRequireConfirmationBeforeAnyCommand() {
        org.junit.Assume.assumeTrue(dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME)
        var commands = 0
        val state = LocalRuntimeControlState(installed = LocalRuntimeInstallation("1.18.4", LocalServerChannel.V1,
            "legacy", controllerReady = false, legacyLauncher = true), legacyOffline = true)
        compose.setContent {
            OpenCodeTheme(darkTheme = true) {
                LocalRuntimeDialog(state = state, message = null, onSelect = {}, onCheck = {},
                    onRun = { action, expected, target ->
                        assertEquals(LocalRuntimeMaintenance.REFRESH_CONTROL, action)
                        assertEquals(state, expected)
                        assertEquals(LocalServerChannel.V1, target)
                        commands++
                    }, onCopy = {}, onOpenTermux = {}, onCancelWait = {}, onDismiss = {})
            }
        }
        compose.onNodeWithText(label(R.string.local_runtime_diagnostics)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.local_runtime_copy_check)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.local_runtime_optional_launch_scripts)).performScrollTo().performClick()
        compose.onNodeWithText(InstrumentationRegistry.getInstrumentation().targetContext.getString(
            R.string.local_runtime_upgrade_controls_confirm, state.selected.name)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, commands) }
        compose.onNodeWithText(label(R.string.local_runtime_confirm_update)).assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, commands) }
    }
    @Test fun updateUsesInstalledBranchAndNeverShowsNextActionSelector() {
        org.junit.Assume.assumeTrue(dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME)
        var runs = 0
        val state = LocalRuntimeControlState(selected = LocalServerChannel.V2,
            installed = LocalRuntimeInstallation("1.18.4", LocalServerChannel.V1, "legacy",
                controllerReady = false, legacyLauncher = true), processState = "stopped")
        compose.setContent { OpenCodeTheme(darkTheme = true) {
            LocalRuntimeDialog(state, null, onSelect = { error("Update cannot change a branch preference") },
                onCheck = {}, onRun = { action, snapshot, target ->
                    assertEquals(LocalRuntimeMaintenance.UPDATE, action)
                    assertEquals(state, snapshot)
                    assertEquals(LocalServerChannel.V1, target)
                    runs++
                }, onCopy = {}, onOpenTermux = {}, onCancelWait = {}, onDismiss = {},
                action = LocalRuntimeMaintenance.UPDATE)
        } }
        compose.onNodeWithText(label(R.string.local_runtime_choose_branch)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.local_runtime_maintenance_needs_controls)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.local_runtime_optional_launch_scripts)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.close)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.cancel)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, runs) }
        compose.onNodeWithText(label(R.string.local_runtime_confirm_update)).performClick()
        compose.runOnIdle { assertEquals(1, runs) }
    }

    @Test fun legacyV2UpgradeRequiresExplicitOneWayConfirmationWithoutInstallingControls() {
        org.junit.Assume.assumeTrue(dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME)
        var runs = 0
        val state = LocalRuntimeControlState(installed = LocalRuntimeInstallation("1.18.4", LocalServerChannel.V1,
            "legacy", controllerReady = false), processState = "stopped")
        compose.setContent { OpenCodeTheme(darkTheme = true) {
            LocalRuntimeDialog(state, null, onSelect = { error("Selecting a target must not change saved preferences") },
                onCheck = {}, onRun = { action, snapshot, target ->
                    assertEquals(LocalRuntimeMaintenance.UPGRADE_V2, action)
                    assertEquals(state, snapshot)
                    assertEquals(LocalServerChannel.V2, target)
                    runs++
                }, onCopy = {}, onOpenTermux = {}, onCancelWait = {}, onDismiss = {},
                action = LocalRuntimeMaintenance.UPGRADE_V2)
        } }
        compose.onNodeWithText(label(R.string.local_runtime_choose_branch)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.local_runtime_upgrade_one_way)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.local_runtime_upgrade_warning)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.local_runtime_maintenance_needs_controls)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.local_runtime_optional_launch_scripts)).assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, runs) }
        compose.onNodeWithText(label(R.string.local_runtime_confirm_switch)).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, runs) }
    }

    @Test fun closingMaintenanceAndCancellingAnInFlightWaitAreSeparateActions() {
        org.junit.Assume.assumeTrue(dev.minios.ocremote.distribution.DistributionPolicy.LOCAL_RUNTIME)
        val canCancelWait = mutableStateOf(false)
        var waitCancellations = 0
        var dismissals = 0
        compose.setContent {
            OpenCodeTheme(darkTheme = true) {
                LocalRuntimeDialog(
                    state = LocalRuntimeControlState(checking = true), message = null,
                    canCancelWait = canCancelWait.value, onSelect = {}, onCheck = {},
                    onRun = { _, _, _ -> error("Wait dismissal must not run maintenance") },
                    onCopy = {}, onOpenTermux = {},
                    onCancelWait = { waitCancellations++ }, onDismiss = { dismissals++ },
                )
            }
        }
        val close = compose.onNodeWithContentDescription(label(R.string.close))
        val cancelWait = compose.onNodeWithText(label(R.string.local_runtime_cancel_wait))
        cancelWait.assertDoesNotExist()
        close.assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, dismissals)
            assertEquals(0, waitCancellations)
            canCancelWait.value = true
        }
        close.assertIsDisplayed()
        cancelWait.assertIsDisplayed().performClick()
        compose.onNodeWithText(label(R.string.cancel)).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, dismissals)
            assertEquals(1, waitCancellations)
        }
    }

}
