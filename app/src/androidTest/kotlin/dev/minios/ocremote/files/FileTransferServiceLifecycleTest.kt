package dev.minios.ocremote.files

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import dev.minios.ocremote.di.FileTransfersEntryPoint
import dev.minios.ocremote.domain.model.GlobalTransferStatus
import dev.minios.ocremote.service.FileTransferService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Real production singleton + Hilt service + Android foreground lifecycle, with no network calls. */
@RunWith(AndroidJUnit4::class)
class FileTransferServiceLifecycleTest {
    @Test fun foregroundServiceKeepsAcceptedWriteAliveAfterActivityStopsAndRetiresWhenDone() = runBlocking {
        fixture { context, manager, uri, token, scenario ->
            var id: String? = null
            scenario.onActivity { id = manager.saveImage("fgs-$token", uri, PAYLOAD, "fixture.bin", "application/octet-stream") }
            val transferId = requireNotNull(id)
            assertTrue(context.contentResolver.call(uri, "awaitOpen", token, null)!!.getBoolean("opened"))
            assertTrue("Production service must be foreground before opening the document", foregroundService(context))
            scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue(manager.transfers.value.first { it.id == transferId }.active)
            assertTrue(foregroundService(context))
            context.contentResolver.call(uri, "release", token, null)
            val completed = withTimeout(10_000) { manager.transfers.first { items ->
                items.firstOrNull { it.id == transferId }?.status == GlobalTransferStatus.COMPLETED
            } }.first { it.id == transferId }
            assertEquals(PAYLOAD.size.toLong(), completed.file.bytes)
            assertEquals(uri.toString(), completed.file.uri)
            assertArrayEquals(PAYLOAD, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
            withTimeout(10_000) { while (foregroundService(context)) delay(20) }
        }
    }

    @Test fun notificationCancelActionCancelsOnlyTheHeldTransferAndCleansItsDocument() = runBlocking {
        fixture { context, manager, uri, token, scenario ->
            val notifications = context.getSystemService(NotificationManager::class.java)
            assumeTrue("Notification action requires notifications to be enabled by the verification owner",
                notifications.areNotificationsEnabled())
            var id: String? = null
            scenario.onActivity { id = manager.saveImage("fgs-$token", uri, PAYLOAD, "fixture.bin", "application/octet-stream") }
            val transferId = requireNotNull(id)
            assertTrue(context.contentResolver.call(uri, "awaitOpen", token, null)!!.getBoolean("opened"))
            val cancel = withTimeout(10_000) {
                var action: android.app.PendingIntent? = null
                while (action == null) {
                    action = notifications.activeNotifications.firstOrNull { it.notification.channelId == "global_file_transfers" }
                        ?.notification?.actions?.firstOrNull()?.actionIntent
                    if (action == null) delay(20)
                }
                requireNotNull(action)
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            cancel.send()
            withTimeout(10_000) { manager.transfers.first { items ->
                items.firstOrNull { it.id == transferId }?.cancelRequested == true
            } }
            context.contentResolver.call(uri, "release", token, null)
            val canceled = withTimeout(10_000) { manager.transfers.first { items ->
                items.firstOrNull { it.id == transferId }?.active == false
            } }.first { it.id == transferId }
            assertEquals(GlobalTransferStatus.CANCELED, canceled.status)
            assertNull(canceled.failure)
            assertEquals(0L, context.contentResolver.call(uri, "stats", token, null)!!.getLong("bytes"))
            withTimeout(10_000) { while (foregroundService(context)) delay(20) }
        }
    }

    private suspend fun fixture(block: suspend (Context, dev.minios.ocremote.data.repository.GlobalFileTransferManager,
        Uri, String, ActivityScenario<ComponentActivity>) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = EntryPointAccessors.fromApplication(context.applicationContext, FileTransfersEntryPoint::class.java).fileTransfers()
        assumeTrue("Fixture requires an idle global transfer queue", manager.transfers.value.none { it.active })
        val token = UUID.randomUUID().toString()
        val uri = Uri.parse("content://${HeldTransferDocumentProvider.AUTHORITY}/$token")
        context.contentResolver.call(uri, "create", token, null)
        try {
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario -> block(context, manager, uri, token, scenario) }
        } finally {
            context.contentResolver.call(uri, "release", token, null)
            manager.transfers.value.filter { it.ownerId == "fgs-$token" }.forEach { manager.cancel(it.id) }
            withTimeout(10_000) { manager.transfers.first { items -> items.none { it.ownerId == "fgs-$token" && it.active } } }
            manager.transfers.value.filter { it.ownerId == "fgs-$token" }.forEach { manager.dismiss(it.id) }
            context.contentResolver.call(uri, "remove", token, null)
        }
    }

    @Suppress("DEPRECATION")
    private fun foregroundService(context: Context): Boolean = context.getSystemService(ActivityManager::class.java)
        .getRunningServices(100).any { it.service.className == FileTransferService::class.java.name && it.foreground }

    private companion object { val PAYLOAD = ByteArray(128 * 1024 + 37) { (it * 31).toByte() } }
}
