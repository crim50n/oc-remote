package dev.minios.ocremote

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.data.repository.BackendSyncState
import dev.minios.ocremote.data.repository.BackendSyncStatus
import dev.minios.ocremote.data.repository.SyncBackend
import dev.minios.ocremote.data.repository.SyncConfig
import dev.minios.ocremote.data.repository.SyncState
import dev.minios.ocremote.data.repository.SyncStatus
import dev.minios.ocremote.ui.screens.settings.SyncStatusControls
import dev.minios.ocremote.ui.screens.settings.SyncUiOperation
import dev.minios.ocremote.ui.screens.settings.BackendStatusText
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class SyncStatusControlsTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun conflictHasOneEntryAndSyncingHasOneStatus() {
        val status = mutableStateOf(SyncStatus.CONFLICT)
        val operation = mutableStateOf(SyncUiOperation.NONE)
        val theme = mutableStateOf("light")
        val dirty = mutableStateOf(false)
        var uploads = 0
        var downloads = 0
        var synchronizations = 0
        compose.setContent {
            OpenCodeTheme(darkTheme = theme.value != "light", dynamicColor = false, amoledDark = theme.value == "amoled") {
                Surface {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        BackendStatusText(BackendSyncState(status = when (status.value) {
                            SyncStatus.CONFLICT -> BackendSyncStatus.CONFLICT
                            SyncStatus.SYNCING -> BackendSyncStatus.SYNCING
                            else -> BackendSyncStatus.IDLE
                        }))
                        SyncStatusControls(
                            state = SyncState(
                                config = SyncConfig(primaryBackend = SyncBackend.GIST),
                                status = status.value,
                                isSyncRunning = status.value == SyncStatus.SYNCING,
                            ),
                            operation = operation.value,
                            connectionChanged = dirty.value,
                            onSynchronize = { synchronizations++ },
                            onKeepLocal = { uploads++ },
                            onUseRemote = { downloads++ },
                            onDisconnect = {},
                        )
                    }
                }
            }
        }
        fun label(id: Int): String = compose.activity.getString(id)
        fun entry() = compose.onNodeWithText(label(R.string.sync_choose_version))
        val capture = InstrumentationRegistry.getArguments().getString("captureFollowupUi") == "true"
        for (mode in if (capture) listOf("light", "dark", "amoled") else listOf("light")) {
            compose.runOnIdle { theme.value = mode }
            entry().assertIsDisplayed()
            compose.onNodeWithText(label(R.string.sync_keep_local)).assertDoesNotExist()
            compose.onNodeWithText(label(R.string.sync_synchronize_changes)).assertIsDisplayed()
            if (capture) {
                File(compose.activity.cacheDir, "followup-sync-conflict-$mode.png").outputStream().use {
                    assertTrue(compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        }
        compose.onNodeWithText(label(R.string.sync_synchronize_changes)).performClick()
        entry().performClick()
        compose.onNodeWithText(label(R.string.sync_choose_version_desc)).assertIsDisplayed()
        compose.runOnIdle { dirty.value = true }
        compose.onNodeWithText(label(R.string.sync_use_remote)).assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.sync_keep_local)).assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.cancel)).performClick()
        entry().assertIsNotEnabled()
        compose.runOnIdle { dirty.value = false }
        entry().performClick()
        compose.onNodeWithText(label(R.string.sync_use_remote)).performClick()
        entry().performClick()
        compose.onNodeWithText(label(R.string.sync_keep_local)).performClick()
        compose.runOnIdle {
            assertEquals(1, uploads)
            assertEquals(1, downloads)
            assertEquals(1, synchronizations)
            status.value = SyncStatus.SYNCING
        }
        // WorkManager and a manual operation share the same status, never one per source.
        assertEquals(1, compose.onAllNodesWithText(label(R.string.sync_status_syncing), substring = true).fetchSemanticsNodes().size)
        compose.onNodeWithText(label(R.string.sync_synchronize_changes)).assertIsNotEnabled()
        compose.runOnIdle { operation.value = SyncUiOperation.SYNCING }
        assertEquals(1, compose.onAllNodesWithText(label(R.string.sync_status_syncing), substring = true).fetchSemanticsNodes().size)
        compose.runOnIdle {
            status.value = SyncStatus.IDLE
            operation.value = SyncUiOperation.NONE
        }
        compose.onNodeWithContentDescription(label(R.string.sync_merge_help)).performClick()
        compose.onNodeWithText(label(R.string.sync_direction_desc)).assertIsDisplayed()
    }
}
