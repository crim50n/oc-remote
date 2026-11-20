package dev.minios.ocremote.data.voice

import dev.minios.ocremote.BuildConfig
import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.repository.DiagnosticLogRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Base64
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

internal const val VOICE_SCREENSHOT_MAX_BYTES = 2 * 1024 * 1024
internal const val VOICE_SCREENSHOT_MAX_SIDE = 1440

/** Pixels stay in memory until the user approves this exact masked preview. */
internal class VoiceScreenshotImage(val png: ByteArray, val width: Int, val height: Int) : AutoCloseable {
    init {
        require(width in 1..VOICE_SCREENSHOT_MAX_SIDE && height in 1..VOICE_SCREENSHOT_MAX_SIDE)
        require(png.size in 8..VOICE_SCREENSHOT_MAX_BYTES)
        require(png.take(8) == listOf(137, 80, 78, 71, 13, 10, 26, 10).map(Int::toByte))
    }
    override fun close() { png.fill(0) }
    override fun toString() = "VoiceScreenshotImage(redacted)"
}

internal sealed interface VoiceScreenshotResult {
    class Ready(
        val part: PromptPart,
        val width: Int,
        val height: Int,
        val summary: String,
    ) : VoiceScreenshotResult {
        override fun toString() = "VoiceScreenshotResult.Ready(redacted)"
    }
    data class Failed(val reason: String) : VoiceScreenshotResult
}

internal enum class VoiceScreenshotPhase { CONSENT, CAPTURING, PREVIEW }

internal data class VoiceScreenshotRequest(
    val id: String,
    val serverId: String,
    val sessionId: String,
    val destinationLabel: String,
    val feedback: String,
    val phase: VoiceScreenshotPhase = VoiceScreenshotPhase.CONSENT,
    val image: VoiceScreenshotImage? = null,
) {
    override fun toString() = "VoiceScreenshotRequest(phase=$phase)"
}

