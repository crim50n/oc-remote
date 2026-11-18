package dev.minios.ocremote.domain.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Retain only the app's internal-session marker, never arbitrary host metadata. */
@Serializable(with = SessionMetadataSerializer::class)
data class SessionMetadata(val ocRemoteVoiceReasoning: Boolean = false) {
    companion object {
        fun fromJson(value: JsonElement?) = SessionMetadata(
            (value as? JsonObject)?.get("ocRemoteVoiceReasoning") == JsonPrimitive(true),
        )
    }
}

internal object SessionMetadataSerializer : KSerializer<SessionMetadata> {
    override val descriptor = buildClassSerialDescriptor("SessionMetadata")

    override fun deserialize(decoder: Decoder): SessionMetadata =
        SessionMetadata.fromJson((decoder as JsonDecoder).decodeJsonElement())

    override fun serialize(encoder: Encoder, value: SessionMetadata) {
        (encoder as JsonEncoder).encodeJsonElement(JsonObject(
            mapOf("ocRemoteVoiceReasoning" to JsonPrimitive(value.ocRemoteVoiceReasoning)),
        ))
    }
}
