package dev.minios.ocremote.service

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import dagger.hilt.android.AndroidEntryPoint
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.MessageIdGenerator
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.push.PushRegistration
import dev.minios.ocremote.data.repository.BackgroundDelivery
import dev.minios.ocremote.data.repository.PendingPromptRecord
import dev.minios.ocremote.data.repository.PendingPromptRepository
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.distribution.DistributionPolicy
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import javax.inject.Inject

internal const val TURN_REPLY_TOKEN = "ocremote.turn.reply.token"
private const val REPLY_TEXT = "ocremote.turn.reply.text"
private const val TARGET = "ocremote.turn.reply.target"

internal data class TurnReplyTarget(
    val token: String,
    val serverId: String,
    val sessionId: String,
    val directory: String?,
    val workspaceId: String?,
    val digest: String,
    val protocol: ServerProtocol,
    val pushedTurn: PushedTurnReply? = null,
)

/** Push supplies no workspace ID; a fresh V2 session must still be at this exact terminal event. */
internal data class PushedTurnReply(val revision: String, val key: String, val time: Long, val outcome: String) {
    fun matches(session: Session, now: Long): Boolean =
        revision.isNotBlank() && timelyPush(time, now) && outcome in setOf("succeeded", "failed") &&
            session.time.idle == time && session.outcome == outcome &&
            (session.time.busy ?: 0) <= time && session.time.updated <= time
}

internal fun turnReplyTarget(
    serverId: String, sessionId: String, directory: String?, workspaceId: String?,
    connection: ServerConnection, protocol: ServerProtocol,
    pushedTurn: PushedTurnReply? = null,
): TurnReplyTarget {
    val token = UUID.randomUUID().toString()
    return TurnReplyTarget(token, serverId, sessionId, directory, workspaceId,
        permissionConnectionDigest(token, connection), protocol, pushedTurn)
}

internal fun turnReplyAction(context: Context, target: TurnReplyTarget): NotificationCompat.Action {
    val intent = Intent(context, TurnReplyReceiver::class.java).apply {
        setPackage(context.packageName)
        action = "${context.packageName}.REPLY_TO_TURN"
        data = Uri.parse("ocremote-reply://turn/${target.token}")
        // Only RemoteInput should be filled in by SystemUI. Keep routing together in a preset extra.
        putExtra(TARGET, Bundle().apply {
            putString("server", target.serverId)
            putString("session", target.sessionId)
            putString("directory", target.directory)
            putString("workspace", target.workspaceId)
            putString("digest", target.digest)
            putString("protocol", target.protocol.name)
            target.pushedTurn?.let {
                putString("profileRevision", it.revision)
                putString("pushKey", it.key)
                putLong("pushTime", it.time)
                putString("pushOutcome", it.outcome)
            }
        })
    }
    val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
    val send = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_ONE_SHOT or mutable)
    val label = context.getString(R.string.notification_reply)
    return NotificationCompat.Action.Builder(android.R.drawable.ic_menu_send, label, send)
        .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
        .setAuthenticationRequired(true)
        .setAllowGeneratedReplies(false)
        .addRemoteInput(RemoteInput.Builder(REPLY_TEXT).setLabel(label).build())
        .build()
}

