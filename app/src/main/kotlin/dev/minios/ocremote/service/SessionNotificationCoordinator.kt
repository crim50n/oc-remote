package dev.minios.ocremote.service

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import dev.minios.ocremote.R
import java.util.UUID

internal const val TURN_ID = 1
private const val TURN_SUMMARY_ID = 2

internal fun turnTag(serverId: String, sessionId: String) = "turn:${serverId.length}:$serverId:$sessionId"

internal fun turnGroup(serverId: String, directory: String?): String =
    "project:" + UUID.nameUUIDFromBytes("${serverId.length}:$serverId:${directory.orEmpty()}".toByteArray())

internal fun postTurnNotification(
    manager: NotificationManager,
    serverId: String,
    sessionId: String,
    group: String,
    notification: Notification,
    summary: () -> Notification,
) = postTaggedTurnNotification(manager, turnTag(serverId, sessionId), notification, group, summary)

internal fun postTaggedTurnNotification(
    manager: NotificationManager,
    tag: String,
    notification: Notification,
    group: String? = notification.projectGroup(),
    summary: () -> Notification?,
) {
    val activeTurns = manager.activeNotifications.filter { it.id == TURN_ID && it.notification.projectGroup() != null }
    val previousGroup = activeTurns.firstOrNull { it.tag == tag }?.notification?.projectGroup()
    val others = activeTurns.filter { it.tag != tag }
    manager.notify(tag, TURN_ID, notification)
    if (group != null && others.any { it.notification.projectGroup() == group }) {
        summary()?.let { manager.notify(group, TURN_SUMMARY_ID, it) }
    }
    if (previousGroup != null && previousGroup != group && others.none { it.notification.group == previousGroup }) {
        manager.cancel(previousGroup, TURN_SUMMARY_ID)
    }
}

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

internal fun clearTurnNotification(manager: NotificationManager, serverId: String, sessionId: String) =
    clearTaggedTurnNotification(manager, turnTag(serverId, sessionId))

internal fun clearTaggedTurnNotification(manager: NotificationManager, tag: String) {
    clearTaggedTurnNotifications(manager, setOf(tag))
}

private const val FLAG_LIFETIME_EXTENDED_BY_DIRECT_REPLY = 0x00010000 // Android 15 internal notification flag.

internal fun clearTaggedTurnNotifications(manager: NotificationManager, tags: Set<String>, context: Context? = null) {
    if (tags.isEmpty()) return
    val active = manager.activeNotifications
    val retiring = active.filter { it.tag in tags && it.id == TURN_ID }.associateBy { it.tag }
    for (tag in tags) {
        val card = retiring[tag]?.notification
        if (context != null && card != null && card.flags and FLAG_LIFETIME_EXTENDED_BY_DIRECT_REPLY != 0) {
            // SystemUI can hold a directly-replied notification against app cancellation. Its replacement
            // must not carry the old action or private content, even during the short timeout.
            manager.notify(tag, TURN_ID, NotificationCompat.Builder(context, card.channelId)
                .setSmallIcon(R.drawable.ic_oc_remote_notification)
                .setContentTitle(context.getString(R.string.app_name))
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setTimeoutAfter(300)
                .build())
        } else {
            manager.cancel(tag, TURN_ID)
        }
    }
    retiring.values.mapNotNull { it.notification.projectGroup() }.toSet().forEach { project ->
        if (active.none { it.tag !in tags && it.id == TURN_ID && it.notification.projectGroup() == project }) {
            manager.cancel(project, TURN_SUMMARY_ID)
        }
    }
}

private fun Notification.projectGroup(): String? = group?.takeIf { it.startsWith("project:") }

internal object SessionNotificationCoordinator {
    private val visibility = SessionNotificationVisibility()
    // Android enqueues notify() before it surfaces in activeNotifications. Remember recent tags
    // so foreground activation can cancel an alert in that small window as well.
    private val pushSessions = LinkedHashMap<String, Pair<String, String?>>()

    fun activate(context: Context, serverId: String, sessionId: String) = visibility.activate(serverId, sessionId) {
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val target = serverId to sessionId
        val tags = pushSessions.filterValues { it == target }.keys.toMutableSet()
        sessionEventNotificationIds(serverId, sessionId).forEach(notificationManager::cancel)
        notificationManager.activeNotifications.forEach {
            val marker = it.notification.pushAlertMarker()
            if (marker?.serverId == serverId && marker.sessionId == sessionId && it.tag == pushAlertTag(marker.key)) {
                tags += pushAlertTag(marker.key)
            } else if (it.tag?.startsWith("permission:") == true &&
                it.notification.extras.getString(PERMISSION_SERVER_EXTRA) == serverId &&
                it.notification.extras.getString(PERMISSION_SESSION_EXTRA) == sessionId
            ) {
                notificationManager.cancel(it.tag, it.id)
            }
        }
        pushSessions.keys.removeAll(tags)
        clearTaggedTurnNotifications(notificationManager, tags + turnTag(serverId, sessionId), context)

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

    /** Share the publication monitor for clears that carry opaque IDs, not routing information. */
    fun withNotificationLock(action: () -> Unit) = synchronized(visibility, action)

    fun trackPushCard(tag: String, serverId: String, sessionId: String?) = withNotificationLock {
        pushSessions.remove(tag)
        pushSessions[tag] = serverId to sessionId
        // Android caps a package's active notifications at 50; this only bridges its enqueue window.
        if (pushSessions.size > 64) pushSessions.remove(pushSessions.keys.first())
    }

    fun clearPushCards(context: Context, tags: Set<String>) = withNotificationLock {
        pushSessions.keys.removeAll(tags)
        clearTaggedTurnNotifications(context.getSystemService(NotificationManager::class.java), tags, context)
    }

    /** Retire only this server's pushed cards, including queued and sessionless notifications. */
    fun clearServerPushCards(context: Context, serverId: String) = withNotificationLock {
        val manager = context.getSystemService(NotificationManager::class.java)
        val tags = pushSessions.filterValues { it.first == serverId }.keys.toMutableSet()
        manager.activeNotifications.forEach { shown ->
            val marker = shown.notification.pushAlertMarker()
            if (shown.id == TURN_ID && marker?.serverId == serverId && shown.tag == pushAlertTag(marker.key)) {
                tags += pushAlertTag(marker.key)
                // Prevent a retained SystemUI action from becoming usable after a quick re-enrollment.
                shown.notification.contentIntent?.cancel()
                shown.notification.actions.orEmpty().forEach { it.actionIntent?.cancel() }
            }
        }
        pushSessions.keys.removeAll(tags)
        clearTaggedTurnNotifications(manager, tags, context)
    }
}

internal fun serverGroupSummaryNotificationId(serverId: String): Int =
    "server_summary_$serverId".hashCode()
