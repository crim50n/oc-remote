package dev.minios.ocremote.data.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*
import javax.inject.Inject
import javax.inject.Singleton

/** Current app screen and last viewed coding session are not the identity of the voice call. */
internal enum class VoiceAppPage { HOME, CHAT, VOICE, OTHER }

internal data class VoiceViewedSession(
    val serverId: String,
    val sessionId: String,
    val directory: String,
    val title: String? = null,
) {
    init {
        require(serverId.isNotBlank() && serverId.length <= 256 && serverId.none(Char::isISOControl))
        require(sessionId.isNotBlank() && sessionId.length <= 256 && sessionId.none(Char::isISOControl))
        require(directory.length <= 4096 && directory.none(Char::isISOControl))
        require(title == null || title.length <= 1024 && title.none(Char::isISOControl))
    }
}

/** Bounded, quoted preview from the same verified OpenCode history API as the chat UI. */
internal data class VoiceViewedMessage(val role: String, val excerpt: String) {
    init {
        require(role in setOf("user", "assistant"))
        require(excerpt.length <= 384)
    }
}

internal data class VoiceAppLocation(
    val page: VoiceAppPage = VoiceAppPage.HOME,
    val visibleSession: VoiceViewedSession? = null,
    val lastViewedSession: VoiceViewedSession? = null,
    val revision: Long = 0,
    // Only call-scoped copies produced by VoiceAppReadTools carry message content.
    val recentMessagesNewestFirst: List<VoiceViewedMessage> = emptyList(),
    val recentHistoryLoaded: Boolean = false,
    val previousViewedSession: VoiceViewedSession? = null,
    val previousTail: List<VoiceViewedMessage> = emptyList(),
    val viewedStatus: String? = null,
    val viewedNeedsInput: Boolean? = null,
    val isNewSession: Boolean? = null,
    val managesSessions: Boolean = false,
    val navigationReason: String? = null,
)

/**
 * One process-wide, read-only navigation projection. Unlike a call or a coding target this may
 * change freely, including while a voice reply or a coding job is still running.
 * Only NavGraph publishes; neither model output nor external intent supplies a target here.
 */
@Singleton
class VoiceAppLocationHub @Inject constructor() {
    private val _state = MutableStateFlow(VoiceAppLocation())
    internal val state = _state.asStateFlow()

    internal fun publish(page: VoiceAppPage, visible: VoiceViewedSession? = null) {
        require((page == VoiceAppPage.CHAT) == (visible != null))
        synchronized(this) {
            val previous = _state.value
            val recent = visible ?: previous.lastViewedSession
            if (previous.page == page && previous.visibleSession == visible &&
                previous.lastViewedSession == recent) return
            _state.value = VoiceAppLocation(page, visible, recent, previous.revision + 1)
        }
    }
}


/** Read-only UI context for the reasoning model, never authority to select a coding target. */
internal fun voiceAppLocationContext(location: VoiceAppLocation): JsonObject = buildJsonObject {
    put("screen", location.page.name.lowercase())
    put("revision", location.revision)
    put("viewing", location.visibleSession != null)
    put("managesSessions", location.managesSessions)
    location.viewedStatus?.let { put("status", it) }
    location.viewedNeedsInput?.let { put("needsInput", it) }
    location.isNewSession?.let { put("isNewSession", it) }
    location.navigationReason?.let { put("navigationReason", it) }
    location.visibleSession?.let { session ->
        putJsonObject("onScreenSession") {
            put("server_id", session.serverId)
            put("session_id", session.sessionId)
            put("title", session.title?.let(::JsonPrimitive) ?: JsonNull)
        }
    }
    location.lastViewedSession?.let { session ->
        putJsonObject("lastViewedSession") {
            put("server_id", session.serverId)
            put("session_id", session.sessionId)
            put("title", session.title?.let(::JsonPrimitive) ?: JsonNull)
        }
    }
    if (location.recentHistoryLoaded) {
        // This preview is never the entire history; explicit read_session pages further back.
        put("recentHistoryIsPartial", true)
        putJsonArray("recentMessagesNewestFirst") {
            location.recentMessagesNewestFirst.take(6).forEach { message ->
                add(buildJsonObject {
                    put("role", message.role)
                    put("text", message.excerpt)
                })
            }
        }
    }
    if (location.previousViewedSession != null && location.previousTail.isNotEmpty()) {
        putJsonObject("previousTail") {
            put("server_id", location.previousViewedSession.serverId)
            put("session_id", location.previousViewedSession.sessionId)
            put("historyIsPartial", true)
            putJsonArray("messagesNewestFirst") {
                location.previousTail.take(2).forEach { message ->
                    add(buildJsonObject { put("role", message.role); put("text", message.excerpt) })
                }
            }
        }
    }
}