@AndroidEntryPoint
class TurnReplyReceiver : BroadcastReceiver() {
    @Inject lateinit var servers: ServerRepository
    @Inject lateinit var connections: ServerConnectionStateRepository
    @Inject lateinit var settings: SettingsRepository
    @Inject lateinit var api: OpenCodeApi
    @Inject lateinit var prompts: PendingPromptRepository
    @Inject internal lateinit var pushLedger: PushAlertsLedgerStore
    @Inject lateinit var registrations: PushRegistration

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "${context.packageName}.REPLY_TO_TURN") return
        val token = intent.data?.lastPathSegment ?: return
        if (intent.dataString != "ocremote-reply://turn/$token") return
        val args = intent.getBundleExtra(TARGET) ?: return
        val pushedTurn = args.getString("profileRevision")?.let {
            PushedTurnReply(it, args.getString("pushKey") ?: return, args.getLong("pushTime"), args.getString("pushOutcome") ?: return)
        }
        val target = TurnReplyTarget(
            token, args.getString("server") ?: return, args.getString("session") ?: return,
            args.getString("directory"), args.getString("workspace"), args.getString("digest") ?: return,
            ServerProtocol.entries.firstOrNull { it.name == args.getString("protocol") } ?: return,
            pushedTurn,
        )
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(REPLY_TEXT)?.toString()?.trim().orEmpty()
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val manager = context.getSystemService(NotificationManager::class.java)
                val sent = try {
                    text.length in 1..16_000 && withTimeoutOrNull(7_500) { send(context, manager, target, text) } == true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("TurnReply", "Reply unconfirmed: ${e.javaClass.simpleName}")
                    false
                }
                SessionNotificationCoordinator.postUnlessActive(target.serverId, target.sessionId) {
                    val card = manager.currentTurn(target) ?: return@postUnlessActive
                    when {
                        target.pushedTurn != null && (sent || !target.currentPushSelection(context)) ->
                            SessionNotificationCoordinator.clearPushCards(context, setOf(target.notificationTag()))
                        sent -> clearTaggedTurnNotifications(manager, setOf(target.notificationTag()), context)
                        else -> showFailure(context, manager, target, card)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    private fun TurnReplyTarget.currentPushSelection(context: Context): Boolean =
        pushedTurn?.let { !hasUserDisconnected(context, serverId) && isPushTarget(context, serverId, it.revision) } ?: true

    private suspend fun connection(context: Context, target: TurnReplyTarget): ServerConnection? {
        if (!target.currentPushSelection(context)) return null
        val server = servers.getServer(target.serverId) ?: return null
        val conn = ServerConnection.from(server.url, server.username, server.password)
        if (permissionConnectionDigest(target.token, conn) != target.digest) return null
        if (target.pushedTurn != null) {
            if (server.localConnectionRevision != target.pushedTurn.revision) return null
            // A cold receiver can restore enrollment without starting SSE or contacting the relay.
            registrations.awaitCachedRegistrations()
            if (!registrations.registered(server) || !target.currentPushSelection(context)) return null
        } else if (!connections.connectionSnapshot(server.id, conn).matchesConfiguration) return null
        DistributionPolicy.requireTransport(conn.baseUrl)
        return conn
    }

    private suspend fun replyAllowed(context: Context, target: TurnReplyTarget): Boolean {
        if (settings.confirmBeforeSend.first() || !settings.notificationsEnabled.first()) return false
        val pushed = target.pushedTurn ?: return true
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        // Android before API 31 has no authentication-required notification action; enforce it in the receiver too.
        return settings.backgroundDelivery.first() != BackgroundDelivery.PERSISTENT &&
            target.currentPushSelection(context) &&
            context.getSystemService(NotificationManager::class.java).areNotificationsEnabled() &&
            !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked &&
            SessionNotificationCoordinator.postUnlessActive(target.serverId, target.sessionId) {} &&
            pushLedger.read().stillShown(pushed.key, pushed.time)
    }

    private suspend fun send(
        context: Context,
        manager: NotificationManager,
        target: TurnReplyTarget,
        text: String,
    ): Boolean {
        if (manager.currentTurn(target) == null || !validPushSessionId(target.sessionId) || !replyAllowed(context, target)) {
            return false
        }
        val conn = connection(context, target) ?: return false
        val pushedTurn = target.pushedTurn
        if (pushedTurn != null && (target.protocol != ServerProtocol.V2 || target.directory.isNullOrBlank())) return false
        if (api.serverProtocol(conn, refresh = pushedTurn != null) != target.protocol) return false
        val session = api.getSession(conn, target.sessionId, target.directory, target.workspaceId)
        if (session.id != target.sessionId || session.parentId != null || session.isArchived ||
            session.directory.ifBlank { null } != target.directory) return false
        if (pushedTurn == null && session.workspaceId != target.workspaceId) return false
        if (pushedTurn != null && !pushedTurn.matches(session, System.currentTimeMillis())) return false
        if (!replyAllowed(context, target) || connection(context, target) != conn ||
            (pushedTurn != null && manager.currentTurn(target) == null)) return false
        val id = MessageIdGenerator.next()
        val parts = listOf(PromptPart("text", text = text))
        // The regular chat recovery path checks uncertain messages by ID after process death.
        prompts.save(PendingPromptRecord(
            messageId = id, sessionId = target.sessionId, serverId = target.serverId,
            parts = parts, directory = target.directory, createdAt = System.currentTimeMillis(), uncertain = true,
        ))
        // A pushed clear/replacement may have arrived while recording the send; do not send a retired push action.
        if (pushedTurn != null && (!replyAllowed(context, target) || connection(context, target) != conn ||
                manager.currentTurn(target) == null || !target.currentPushSelection(context))) {
            prompts.remove(target.serverId, id)
            return false
        }
        // A lost response may still mean admission. Only read back that ID; never repeat the POST.
        val accepted = try {
            withTimeoutOrNull(5_000) {
                api.promptAsync(conn, target.sessionId, id, parts, directory = target.directory, workspaceId = session.workspaceId)
                true
            } == true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("TurnReply", "Checking delivery after ${e.javaClass.simpleName}")
            false
        }
        if (!accepted) {
            val message = api.getMessage(conn, target.sessionId, id, target.directory, session.workspaceId).info
            if (message !is Message.User || message.id != id || message.sessionId != target.sessionId) return false
        }
        prompts.remove(target.serverId, id)
        return true
    }

    private fun NotificationManager.currentTurn(target: TurnReplyTarget): Notification? =
        activeNotifications.firstOrNull {
            it.id == TURN_ID && it.tag == target.notificationTag() &&
                it.notification.extras.getString(TURN_REPLY_TOKEN) == target.token &&
                // SSE cards may carry a shared deduplication marker too; their
                // one-shot reply is identified by the SSE tag and token above.
                (target.pushedTurn == null || it.notification.pushAlertMarker()?.time == target.pushedTurn.time)
        }?.notification

    private fun TurnReplyTarget.notificationTag(): String =
        pushedTurn?.let { pushAlertTag(it.key) } ?: turnTag(serverId, sessionId)

    private fun showFailure(context: Context, manager: NotificationManager, target: TurnReplyTarget, card: Notification) {
        val body = context.getString(R.string.notification_reply_unconfirmed)
        val notification = buildTurnNotification(
            context, card.channelId, card.extras.getCharSequence(Notification.EXTRA_TITLE).toString(),
            card.extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty(),
            body, body, failed = true, silent = true, group = card.group, open = card.contentIntent,
        )
        card.pushAlertMarker()?.attach(notification)
        manager.notify(target.notificationTag(), TURN_ID, notification)
    }
}
