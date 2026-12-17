package dev.minios.ocremote.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.repository.BackgroundDelivery
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SessionUnreadRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.ui.navigation.pushSessionNotificationIntent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "PushAlerts"
private const val TASKS_CHANNEL = "opencode_tasks"
private const val SILENT_TASKS_CHANNEL = "opencode_tasks_silent"
private const val ATTENTION_CHANNEL = "opencode_permissions"
private const val PUSH_KEY_EXTRA = "ocremote.push.key"
private const val PUSH_TIME_EXTRA = "ocremote.push.time"
private const val PUSH_SERVER_EXTRA = "ocremote.push.server"
private const val PUSH_SESSION_EXTRA = "ocremote.push.session"

@Singleton
class PushAlerts @Inject internal constructor(
    @ApplicationContext private val context: Context,
    private val servers: ServerRepository,
    private val settings: SettingsRepository,
    private val ledger: PushAlertsLedgerStore,
    private val sharedCards: SharedAlertCards,
    private val unread: SessionUnreadRepository? = null,
) {
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    /** Called only after authenticating the decrypted payload against the indicated saved profile. */
    suspend fun handle(server: ServerConfig, message: JsonObject) {
        val parsed = PushAlertsMessage.parse(message) ?: return
        try {
            withContext(Dispatchers.IO) {
                val revision = server.localConnectionRevision?.takeIf(String::isNotBlank) ?: return@withContext
                val now = System.currentTimeMillis()
                if (!timelyPush(parsed.time, now)) return@withContext
                when (parsed) {
                    is PushAlertsMessage.Clear -> {
                        if (currentProfile(server) == null) return@withContext
                        val keys = parsed.ids.mapTo(mutableSetOf()) { pushAlertKey(server.id, revision, it) }
                        ledger.clear(keys, parsed.time, now) { sharedCards.clear(server, revision, it) }
                    }
                    is PushAlertsMessage.Show -> {
                        val alert = parsed.sharedKey(server.id, revision, message)
                        val keys = setOf(alert.key, alert.wireKey)
                        // Unread is delivery state, not Android notification permission or preference.
                        if (unread != null && parsed.sessionId != null && parsed.content is PushAlertsMessage.Content.Turn) {
                            val reply = parsed.assistantReply()
                            if (parsed.content.outcome == "failed") {
                                unread.noteV2Terminal(server, parsed.sessionId, parsed.time, parsed.content.outcome)
                            } else if (reply != null) {
                                val saved = ledger.read()
                                val retired = keys.any { key ->
                                    saved.events[key]?.let { it.clear && it.time >= parsed.time } == true
                                }
                                if (!retired) unread.recordReply(server, reply)
                            }
                        }
                        val enabled = manager.areNotificationsEnabled() && settings.notificationsEnabled.first() &&
                            settings.backgroundDelivery.first() != BackgroundDelivery.PERSISTENT
                        val silent = enabled && settings.silentNotifications.first()
                        val confirmBeforeSend = !enabled || settings.confirmBeforeSend.first()
                        val current = currentProfile(server) ?: return@withContext
                        ledger.show(alert, parsed.time, now, onClear = { sharedCards.clear(current, revision, keys) }) {
                            // Quiet/active suppression is also final for this event: a replay
                            // must not alert once the setting or visible chat changes.
                            if (!enabled) {
                                sharedCards.clear(current, revision, keys)
                                return@show
                            }
                            val marker = PushAlertMarker(alert.key, parsed.time, server.id, parsed.sessionId)
                            val post = {
                                if (parsed.content is PushAlertsMessage.Content.Turn) sharedCards.clearSseTurns(keys)
                                publish(current, parsed, marker, silent, confirmBeforeSend)
                            }
                            if (parsed.sessionId == null) SessionNotificationCoordinator.withNotificationLock(post)
                            else if (!SessionNotificationCoordinator.postUnlessActive(server.id, parsed.sessionId, post)) {
                                sharedCards.clear(current, revision, keys)
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Neither payload text nor a URL/exception message belongs in diagnostics.
            Log.w(TAG, "Push alert not delivered: ${e.javaClass.simpleName}")
        }
    }

    private suspend fun currentProfile(server: ServerConfig): ServerConfig? =
        servers.getServer(server.id)?.let { exactSavedConnectionOwner(server, listOf(it)) }

    private fun clearCard(key: String) = SessionNotificationCoordinator.clearPushCards(context, setOf(pushAlertTag(key)))

    private fun publish(
        server: ServerConfig,
        message: PushAlertsMessage.Show,
        marker: PushAlertMarker,
        silent: Boolean,
        confirmBeforeSend: Boolean,
    ) {
        ensurePushAlertChannels(context, manager)
        val sessionId = message.sessionId
        val content = message.content
        val turn = content as? PushAlertsMessage.Content.Turn
        val tag = pushAlertTag(marker.key)
        val channel = when (content) {
            is PushAlertsMessage.Content.Permission, is PushAlertsMessage.Content.Form -> ATTENTION_CHANNEL
            else -> if (silent) SILENT_TASKS_CHANNEL else TASKS_CHANNEL
        }
        if (manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) {
            clearCard(marker.key)
            return
        }

        val revision = server.localConnectionRevision ?: return
        val open = PendingIntent.getActivity(
            context, 0,
            pushSessionNotificationIntent(context, server.id, sessionId, revision),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val source = listOfNotNull(
            safeSource(server),
            message.directory?.trimEnd('/', '\\')?.substringAfterLast('/')?.substringAfterLast('\\')?.let(::pushDisplayText),
        ).distinct().joinToString(" · ")
        val app = context.getString(R.string.app_name)
        val title = message.title ?: app
        val group = turnGroup(server.id, message.directory)
        val card = if (turn != null && sessionId != null) {
            val label = context.getString(
                if (turn.outcome == "failed") R.string.notification_session_error else R.string.notification_response_ready,
            )
            val detail = turn.detail?.let(::turnPreview)
            val text = detail?.text ?: label
            val expanded = detail?.expanded?.let { if (turn.outcome == "failed") "$label\n$it" else it } ?: label
            val reply = if (!confirmBeforeSend && message.directory != null) {
                turnReplyTarget(
                    server.id, sessionId, message.directory, null,
                    ServerConnection.from(server.url, server.username, server.password),
                    ServerProtocol.V2,
                    pushedTurn = PushedTurnReply(revision, marker.key, message.time, turn.outcome),
                )
            } else null
            buildTurnNotification(context, channel, title, source, text, expanded, turn.outcome == "failed", silent, group, open, reply)
        } else {
            val (text, expanded, publicLabel) = when (content) {
                is PushAlertsMessage.Content.Permission -> Triple(
                    message.body,
                    (listOf(message.body) + content.resources).joinToString("\n").take(1500),
                    context.getString(R.string.notification_permission_required),
                )
                is PushAlertsMessage.Content.Form -> {
                    val question = content.question ?: message.body
                    Triple(question.lineSequence().last(), question, context.getString(R.string.notification_question))
                }
                else -> Triple(message.body, message.body, context.getString(R.string.notification_group_summary))
            }
            NotificationCompat.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_oc_remote_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setSubText(source)
                .setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setWhen(message.time)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setAllowSystemGeneratedContextualActions(false)
                .setPublicVersion(NotificationCompat.Builder(context, channel)
                    .setSmallIcon(R.drawable.ic_oc_remote_notification)
                    .setContentTitle(app)
                    .setContentText(publicLabel)
                    .build())
                .setSilent(silent)
                .build()
        }
        marker.attach(card)
        postTaggedTurnNotification(manager, tag, card) {
            if (turn != null && sessionId != null) {
                NotificationCompat.Builder(context, SILENT_TASKS_CHANNEL)
                    .setSmallIcon(R.drawable.ic_oc_remote_notification)
                    .setContentTitle(source)
                    .setContentText(context.getString(R.string.notification_group_summary))
                    .setGroup(group)
                    .setGroupSummary(true)
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                    .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                    .setSilent(true)
                    .build()
            } else null
        }
        SessionNotificationCoordinator.trackPushCard(tag, server.id, sessionId)
    }
}

internal data class PushAlertMarker(val key: String, val time: Long, val serverId: String, val sessionId: String?) {
    fun attach(notification: Notification) = with(notification.extras) {
        putString(PUSH_KEY_EXTRA, key)
        putLong(PUSH_TIME_EXTRA, time)
        putString(PUSH_SERVER_EXTRA, serverId)
        putString(PUSH_SESSION_EXTRA, sessionId)
    }
}

internal fun Notification.pushAlertMarker(): PushAlertMarker? {
    val key = extras?.getString(PUSH_KEY_EXTRA) ?: return null
    val server = extras.getString(PUSH_SERVER_EXTRA) ?: return null
    return PushAlertMarker(key, extras.getLong(PUSH_TIME_EXTRA), server, extras.getString(PUSH_SESSION_EXTRA))
}

internal fun pushAlertTag(key: String): String = "push:alert:$key"

private fun safeSource(server: ServerConfig): String? =
    server.name?.let(::pushDisplayText) ?: runCatching { URI(server.url).host }.getOrNull()?.let(::pushDisplayText)

/** Match the existing SSE channels, even when Firebase starts a process before the SSE service. */
internal fun ensurePushAlertChannels(context: Context, manager: NotificationManager) {
    manager.createNotificationChannels(listOf(
        NotificationChannel(TASKS_CHANNEL, context.getString(R.string.notification_channel_tasks), NotificationManager.IMPORTANCE_HIGH)
            .apply {
                description = context.getString(R.string.notification_channel_tasks_desc)
                setShowBadge(true)
                enableVibration(true)
                enableLights(true)
            },
        NotificationChannel(
            SILENT_TASKS_CHANNEL, context.getString(R.string.notification_channel_tasks_silent), NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.notification_channel_tasks_silent_desc)
            setShowBadge(true)
            enableVibration(false)
            enableLights(false)
            setSound(null, null)
        },
        NotificationChannel(
            ATTENTION_CHANNEL, context.getString(R.string.notification_channel_permissions), NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.notification_channel_permissions_desc)
            setShowBadge(true)
            enableVibration(true)
            enableLights(true)
        },
    ))
}
