package dev.minios.ocremote.service

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationManager
import android.app.UiAutomation
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.R
import dev.minios.ocremote.chat.NativeChatLoopbackServer
import dev.minios.ocremote.data.repository.ServerConnectionCommands
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class ConnectionNotificationDismissalTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val notifications get() = context.getSystemService(NotificationManager::class.java)

    @Test fun actualSwipeRestoresSameForegroundCardWithoutReconnectingOrRevivingStoppedService(): Unit = runBlocking {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        NativeChatLoopbackServer(Json, offlineTabChecks = true).use { peer ->
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var profiles: ServerRepository
                lateinit var commands: ServerConnectionCommands
                lateinit var state: ServerConnectionStateRepository
                val name = "Swipe notification fixture"
                lateinit var body: String
                scenario.onActivity {
                    profiles = it.serverRepository
                    commands = it.serverConnectionCommands
                    state = it.serverConnectionStateRepository
                    body = it.getString(R.string.notification_connected, name)
                }
                val profile = profiles.addServer(peer.url, name = name)
                try {
                    val admitted = CompletableDeferred<Boolean>()
                    commands.connectRevision(profile.id, checkNotNull(profile.localConnectionRevision)) {
                        admitted.complete(it)
                    }
                    assertTrue(withTimeout(15_000) { admitted.await() })
                    await("a live stream and its connected foreground card", 15_000) {
                        profile.id in state.connectedServerIds.value && connectionCard()?.body == body
                    }
                    val original = checkNotNull(connectionCard())
                    val swipe = swipeShadeRow(body)
                    // No SSE fixtures or app commands run between the swipe and this assertion.
                    await("a fresh post from the swipe alone", 3_000) {
                        connectionCard()?.let { it.key == original.key && it.postTime > original.postTime } == true
                    }
                    val restored = checkNotNull(connectionCard())
                    val observedAt = SystemClock.elapsedRealtime()
                    Log.i("ConnectionDismissalTest", "Restored card observed ${observedAt - swipe.startedAt} ms " +
                        "from swipe dispatch (${observedAt - swipe.finishedAt} ms after input injection returned)")
                    assertEquals(body, restored.body)
                    assertTrue(restored.notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)
                    assertEquals(Notification.GROUP_ALERT_SUMMARY, restored.notification.groupAlertBehavior)
                    val dismissal = checkNotNull(restored.notification.deleteIntent)
                    assertTrue(dismissal.isBroadcast && dismissal.isImmutable)
                    assertTrue(profile.id in state.connectedServerIds.value)
                    assertEquals(1, peer.streamOpens.get())

                    shell("cmd statusbar collapse")
                    val disconnected = CompletableDeferred<Unit>()
                    commands.disconnect(profile.id) { disconnected.complete(Unit) }
                    withTimeout(5_000) { disconnected.await() }
                    scenario.close()
                    await("the stopped connection service", 5_000) {
                        !connectionServiceRunning() && connectionCard() == null
                    }
                    // A late platform delivery may outlive both the card and the service.
                    dismissal.send()
                    instrumentation.waitForIdleSync()
                    delay(500)
                    assertNull(connectionCard())
                    assertFalse("A late dismissal must not restart the connection service", connectionServiceRunning())
                    assertEquals(1, peer.streamOpens.get())
                } finally {
                    shell("cmd statusbar collapse")
                    profiles.deleteServer(profile.id)
                }
            }
        }
    }

    private data class ShadeRow(val bounds: Rect, val bodyY: Int)
    private data class SwipeTiming(val startedAt: Long, val finishedAt: Long)

    private suspend fun swipeShadeRow(body: String): SwipeTiming {
        val automation = instrumentation.uiAutomation
        val originalInfo = automation.serviceInfo
        val flags = originalInfo.flags
        originalInfo.flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        automation.serviceInfo = originalInfo
        try {
            shell("cmd statusbar expand-notifications")
            var settledRow: ShadeRow? = null
            var stableSince = 0L
            await("the settled, dismissible connection row in the SystemUI shade", 5_000) {
                val row = automation.windows.asSequence()
                    .mapNotNull { it.root }
                    .filter { it.packageName?.toString() == "com.android.systemui" }
                    .mapNotNull { it.visibleDescendants().firstOrNull { node ->
                        node.viewIdResourceName == "com.android.systemui:id/notification_stack_scroller"
                    } }
                    // The card's RemoteViews body is visible even when the in-window
                    // findAccessibilityNodeInfosByText query does not traverse into it.
                    .mapNotNull { stack -> stack.visibleDescendants().firstOrNull { node ->
                        node.text?.toString() == body
                    } }
                    .mapNotNull { node ->
                        val bodyBounds = Rect().also(node::getBoundsInScreen)
                        generateSequence(node) { it.parent }.firstOrNull { ancestor ->
                            ancestor.viewIdResourceName == "com.android.systemui:id/expandableNotificationRow" &&
                                ancestor.actionList.any { it.id == AccessibilityNodeInfo.ACTION_DISMISS }
                        }?.let { Rect().also(it::getBoundsInScreen) }
                            ?.takeIf { !bodyBounds.isEmpty && it.contains(bodyBounds) }
                            ?.let { ShadeRow(it, bodyBounds.centerY()) }
                    }
                    .firstOrNull()
                val now = SystemClock.elapsedRealtime()
                if (row != settledRow) {
                    settledRow = row
                    stableSince = now
                }
                row != null && now - stableSince >= 300
            }
            // Start on the actual body and move nearly the full width. Shorter drags
            // may snap back. Wait for the opening animation before injecting the drag.
            val (bounds, y) = checkNotNull(settledRow)
            val inset = bounds.width() / 9
            val swipeStart = bounds.right - inset
            val swipeEnd = maxOf(1, bounds.left - inset / 2)
            Log.i("ConnectionDismissalTest", "Swiping settled SystemUI row $bounds from ($swipeStart,$y) to ($swipeEnd,$y)")
            val startedAt = SystemClock.elapsedRealtime()
            injectSwipe(automation, swipeStart, swipeEnd, y)
            return SwipeTiming(startedAt, SystemClock.elapsedRealtime())
        } finally {
            originalInfo.flags = flags
            automation.serviceInfo = originalInfo
        }
    }

    private suspend fun injectSwipe(automation: UiAutomation, start: Int, end: Int, y: Int) {
        val downTime = SystemClock.uptimeMillis()
        val properties = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        })
        val coordinates = arrayOf(MotionEvent.PointerCoords().apply { this.y = y.toFloat(); size = 1f })
        fun send(action: Int, x: Int) {
            coordinates[0].x = x.toFloat()
            coordinates[0].pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1,
                properties, coordinates, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try {
                assertTrue("SystemUI swipe motion action $action failed", automation.injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
        }

        send(MotionEvent.ACTION_DOWN, start)
        // Cross the touch slop first, then finish with a short flick. SystemUI
        // evaluates the row translation and the recent velocity at release.
        for (progress in listOf(7, 18, 38, 65, 100)) {
            delay(12)
            send(MotionEvent.ACTION_MOVE, start + (end - start) * progress / 100)
        }
        send(MotionEvent.ACTION_UP, end)
    }

    private fun AccessibilityNodeInfo.visibleDescendants(): Sequence<AccessibilityNodeInfo> = sequence {
        if (!isVisibleToUser) return@sequence
        yield(this@visibleDescendants)
        for (index in 0 until childCount) {
            getChild(index)?.let { yieldAll(it.visibleDescendants()) }
        }
    }

    private val StatusBarNotification.body: String?
        get() = notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    private fun connectionCard(): StatusBarNotification? = notifications.activeNotifications.singleOrNull {
        it.tag == null && it.notification.channelId == "opencode_connection"
    }

    @Suppress("DEPRECATION")
    private fun connectionServiceRunning(): Boolean =
        context.getSystemService(ActivityManager::class.java).getRunningServices(Int.MAX_VALUE).any {
            it.service.className == OpenCodeConnectionService::class.java.name
        }

    private suspend fun await(stage: String, timeoutMs: Long, predicate: () -> Boolean) {
        val reached = withTimeoutOrNull(timeoutMs) {
            while (!predicate()) delay(50)
            true
        }
        assertTrue("Timed out waiting for $stage", reached == true)
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
    }
}
