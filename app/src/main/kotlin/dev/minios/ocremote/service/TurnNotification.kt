package dev.minios.ocremote.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.Part
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SessionStatus
import dev.minios.ocremote.domain.model.SseEvent

internal data class TurnPreview(val text: String, val expanded: String)

private val heading = Regex("^#{1,6}\\s+")
private val bullet = Regex("^[-*+]\\s+")
private val link = Regex("""!?\[([^]\n]*)]\([^)\n]*\)""")

/** Keep the conclusion, not the opening plan. Bound Markdown work even for very long answers. */
internal fun turnPreview(markdown: String): TurnPreview? {
    val lines = markdown.takeLast(8192).lineSequence().mapNotNull { raw ->
        val line = raw.trim()
        if (line.startsWith("```") || line.startsWith("~~~")) return@mapNotNull null
        line.replace(heading, "").replace(bullet, "• ").replace(link, "$1")
            .replace("**", "").replace("__", "").replace("`", "").trim().ifBlank { null }
    }.toList()
    if (lines.isEmpty()) return null
    val kept = ArrayDeque<String>()
    var room = 7
    for (line in lines.asReversed()) {
        val height = (line.length + 37) / 38
        if (height > room) {
            if (kept.isEmpty()) {
                val tail = line.takeLast(38 * room).dropWhile { it.isLowSurrogate() }
                kept.addFirst("…" + tail.substringAfter(' ').ifBlank { tail })
            }
            break
        }
        kept.addFirst(line)
        room -= height
    }
    return TurnPreview(kept.last(), kept.joinToString("\n"))
}

internal data class CompletedTurn(val identity: String, val preview: TurnPreview?)

/** One connection owns this ledger. A later run or an interruption retires delayed notifications. */
internal class TurnAlerts {
    private class Entry(var pending: Any? = null, var terminal: Boolean = false, var delivered: String? = null)
    private val sessions = LinkedHashMap<String, Entry>(32, 0.75f, true)

    @Synchronized
    fun reset(id: String) {
        sessions[id]?.apply { pending = null; terminal = false }
    }

    @Synchronized
    fun reserve(id: String, explicit: Boolean): Any? {
        val entry = sessions.getOrPut(id) { Entry() }
        if (sessions.size > 1024) sessions.remove(sessions.keys.first())
        if (!explicit && entry.terminal) return null
        entry.terminal = explicit
        return Any().also { entry.pending = it }
    }

    @Synchronized
    fun claim(id: String, token: Any, identity: String): Boolean {
        val entry = sessions[id] ?: return false
        if (entry.pending !== token || entry.delivered == identity) return false
        entry.pending = null
        entry.delivered = identity
        return true
    }
}

internal fun completedTurn(
    event: SseEvent.SessionIdle,
    session: Session?,
    status: SessionStatus?,
    messages: List<Message>,
    parts: Map<String, List<Part>>,
): CompletedTurn? {
    if (session == null || session.id != event.sessionId || session.parentId != null || session.isArchived ||
        status != SessionStatus.Idle) return null
    val success = event.outcome == "succeeded"
    if (!success && event.outcome != null) return null
    val timestamp = event.timestamp?.takeIf { it > 0 }
    if (timestamp != null && ((session.time.idle ?: 0) > timestamp || (session.time.busy ?: 0) > timestamp ||
            (session.time.idle == timestamp && session.outcome in setOf("failed", "interrupted")) ||
            (session.time.viewed ?: 0) >= timestamp)) return null
    // A queued user message, old reply, or tool's internal reasoning is not an answer.
    val assistant = (messages.lastOrNull() as? Message.Assistant)?.takeIf {
        it.sessionId == event.sessionId && it.summary != true &&
            it.time.created >= (session.time.busy ?: 0)
    }
    if (assistant?.error != null || assistant?.finish in setOf("error", "aborted", "cancelled", "interrupted")) return null
    val answer = assistant?.let {
        parts[it.id].orEmpty().filterIsInstance<Part.Text>().filter { part ->
            part.messageId == it.id && part.sessionId == event.sessionId && part.synthetic != true && part.ignored != true
        }.joinToString("\n") { part -> part.text }
    }
    val preview = answer?.let(::turnPreview)
    // V1 idle alone does not distinguish success from cancellation. V2 can finish without text.
    if (!success && preview == null) return null
    val identity = assistant?.id ?: timestamp?.let { "turn:$it" } ?: return null
    return CompletedTurn(identity, preview)
}

internal fun buildTurnNotification(
    context: Context,
    channelId: String,
    title: String,
    source: String,
    text: String,
    expanded: String,
    failed: Boolean,
    silent: Boolean,
    group: String,
    open: PendingIntent,
    reply: TurnReplyTarget? = null,
): Notification {
    val hidden = NotificationCompat.Builder(context, channelId)
        .setSmallIcon(R.drawable.ic_oc_remote_notification)
        .setContentTitle(context.getString(R.string.app_name))
        .setContentText(context.getString(if (failed) R.string.notification_session_error else R.string.notification_response_ready))
        .build()
    return NotificationCompat.Builder(context, channelId)
        .setSmallIcon(R.drawable.ic_oc_remote_notification)
        .setContentTitle(title)
        .setContentText(text)
        .setSubText(source)
        .setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
        .setContentIntent(open)
        .setAutoCancel(true)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPublicVersion(hidden)
        .setAllowSystemGeneratedContextualActions(false)
        .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
        .setGroup(group)
        .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
        .apply {
            if (reply != null) {
                extras.putString(TURN_REPLY_TOKEN, reply.token)
                addAction(turnReplyAction(context, reply))
            }
        }
        .apply { if (silent) setSilent(true) }
        .build()
}
