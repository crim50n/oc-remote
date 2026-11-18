package dev.minios.ocremote.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Context

private const val TASK_COMPLETE_OFFSET = 0
private const val PERMISSION_OFFSET = 1000
private const val QUESTION_OFFSET = 2000
private const val ERROR_OFFSET = 3000

internal fun eventNotificationId(serverId: String, sessionId: String, typeOffset: Int): Int =
    (serverId + sessionId).hashCode() + typeOffset

internal fun sessionEventNotificationIds(serverId: String, sessionId: String): List<Int> = listOf(
    eventNotificationId(serverId, sessionId, TASK_COMPLETE_OFFSET),
    eventNotificationId(serverId, sessionId, PERMISSION_OFFSET),
    eventNotificationId(serverId, sessionId, QUESTION_OFFSET),
    eventNotificationId(serverId, sessionId, ERROR_OFFSET),
)

internal fun shouldPostSessionNotification(
    activeSession: Pair<String, String>?,
    serverId: String,
    sessionId: String,
): Boolean = activeSession != serverId to sessionId

internal object SessionNotificationCoordinator {
    private val visibility = SessionNotificationVisibility()

    fun activate(context: Context, serverId: String, sessionId: String) = visibility.activate(serverId, sessionId) {
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        sessionEventNotificationIds(serverId, sessionId).forEach(notificationManager::cancel)
        notificationManager.activeNotifications.filter {
            it.tag?.startsWith("permission:") == true &&
                it.notification.extras.getString(PERMISSION_SERVER_EXTRA) == serverId &&
                it.notification.extras.getString(PERMISSION_SESSION_EXTRA) == sessionId
        }.forEach { notificationManager.cancel(it.tag, it.id) }

        val groupKey = "server_$serverId"
        val hasRemainingChildren = notificationManager.activeNotifications.any {
            it.notification.group == groupKey &&
                it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0
        }
        if (!hasRemainingChildren) {
            notificationManager.cancel(serverGroupSummaryNotificationId(serverId))
        }
    }

    fun deactivate(serverId: String, sessionId: String) = visibility.deactivate(serverId, sessionId)

    fun postUnlessActive(serverId: String, sessionId: String, post: () -> Unit): Boolean =
        visibility.postUnlessActive(serverId, sessionId, post)
}

internal fun serverGroupSummaryNotificationId(serverId: String): Int =
    "server_summary_$serverId".hashCode()
