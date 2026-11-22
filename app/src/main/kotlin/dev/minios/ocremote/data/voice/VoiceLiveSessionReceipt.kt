package dev.minios.ocremote.data.voice

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Proof of one accepted HTTP create; never rendered, persisted, or used to create a replacement call. */
internal class VoiceLiveSessionReceipt private constructor(
    private val id: String,
    private val model: String,
    private val request: JsonObject,
    private val offer: String,
    private val answer: String,
) {
    fun matches(selected: String?, session: JsonObject, localOffer: String, sdp: String?): Boolean =
        selected == model && offer == localOffer && answer == sdp &&
            (session["model"] == null || session["model"] == JsonPrimitive(model)) &&
            request == voiceLiveRequestSession(model, session)

    fun matchesStarted(actual: JsonObject): Boolean {
        if (actual["id"] != JsonPrimitive(id)) return false
        if (actual["model"] != null && actual["model"] != JsonPrimitive(model)) return false
        if (actual["delegation"] != null) {
            val delegation = actual["delegation"] as? JsonObject ?: return false
            val expected = (request["delegation"] as? JsonObject)?.get("type")
            if (delegation["type"] != expected) return false
        }
        return true
    }

    override fun toString() = "VoiceLiveSessionReceipt(redacted)"

    companion object {
        /** Called only after the API validates the successful create response and negotiated SDP. */
        fun accepted(id: String, model: String, request: JsonObject, offer: String, answer: String): VoiceLiveSessionReceipt {
            require(id.matches(Regex("[a-zA-Z0-9_-]{1,256}")))
            require(supportedLivePhoneModel(model) && request["model"] == JsonPrimitive(model))
            require(request["store"] == JsonPrimitive(false) && offer.isNotBlank() && answer.isNotBlank())
            return VoiceLiveSessionReceipt(id, model, request, offer, answer)
        }
    }
}

internal fun voiceLiveRequestSession(model: String, session: JsonObject) =
    JsonObject(session + mapOf("model" to JsonPrimitive(model), "store" to JsonPrimitive(false)))