/** Activity-owned consent state. Neither the model nor a background component can accept a preview. */
internal class VoiceScreenshotRequests(
    private val location: () -> VoiceAppLocation,
    private val timeoutMs: Long = 90_000,
) {
    private sealed interface Decision {
        data object Attach : Decision
        data class Reject(val reason: String) : Decision
    }
    private class Record(
        val request: VoiceScreenshotRequest,
        val source: VoiceAppLocation,
        val uiOwner: String,
        val current: () -> Boolean,
        val decision: CompletableDeferred<Decision> = CompletableDeferred(),
    )
    private val lock = Any()
    private val _pending = MutableStateFlow<VoiceScreenshotRequest?>(null)
    val pending = _pending.asStateFlow()
    private val _available = MutableStateFlow(false)
    val available = _available.asStateFlow()
    private var active: Record? = null
    private var uiOwner: String? = null
    private var foreground = false
    private var developerEnabled = false

    fun attachUi(owner: String, isForeground: Boolean) = synchronized(lock) {
        if (uiOwner != owner) active?.decision?.complete(Decision.Reject("screen_changed"))
        uiOwner = owner
        foreground = isForeground
        updateAvailability()
    }

    fun foreground(owner: String, value: Boolean) = synchronized(lock) {
        if (uiOwner != owner) return@synchronized
        foreground = value
        if (!value) active?.decision?.complete(Decision.Reject("not_foreground"))
        updateAvailability()
    }

    fun developerEnabled(owner: String, value: Boolean) = synchronized(lock) {
        if (uiOwner != owner) return@synchronized
        developerEnabled = value
        if (!value) active?.decision?.complete(Decision.Reject("developer_mode_required"))
        updateAvailability()
    }

    fun detachUi(owner: String) = synchronized(lock) {
        if (uiOwner != owner) return@synchronized
        foreground = false
        developerEnabled = false
        uiOwner = null
        active?.decision?.complete(Decision.Reject("not_foreground"))
        updateAvailability()
    }

    private fun updateAvailability() { _available.value = developerEnabled && foreground && uiOwner != null }

    suspend fun request(serverId: String, sessionId: String, destinationLabel: String, feedback: String,
        current: () -> Boolean): VoiceScreenshotResult {
        if (listOf(serverId, sessionId).any { it.isBlank() || it.length > 256 || it.any(Char::isISOControl) } ||
            feedback.isBlank() || feedback.length > VoiceDelegationProtocol.MAX_TEXT)
            return VoiceScreenshotResult.Failed("invalid_arguments")
        val record = synchronized(lock) {
            if (!current()) return VoiceScreenshotResult.Failed("call_closed")
            if (!developerEnabled) return VoiceScreenshotResult.Failed("developer_mode_required")
            val owner = uiOwner
            if (!foreground || owner == null) return VoiceScreenshotResult.Failed("not_foreground")
            if (active != null) return VoiceScreenshotResult.Failed("capture_busy")
            val source = location()
            if (!supported(source)) return VoiceScreenshotResult.Failed("screen_not_supported")
            Record(VoiceScreenshotRequest(UUID.randomUUID().toString(), serverId, sessionId,
                destinationLabel.take(240), feedback), source, owner, current).also {
                active = it
                _pending.value = it.request
            }
        }
        return try {
            when (val decision = withTimeoutOrNull(timeoutMs) { record.decision.await() }) {
                null -> VoiceScreenshotResult.Failed("confirmation_timeout")
                is Decision.Reject -> VoiceScreenshotResult.Failed(decision.reason)
                Decision.Attach -> {
                    val image = synchronized(lock) {
                        if (!valid(record)) return VoiceScreenshotResult.Failed("screen_changed")
                        _pending.value?.takeIf { it.id == record.request.id && it.phase == VoiceScreenshotPhase.PREVIEW }?.image
                    } ?: return VoiceScreenshotResult.Failed("capture_failed")
                    val data = withContext(Dispatchers.Default) { Base64.getEncoder().encodeToString(image.png) }
                    if (!synchronized(lock) { valid(record) }) return VoiceScreenshotResult.Failed("screen_changed")
                    VoiceScreenshotResult.Ready(PromptPart(
                        type = "file", mime = "image/png",
                        url = "data:image/png;base64,$data",
                        filename = "oc-remote-screenshot.png",
                    ), image.width, image.height,
                        "OC Remote chat screen, ${image.width} x ${image.height}; editable and protected UI regions masked.")
                }
            }
        } finally {
            synchronized(lock) {
                if (active === record) {
                    _pending.value?.image?.close()
                    _pending.value = null
                    active = null
                }
            }
        }
    }

    /** The visible native consent button is the sole caller of this operation. */
    fun approveCapture(id: String) = synchronized(lock) {
        val record = active?.takeIf { it.request.id == id } ?: return@synchronized
        if (!valid(record)) { record.decision.complete(Decision.Reject("screen_changed")); return@synchronized }
        if (!record.decision.isCompleted && _pending.value?.phase == VoiceScreenshotPhase.CONSENT)
            _pending.value = record.request.copy(phase = VoiceScreenshotPhase.CAPTURING)
    }

    fun captureCurrent(id: String): Boolean = synchronized(lock) {
        val record = active?.takeIf { it.request.id == id } ?: return@synchronized false
        !record.decision.isCompleted && valid(record) && _pending.value?.phase == VoiceScreenshotPhase.CAPTURING
    }

    fun present(id: String, image: VoiceScreenshotImage) = synchronized(lock) {
        val record = active?.takeIf { it.request.id == id }
        if (record == null || record.decision.isCompleted || !valid(record) ||
            _pending.value?.phase != VoiceScreenshotPhase.CAPTURING) {
            image.close()
            record?.decision?.complete(Decision.Reject("screen_changed"))
            return@synchronized
        }
        _pending.value = record.request.copy(phase = VoiceScreenshotPhase.PREVIEW, image = image)
    }

    /** Confirmation refers to the immutable target and exact image currently displayed. */
    fun approveAttachment(id: String) = synchronized(lock) {
        val record = active?.takeIf { it.request.id == id } ?: return@synchronized
        if (!valid(record)) { record.decision.complete(Decision.Reject("screen_changed")); return@synchronized }
        if (_pending.value?.phase == VoiceScreenshotPhase.PREVIEW && _pending.value?.image != null)
            record.decision.complete(Decision.Attach)
    }

    fun reject(id: String, reason: String = "user_declined") = synchronized(lock) {
        active?.takeIf { it.request.id == id }?.decision?.complete(Decision.Reject(
            reason.takeIf { it in setOf("user_declined", "capture_failed", "screen_changed", "screen_not_supported") }
                ?: "capture_failed"))
    }

    private fun valid(record: Record) = active === record && foreground && developerEnabled &&
        uiOwner == record.uiOwner && record.current() && location().let {
            supported(it) && it.revision == record.source.revision && it.visibleSession == record.source.visibleSession
        }

    private fun supported(source: VoiceAppLocation) =
        source.page == VoiceAppPage.CHAT && source.visibleSession != null
}

/** Optional developer tool; the host must additionally obtain two explicit native UI decisions. */
@Singleton
class VoiceAppScreenshotHub @Inject constructor(
    diagnostics: DiagnosticLogRepository,
    location: VoiceAppLocationHub,
) {
    internal val developerEnabled = diagnostics.logLevel.map { BuildConfig.DEBUG && it == "DEBUG" }
    internal val requests = VoiceScreenshotRequests(location = { location.state.value })
    internal val available = requests.available

    internal suspend fun capture(serverId: String, sessionId: String, destinationLabel: String, feedback: String,
        current: () -> Boolean): VoiceScreenshotResult =
        requests.request(serverId, sessionId, destinationLabel, feedback, current)
}
