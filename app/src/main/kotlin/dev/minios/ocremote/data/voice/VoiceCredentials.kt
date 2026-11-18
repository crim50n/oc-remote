package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.ServerConnection
import kotlinx.serialization.json.JsonObject
import java.io.IOException

/** Safe selection metadata. Never infer a fallback account from connectivity or key presence. */
enum class VoiceCredentialSource { SERVER_BROKER, PHONE_OPENAI_KEY }

/**
 * An ephemeral call input, NOT UI/saved state. Coding-session authentication is deliberately absent:
 * a phone-powered voice call can still execute through the independently captured coding target.
 */
sealed class VoiceCredentialRoute private constructor(val source: VoiceCredentialSource) {
    class ServerBroker(val connection: ServerConnection) : VoiceCredentialRoute(VoiceCredentialSource.SERVER_BROKER)
    class PhoneOpenAi(val key: PhoneVoiceKey) : VoiceCredentialRoute(VoiceCredentialSource.PHONE_OPENAI_KEY)

    final override fun toString() = "VoiceCredentialRoute($source, redacted)"
}

/** Only this explicit branch chooses the media credential owner. No account activation or fallback. */
class VoiceCredentialApi(
    private val broker: VoiceApi,
    private val phone: OpenAiPhoneVoiceApi,
) {
    suspend fun session(
        route: VoiceCredentialRoute,
        model: String,
        session: JsonObject,
        transport: String,
        sdp: String? = null,
        current: () -> Boolean,
    ): VoiceTicket = when (route) {
        is VoiceCredentialRoute.ServerBroker ->
            broker.session(route.connection, model, session, transport, sdp, current)
        is VoiceCredentialRoute.PhoneOpenAi -> {
            voiceMediaPlan(VoiceCredentialSource.PHONE_OPENAI_KEY, model, transport)
            phone.session(route.key, model, session, transport, sdp, current)
        }
    }
}

class PhoneVoiceKeyFailure(val reason: Reason) : IOException("Phone voice key operation failed: ${reason.name}") {
    enum class Reason { INVALID_INPUT, CLOSED, STORAGE }
}

/**
 * Not serializable, not a data class, and never exposes a UI-readable String. The owner must close it.
 * JVM/HTTP libraries necessarily make temporary immutable copies; this is not a memory-erasure guarantee.
 */
class PhoneVoiceKey private constructor(private val value: CharArray) : AutoCloseable {
    private var closed = false

    @Synchronized
    internal fun bytes(): ByteArray {
        if (closed) throw PhoneVoiceKeyFailure(PhoneVoiceKeyFailure.Reason.CLOSED)
        return ByteArray(value.size) { value[it].code.toByte() }
    }

    internal fun authorization(): String {
        val bytes = bytes()
        return try { "Bearer ${bytes.toString(Charsets.US_ASCII)}" }
        finally { bytes.fill(0) }
    }

    @Synchronized
    override fun close() {
        value.fill('\u0000')
        closed = true
    }

    override fun toString() = "PhoneVoiceKey(redacted)"

    companion object {
        internal const val MAX_BYTES = 16_384

        /** Manual paste/entry only. Does not inspect clipboard, validate remotely, save or select a route. */
        fun fromUserInput(input: CharArray): PhoneVoiceKey {
            var start = 0
            var end = input.size
            while (start < end && input[start].isWhitespace()) start++
            while (end > start && input[end - 1].isWhitespace()) end--
            if (end - start !in 1..MAX_BYTES || (start until end).any { input[it] !in '!'..'~' })
                throw PhoneVoiceKeyFailure(PhoneVoiceKeyFailure.Reason.INVALID_INPUT)
            return PhoneVoiceKey(input.copyOfRange(start, end))
        }
    }
}
