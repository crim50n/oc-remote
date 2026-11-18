package dev.minios.ocremote.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.core.app.NotificationCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocol
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.PendingInteraction
import dev.minios.ocremote.domain.model.ServerConfig
import dev.minios.ocremote.domain.model.SseEvent
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "PermissionNotifications"
private const val CHANNEL = "opencode_permissions"
private const val NOTIFICATION_ID = 1 // UUID tag provides collision-free ownership, including cloned IDs.
internal const val PERMISSION_SERVER_EXTRA = "permission_server"
internal const val PERMISSION_SESSION_EXTRA = "permission_session"

@Singleton
class PermissionNotifications @Inject internal constructor(
    @ApplicationContext private val context: Context,
    private val store: PermissionNotificationStore,
    private val servers: ServerRepository,
    private val connections: ServerConnectionStateRepository,
    private val events: ServerEventStore,
    private val api: OpenCodeApi,
    private val replies: PermissionNotificationApi,
    private val json: Json,
) {
    private val processId = UUID.randomUUID().toString()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val publication = PermissionNotificationPublication(store, SessionNotificationCoordinator::postUnlessActive)
    private data class Attempt(val conn: ServerConnection, val snapshot: ServerConnectionSnapshot)
    private val attempts = ConcurrentHashMap<String, Attempt>()
    private val actions = PermissionNotificationAction(store, requestConnection = { record ->
        attempts[record.token]?.conn ?: throw StalePermissionNotificationException()
    }, validate = ::validate, pending = ::pending, reply = ::reply, onAnswered = { record ->
        val attempt = attempts[record.token]
        val reducer = events.forServer(record.serverId)
        val current = reducer.pendingInteractions.value.filterIsInstance<PendingInteraction.Permission>()
            .firstOrNull { it.id == record.requestId && it.sessionId == record.sessionId }
        if (attempt != null && connections.connectionSnapshot(record.serverId, attempt.conn) == attempt.snapshot &&
            current != null && digest(current.request) == record.requestDigest) {
            reducer.removePermission(record.sessionId, record.requestId)
        }
    }, onFinished = { attempts.remove(it) })

    @Synchronized
    internal fun post(
        server: ServerConfig,
        event: SseEvent.PermissionAsked,
        directory: String?,
        workspaceId: String?,
        body: String,
    ): Boolean {
        return try {
            val conn = connection(server)
            val protocol = ServerProtocolRegistry.knownProtocol(conn) ?: return false
            val fingerprint = digest(event)
            val existing = store.all().filter { it.serverId == server.id && it.sessionId == event.sessionId && it.requestId == event.id }
            val record = existing.firstOrNull {
                it.requestDigest == fingerprint && it.directory == directory && it.workspaceId == workspaceId &&
                    it.processId == processId && it.configurationRevision == connections.configurationRevision(server.id) &&
                    it.connectionDigest == permissionConnectionDigest(it.token, conn) && it.protocol == protocol.name &&
                    System.currentTimeMillis() - it.createdAt in 0..24 * 60 * 60 * 1000L
            } ?: run {
                existing.forEach(::retire)
                val token = UUID.randomUUID().toString()
                PermissionNotificationRecord(token, server.id, event.sessionId, event.id, directory, workspaceId,
                    protocol.name, permissionConnectionDigest(token, conn), fingerprint, processId,
                    connections.configurationRevision(server.id), System.currentTimeMillis(), event.always,
                    safeServerUrl(server.url)).also(store::put)
            }
            publication.postIfRetained(record) {
                publish(record, body, failed = false)
            }
        } catch (_: Exception) {
            // Do not log payloads, URLs, HTTP exceptions or credentials.
            Log.e(TAG, "Could not persist/post permission notification", IllegalStateException("Notification unavailable"))
            false
        }
    }

    internal fun resolved(serverId: String, sessionId: String, requestId: String? = null) {
        try {
            store.all().filter { it.serverId == serverId && it.sessionId == sessionId && (requestId == null || it.requestId == requestId) }
                .forEach(::retire)
        } catch (_: Exception) {
            Log.e(TAG, "Could not retire permission notification", IllegalStateException("Notification storage unavailable"))
        }
    }

    internal fun configurationChanged(serverId: String) {
        try { store.all().filter { it.serverId == serverId }.forEach(::retire) }
        catch (_: Exception) {
            Log.e(TAG, "Could not retire changed-server notification", IllegalStateException("Notification storage unavailable"))
        }
    }

    internal suspend fun answer(token: String, decision: PermissionNotificationDecision) {
        val result = try {
            // goAsync broadcast work stays within Android's receiver deadline; no background FGS start.
            withTimeout(7_000) { actions.answer(token, decision) }
        } catch (_: TimeoutCancellationException) {
            PermissionActionResult.RETRY
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            PermissionActionResult.RETRY
        }
        if (result == PermissionActionResult.DUPLICATE) return
        when (result) {
            PermissionActionResult.ANSWERED, PermissionActionResult.STALE -> manager.cancel("permission:$token", NOTIFICATION_ID)
            PermissionActionResult.RETRY -> {
                Log.e(TAG, "Permission response unconfirmed; explicit retry retained", IllegalStateException("Permission response unavailable"))
                try {
                    val record = store.get(token)
                    if (record != null) publication.postIfRetained(record) { publish(record, null, failed = true) }
                    else manager.cancel("permission:$token", NOTIFICATION_ID)
                } catch (_: Exception) {
                    manager.cancel("permission:$token", NOTIFICATION_ID)
                    Log.e(TAG, "Could not restore permission notification", IllegalStateException("Notification unavailable"))
                }
            }
            PermissionActionResult.DUPLICATE -> Unit
        }
    }

    internal fun confirmation(token: String): PermissionNotificationRecord? = store.get(token)

    internal fun dismiss(token: String) = manager.cancel("permission:$token", NOTIFICATION_ID)

    private suspend fun validate(record: PermissionNotificationRecord): Boolean {
        val server = servers.getServer(record.serverId) ?: return false
        val conn = connection(server)
        val snapshot = connections.connectionSnapshot(server.id, conn)
        when (permissionNotificationScope(record, conn, snapshot, processId, System.currentTimeMillis())) {
            PermissionNotificationScope.STALE -> return false
            PermissionNotificationScope.DISCONNECTED -> error("Connection unavailable")
            PermissionNotificationScope.CURRENT -> Unit
        }
        if (runCatching { dev.minios.ocremote.distribution.DistributionPolicy.requireTransport(conn.baseUrl) }.isFailure) return false
        val attempt = Attempt(conn, snapshot)
        val first = attempts.putIfAbsent(record.token, attempt)
        check(first == null || first == attempt) { "Connection changed" }
        return true
    }

    private suspend fun pending(record: PermissionNotificationRecord): Boolean {
        val server = servers.getServer(record.serverId) ?: return false
        val conn = connection(server)
        if (permissionConnectionDigest(record.token, conn) != record.connectionDigest) return false
        if (api.serverProtocol(conn).name != record.protocol) return false
        // V2 sessions can move. Never follow a moved session using a notification for its old location.
        if (record.protocol == ServerProtocol.V2.name) {
            val session = try { api.getSession(conn, record.sessionId, record.directory) }
            catch (e: OpenCodeHttpException) {
                if (e.statusCode == 404) throw StalePermissionNotificationException()
                throw e
            }
            if (session.directory?.takeIf(String::isNotBlank) != record.directory || session.workspaceId != record.workspaceId) return false
        }
        val pending = replies.pending(conn, record)
        // Reject duplicates rather than letting a request-ID-only adapter choose another session.
        return matchesPermissionNotification(json, record, pending) && locallyPending(record)
    }

    private fun locallyPending(record: PermissionNotificationRecord): Boolean {
        if (record.processId != processId) return true // Cold process uses authoritative REST, not an empty reducer.
        val reducer = events.forServer(record.serverId)
        val session = reducer.sessions.value.firstOrNull { it.id == record.sessionId }
        if (session != null && (session.directory?.takeIf(String::isNotBlank) != record.directory || session.workspaceId != record.workspaceId)) return false
        return reducer.pendingInteractions.value.filterIsInstance<PendingInteraction.Permission>().any {
            it.id == record.requestId && it.sessionId == record.sessionId && digest(it.request) == record.requestDigest
        }
    }

    private suspend fun reply(record: PermissionNotificationRecord, decision: PermissionNotificationDecision): Boolean {
        val server = servers.getServer(record.serverId) ?: throw StalePermissionNotificationException()
        val conn = connection(server)
        if (store.get(record.token) != record || !locallyPending(record) ||
            permissionConnectionDigest(record.token, conn) != record.connectionDigest) throw StalePermissionNotificationException()
        val attempt = attempts[record.token] ?: throw StalePermissionNotificationException()
        val current = connections.connectionSnapshot(server.id, conn)
        if (!current.matchesConfiguration || current.configurationRevision != attempt.snapshot.configurationRevision) {
            throw StalePermissionNotificationException()
        }
        check(attempt == Attempt(conn, current)) { "Connection changed" }
        return replies.reply(conn, record, decision)
    }

    private fun retire(record: PermissionNotificationRecord) {
        publication.retire(record) { manager.cancel(record.notificationTag, NOTIFICATION_ID) }
    }

    private fun publish(record: PermissionNotificationRecord, body: String?, failed: Boolean) {
        val localized = permissionNotificationContext(context)
        // Notification identity and extras carry only an opaque token and the selected decision.
        val builder = NotificationCompat.Builder(localized, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(localized.getString(R.string.notification_permission_required))
            .setContentText(if (failed) localized.getString(R.string.notification_permission_reply_failed) else body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (failed) localized.getString(R.string.notification_permission_reply_failed) else body))
            .setContentIntent(openSession(record))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setGroup("server_${record.serverId}")
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setVibrate(longArrayOf(0, 300, 100, 300))
            .setOnlyAlertOnce(true)
            .addExtras(Bundle().apply {
                putString(PERMISSION_SERVER_EXTRA, record.serverId)
                putString(PERMISSION_SESSION_EXTRA, record.sessionId)
            })
        // Same order and labels as PermissionCard. Always opens its confirmation, never sends once.
        listOf(
            PermissionNotificationDecision.REJECT to R.string.permission_deny,
            PermissionNotificationDecision.ONCE to R.string.permission_allow_once,
            PermissionNotificationDecision.ALWAYS to R.string.permission_allow_always,
        ).forEach { (decision, label) ->
            val intent = permissionActionIntent(context, record.token, decision)
            val pending = if (decision == PermissionNotificationDecision.ALWAYS) {
                PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            } else {
                PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            builder.addAction(R.mipmap.ic_launcher, localized.getString(label), pending)
        }
        manager.notify(record.notificationTag, NOTIFICATION_ID, builder.build())
    }

    private fun openSession(record: PermissionNotificationRecord): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            setPackage(context.packageName)
            action = OpenCodeConnectionService.ACTION_OPEN_SESSION
            data = Uri.parse(permissionActionIdentity(record.token, "open"))
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(OpenCodeConnectionService.EXTRA_SERVER_ID, record.serverId)
            putExtra(OpenCodeConnectionService.EXTRA_SERVER_URL, record.safeServerUrl)
            putExtra(OpenCodeConnectionService.EXTRA_SESSION_ID, record.sessionId)
            // MainActivity resolves the saved configuration by ID, including cold starts and web mode.
        }
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun digest(event: SseEvent.PermissionAsked): String = digest(PermissionRequest(
        event.id, event.sessionId, event.permission, event.patterns, event.metadata, event.always, event.tool,
    ))

    private fun digest(request: PermissionRequest): String = permissionRequestDigest(json, request)

    private fun connection(server: ServerConfig) = ServerConnection.from(server.url, server.username, server.password)

    private fun safeServerUrl(url: String): String {
        val source = URI(url)
        return URI(source.scheme, null, source.host, source.port, source.path, null, null).toASCIIString()
    }
}

internal fun permissionActionIntent(context: Context, token: String, decision: PermissionNotificationDecision): Intent =
    Intent(context, if (decision == PermissionNotificationDecision.ALWAYS) PermissionConfirmationActivity::class.java else PermissionActionReceiver::class.java).apply {
        setPackage(context.packageName)
        action = "${context.packageName}.PERMISSION_${decision.name}"
        data = Uri.parse(permissionActionIdentity(token, decision.wireValue))
        if (decision == PermissionNotificationDecision.ALWAYS) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        putExtra("permission_token", token)
        putExtra("permission_decision", decision.name)
    }

internal fun permissionNotificationContext(context: Context): Context {
    val language = SettingsRepository.getStoredLanguage(context)
    if (language.isEmpty()) return context
    val config = android.content.res.Configuration(context.resources.configuration)
    config.setLocale(MainActivity.parseLocale(language))
    return context.createConfigurationContext(config)
}
