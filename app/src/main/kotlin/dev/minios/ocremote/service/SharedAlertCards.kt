package dev.minios.ocremote.service

import android.app.NotificationManager
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

internal fun PushAlertsMessage.Show.sharedKey(serverId: String, revision: String, payload: JsonObject): SharedAlertKey {
    val data = payload["data"] as? JsonObject
    val requestField = when (content) {
        is PushAlertsMessage.Content.Permission -> "requestID"
        is PushAlertsMessage.Content.Form -> "formID"
        else -> null
    }
    val request = requestField?.let { field ->
        (data?.get(field) as? JsonPrimitive)?.takeIf {
            it.isString && it.content.isNotBlank() && it.content.length <= 2600 && it.content.none(Char::isISOControl)
        }?.content
    }
    val identity = when (content) {
        is PushAlertsMessage.Content.Turn -> sessionId
        is PushAlertsMessage.Content.Permission, is PushAlertsMessage.Content.Form -> request
        else -> null
    } ?: id
    return SharedAlertKey(pushAlertKey(serverId, revision, identity), pushAlertKey(serverId, revision, id), requestField != null)
}

/**
 * Maps the shared ledger to Android's existing SSE destinations without changing inline reply
 * identities. Every method runs with the session publication lock, including queued notify/cancel.
 */
@Singleton
internal class SharedAlertCards @Inject constructor(
    @ApplicationContext private val context: Context,
    private val permissions: PermissionNotificationStore,
) {
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val queuedSseTurns = LinkedHashMap<String, PushAlertMarker?>()

    fun trackSseTurn(tag: String, marker: PushAlertMarker?) {
        queuedSseTurns.remove(tag)
        // A newly queued non-shared card may not have replaced its old shared card in
        // activeNotifications yet; its null marker must still protect that native address.
        queuedSseTurns[tag] = marker
        if (queuedSseTurns.size > 64) queuedSseTurns.remove(queuedSseTurns.keys.first())
    }

    fun clearSseTurns(keys: Set<String>) {
        if (keys.isEmpty()) return
        val tags = queuedSseTurns.filterValues { it != null && it.key in keys }.keys.toMutableSet()
        manager.activeNotifications.forEach { card ->
            val tag = card.tag ?: return@forEach
            val marker = card.notification.pushAlertMarker() ?: return@forEach
            if (tag.startsWith("turn:") && marker.key in keys && tag !in queuedSseTurns) tags += tag
        }
        queuedSseTurns.keys.removeAll(tags)
        clearTaggedTurnNotifications(manager, tags, context)
    }

    fun clear(server: ServerConfig, revision: String, keys: Set<String>) {
        if (keys.isEmpty()) return
        SessionNotificationCoordinator.withNotificationLock {
            SessionNotificationCoordinator.clearPushCards(context, keys.mapTo(mutableSetOf(), ::pushAlertTag))
            clearSseTurns(keys)
            // Permission actions already have their own durable record and UUID notification
            // tag. Match the exact request, not the top-level chat used by Push navigation.
            try {
                synchronized(permissions) {
                    permissions.all().filter {
                        it.serverId == server.id && pushAlertKey(server.id, revision, it.requestId) in keys
                    }.forEach {
                        permissions.remove(it.token)
                        manager.cancel(it.notificationTag, TURN_ID)
                    }
                }
            } catch (e: Exception) {
                Log.w("SharedAlertCards", "Unable to retire permission card: ${e.javaClass.simpleName}")
            }
        }
    }
}
