package dev.minios.ocremote.ui.screens.server

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso.pressBack
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.SavedPermission
import dev.minios.ocremote.domain.model.ServerShellOption
import dev.minios.ocremote.domain.model.ServerShellSettings
import dev.minios.ocremote.testing.RussianFixtureActivity
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ServerModalEditorTest {
    @get:Rule val compose = createAndroidComposeRule<RussianFixtureActivity>()

    @Test fun permissionEditorCancelAndSystemBackReturnToListWithoutClosingManager() {
        val permission = SavedPermission("id", "project", "read", "src/", SavedPermission.Time(1, 1))
        val state = mutableStateOf(SavedPermissionsUiState(visible = true, permissions = listOf(permission)))
        val desktop = mutableStateOf(false)
        val calls = mutableListOf<String>()
        compose.setContent {
            OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                CompositionLocalProvider(LocalSettingsDesktopLayout provides desktop.value) {
                    if (state.value.visible) SavedPermissionsDialog(
                        state = state.value,
                        connected = true,
                        connecting = false,
                        onConnect = {},
                        onClose = {
                            calls += "close"
                            state.value = state.value.copy(visible = false)
                        },
                        onProject = {},
                        onRefresh = {},
                        onEdit = {
                            if (it == null) calls += "cancel"
                            state.value = state.value.copy(editing = it, draftAction = it?.action.orEmpty(),
                                draftResource = it?.resource.orEmpty())
                        },
                        onSave = { action, resource ->
                            calls += "save:$action:$resource"
                            state.value = state.value.copy(editing = null)
                        },
                        onRemove = {},
                        onAction = { state.value = state.value.copy(draftAction = it) },
                        onResource = { state.value = state.value.copy(draftResource = it) },
                    )
                }
            }
        }

        fun edit() = compose.onNode(
            hasContentDescription(label(R.string.saved_permissions_action)) and hasClickAction(),
        ).performScrollTo().performClick()

        closeIcon().assertIsDisplayed()
        edit()
        closeIcon().assertDoesNotExist()
        dialogAction(R.string.cancel).assertIsDisplayed().performClick()
        closeIcon().assertIsDisplayed()

        compose.runOnIdle { desktop.value = true }
        edit()
        closeIcon().assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(working = true) }
        dialogAction(R.string.cancel).assertIsNotEnabled()
        dialogAction(R.string.workspace_save_file).assertIsNotEnabled()
        pressBack()
        dialogAction(R.string.cancel).assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(working = false) }
        pressBack()
        closeIcon().assertIsDisplayed()

        edit()
        dialogAction(R.string.workspace_save_file).assertIsDisplayed().performClick()
        closeIcon().performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("cancel", "cancel", "save:read:src/", "close"), calls) }
    }

    @Test fun environmentBackCancelsTheConfirmationAndRefreshStillBelongsToManager() {
        val state = mutableStateOf(ServerEnvironmentUiState(
            shells = ServerShellSettings(listOf(ServerShellOption("/bin/zsh", "Zsh", true)), null),
        ))
        val visible = mutableStateOf(true)
        val calls = mutableListOf<String>()
        compose.setContent {
            OpenCodeTheme(darkTheme = false, dynamicColor = false) {
                if (visible.value) ServerEnvironmentDialog(
                    state = state.value,
                    connected = true,
                    onClose = { calls += "close"; visible.value = false },
                    onRefresh = { calls += "refresh" },
                    onSetShell = { calls += "shell:$it" },
                    onSwitchOrganization = {},
                )
            }
        }

        val refresh = compose.onNodeWithContentDescription(label(R.string.usage_refresh))
        refresh.assertIsEnabled()
        compose.onNodeWithText("Zsh").performScrollTo().performClick()
        refresh.assertDoesNotExist()
        closeIcon().assertDoesNotExist()
        dialogAction(R.string.server_save).assertIsDisplayed()
        pressBack()
        closeIcon().assertIsDisplayed()
        refresh.assertIsEnabled().performClick()
        closeIcon().performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("refresh", "close"), calls) }
    }

    private fun label(id: Int) = compose.activity.getString(id)

    private fun closeIcon() = compose.onNode(
        hasContentDescription(label(R.string.close)) and hasClickAction() and hasAnyAncestor(isDialog()),
    )

    private fun dialogAction(id: Int) = compose.onNode(
        hasText(label(id)) and hasClickAction() and hasAnyAncestor(isDialog()),
    )
}
