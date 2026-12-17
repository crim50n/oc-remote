package dev.minios.ocremote.service

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class TurnNotificationTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    @Test fun responseShowsPrivateCollapsedAndExpandedContentAndKeepsItsOpenAction() {
        val server = UUID.randomUUID().toString()
        val open = openIntent(server, "answer")
        try {
            val card = build(open, group = turnGroup(server, "/project"))

            assertEquals(TITLE, card.text(Notification.EXTRA_TITLE))
            assertEquals(SOURCE, card.text(Notification.EXTRA_SUB_TEXT))
            assertEquals(BODY, card.text(Notification.EXTRA_TEXT))
            assertEquals(EXPANDED, card.text(Notification.EXTRA_BIG_TEXT))
            assertEquals(Notification.VISIBILITY_PRIVATE, card.visibility)
            assertTrue(card.flags and Notification.FLAG_AUTO_CANCEL != 0)
            assertEquals(open, card.contentIntent)
            if (Build.VERSION.SDK_INT >= 31) {
                assertTrue(card.contentIntent.isActivity)
                assertTrue(card.contentIntent.isImmutable)
            }
            if (Build.VERSION.SDK_INT >= 29) assertFalse(card.allowSystemGeneratedContextualActions)
            assertEquals(TASKS, card.channelId)
            assertEquals(Notification.GROUP_ALERT_CHILDREN, card.groupAlertBehavior)
            assertRedacted(context, card, R.string.notification_response_ready)
        } finally {
            open.cancel()
        }
    }

    @Test fun silentFailureKeepsItsReasonOffTheLockScreen() {
        val server = UUID.randomUUID().toString()
        val open = openIntent(server, "error")
        val french = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocale(Locale.FRENCH)
        })
        try {
            val card = build(
                open, failed = true, silent = true, group = turnGroup(server, "/project"), localized = french,
            )

            assertEquals(BODY, card.text(Notification.EXTRA_TEXT))
            assertEquals(EXPANDED, card.text(Notification.EXTRA_BIG_TEXT))
            assertEquals(Notification.VISIBILITY_PRIVATE, card.visibility)
            assertEquals(SILENT_TASKS, card.channelId)
            // This is a child, so GROUP_ALERT_SUMMARY suppresses its own alert.
            assertEquals(0, card.flags and Notification.FLAG_GROUP_SUMMARY)
            assertEquals(Notification.GROUP_ALERT_SUMMARY, card.groupAlertBehavior)
            assertRedacted(french, card, R.string.notification_session_error)
        } finally {
            open.cancel()
        }
    }

    @Test fun openingASessionClearsOnlyItsTurnAndEventuallyItsEmptyGroup() {
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName, Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        withConnectionService {
            val silent = checkNotNull(manager.getNotificationChannel(SILENT_TASKS))
            val audible = checkNotNull(manager.getNotificationChannel(TASKS))
            assertEquals(NotificationManager.IMPORTANCE_LOW, silent.importance)
            assertNull(silent.sound)
            assertFalse(silent.shouldVibrate())
            assertFalse(silent.shouldShowLights())
            assertTrue(audible.importance > silent.importance)

            val a = UUID.randomUUID().toString()
            val b = UUID.randomUUID().toString()
            val groupA = turnGroup(a, "/project")
            val groupB = turnGroup(b, "/project")
            val target = openIntent(a, "shared")
            val neighbor = openIntent(a, "other")
            val clone = openIntent(b, "shared")
            assertFalse("The same session ID on another server must not share the open action", target == clone)

            fun post(
                server: String, session: String, group: String, open: PendingIntent, title: String = TITLE,
            ): Boolean = SessionNotificationCoordinator.postUnlessActive(server, session) {
                val card = build(open, silent = true, group = group, title = title)
                postTurnNotification(manager, server, session, group, card) {
                    Notification.Builder(context, SILENT_TASKS)
                        .setSmallIcon(R.drawable.ic_oc_remote_notification)
                        .setContentTitle("Test project summary")
                        .setGroup(group)
                        .setGroupSummary(true)
                        .build()
                }
            }

            fun cards(group: String) = manager.activeNotifications.filter { it.notification.group == group }
                .map { it.notification }
            fun children(group: String) = cards(group).filter { it.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
            fun hasSummary(group: String) = cards(group).any { it.flags and Notification.FLAG_GROUP_SUMMARY != 0 }

            try {
                assertTrue(post(a, "shared", groupA, target))
                await("first turn") { children(groupA).singleOrNull()?.contentIntent == target }
                assertTrue(post(a, "other", groupA, neighbor))
                assertTrue(post(b, "shared", groupB, clone))
                await("both groups' children and the shared project summary") {
                    children(groupA).map { it.contentIntent }.toSet() == setOf(target, neighbor) &&
                        children(groupB).singleOrNull()?.contentIntent == clone && hasSummary(groupA)
                }

                assertTrue(post(a, "shared", groupA, target, title = "Replacement turn"))
                await("one replacement card for the same session") {
                    val cards = children(groupA)
                    cards.size == 2 &&
                        cards.singleOrNull { it.contentIntent == target }?.text(Notification.EXTRA_TITLE) == "Replacement turn"
                }

                SessionNotificationCoordinator.activate(context, a, "shared")
                assertFalse(post(a, "shared", groupA, target))
                await("only the exact session's card cleared") {
                    children(groupA).singleOrNull()?.contentIntent == neighbor &&
                        children(groupB).singleOrNull()?.contentIntent == clone && hasSummary(groupA)
                }

                SessionNotificationCoordinator.activate(context, a, "other")
                await("the now-empty project group cleared without clearing the cloned session") {
                    cards(groupA).isEmpty() && children(groupB).singleOrNull()?.contentIntent == clone
                }
            } finally {
                SessionNotificationCoordinator.deactivate(a, "shared")
                SessionNotificationCoordinator.deactivate(a, "other")
                manager.activeNotifications.filter { it.notification.group == groupA || it.notification.group == groupB }
                    .forEach { manager.cancel(it.tag, it.id) }
                listOf(target, neighbor, clone).forEach { it.cancel() }
            }
        }
    }

    private fun build(
        open: PendingIntent,
        group: String,
        failed: Boolean = false,
        silent: Boolean = false,
        title: String = TITLE,
        localized: Context = context,
    ): Notification = buildTurnNotification(
        context = localized,
        channelId = if (silent) SILENT_TASKS else TASKS,
        title = title,
        source = SOURCE,
        text = BODY,
        expanded = EXPANDED,
        failed = failed,
        silent = silent,
        group = group,
        open = open,
    )

    private fun assertRedacted(localized: Context, notification: Notification, bodyRes: Int) {
        val redacted = checkNotNull(notification.publicVersion)
        assertEquals(localized.getString(R.string.app_name), redacted.text(Notification.EXTRA_TITLE))
        assertEquals(localized.getString(bodyRes), redacted.text(Notification.EXTRA_TEXT))
        assertNull(redacted.text(Notification.EXTRA_SUB_TEXT))
        assertNull(redacted.text(Notification.EXTRA_BIG_TEXT))
    }

    private fun openIntent(server: String, session: String): PendingIntent = PendingIntent.getActivity(
        context, 0, OpenCodeConnectionService.sessionNotificationIntent(context, server, session),
        PendingIntent.FLAG_IMMUTABLE,
    )

    private fun withConnectionService(block: () -> Unit) {
        // A bound service creates its own production channels without a foreground start command.
        val bound = CountDownLatch(1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) = bound.countDown()
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val intent = Intent(context, OpenCodeConnectionService::class.java)
        assertTrue(context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
        try {
            assertTrue("Connection service did not bind", bound.await(10, TimeUnit.SECONDS))
            block()
        } finally {
            context.unbindService(connection)
        }
    }

    private fun await(stage: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (!ready()) {
            assertTrue("Timed out waiting for $stage", SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(50)
        }
    }

    private fun Notification.text(key: String) = extras.getCharSequence(key)?.toString()

    private companion object {
        const val TASKS = "opencode_tasks"
        const val SILENT_TASKS = "opencode_tasks_silent"
        const val TITLE = "Fixture session name"
        const val SOURCE = "Fixture host · workspace"
        const val BODY = "Fixture final line"
        const val EXPANDED = "Fixture expanded detail\n$BODY"
    }
}
