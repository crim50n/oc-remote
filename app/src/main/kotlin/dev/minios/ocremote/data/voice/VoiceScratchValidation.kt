package dev.minios.ocremote.data.voice

import dev.minios.ocremote.domain.model.SessionMetadata
import kotlinx.serialization.json.*

/**
 * SessionInfo.fromRow emits a concrete "default" variant when storage omits one.
 * Send that exact reference rather than weakening model equality on the returned session.
 */
internal fun voiceReasoningRequestModel(model: JsonObject): JsonObject {
    fun string(key: String) = (model[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    if (model.keys.any { it !in setOf("id", "providerID", "variant") } ||
        string("id").isNullOrBlank() || string("providerID").isNullOrBlank() ||
        "variant" in model && string("variant").isNullOrBlank())
        throw VoiceDelegationFailure(VoiceDelegationFailure.Reason.PROTOCOL)
    return if ("variant" in model) model else JsonObject(model + ("variant" to JsonPrimitive("default")))
}

internal enum class VoiceScratchOperation { CREATE_ACK, CREATED_READ, GENERATE_READ }

/** Closed vocabulary and equality/shape only. Never retain any response values, IDs or paths. */
internal data class VoiceScratchValidation(
    val operation: VoiceScratchOperation,
    val dataShape: VoiceJsonShape,
    val idMatch: Boolean,
    val parentShape: VoiceJsonShape,
    val parentFree: Boolean,
    val modelShape: VoiceJsonShape,
    val modelExact: Boolean,
    val modelIdMatch: Boolean,
    val providerMatch: Boolean,
    val variantShape: VoiceJsonShape,
    val variantMatch: Boolean,
    val directoryMatch: Boolean,
    val permissionsShape: VoiceJsonShape,
    val permissionsMatch: Boolean,
    val markerMatch: Boolean,
) {
    val valid: Boolean get() = dataShape == VoiceJsonShape.OBJECT && idMatch && parentFree &&
        modelExact && directoryMatch && permissionsMatch && markerMatch

    fun fields() = "scratchCheck=${operation.name} scratchDataShape=${dataShape.name}" +
        " scratchIdMatch=$idMatch scratchParentShape=${parentShape.name} scratchParentFree=$parentFree" +
        " scratchModelShape=${modelShape.name} scratchModelExact=$modelExact scratchModelIdMatch=$modelIdMatch" +
        " scratchProviderMatch=$providerMatch scratchVariantShape=${variantShape.name} scratchVariantMatch=$variantMatch" +
        " scratchDirectoryMatch=$directoryMatch scratchPermissionsShape=${permissionsShape.name}" +
        " scratchPermissionsMatch=$permissionsMatch scratchMarkerMatch=$markerMatch"
}

internal fun voiceScratchValidation(
    response: JsonObject,
    id: String,
    model: JsonObject,
    directory: String,
    permissions: JsonArray,
    operation: VoiceScratchOperation,
): VoiceScratchValidation {
    val data = response["data"] as? JsonObject
    val actualModel = data?.get("model") as? JsonObject
    val actualDirectory = (data?.get("location") as? JsonObject)?.get("directory")
    return VoiceScratchValidation(
        operation = operation,
        dataShape = voiceJsonShape(response["data"]),
        idMatch = data?.get("id") == JsonPrimitive(id),
        parentShape = voiceJsonShape(data?.get("parentID")),
        parentFree = data != null && data["parentID"] in listOf(null, JsonNull),
        modelShape = voiceJsonShape(data?.get("model")),
        modelExact = actualModel == model,
        modelIdMatch = actualModel?.get("id") == model["id"],
        providerMatch = actualModel?.get("providerID") == model["providerID"],
        variantShape = voiceJsonShape(actualModel?.get("variant")),
        variantMatch = actualModel?.get("variant") == model["variant"],
        directoryMatch = actualDirectory == JsonPrimitive(directory),
        permissionsShape = voiceJsonShape(data?.get("permissions")),
        permissionsMatch = data?.get("permissions") == permissions,
        markerMatch = SessionMetadata.fromJson(data?.get("metadata")).ocRemoteVoiceReasoning,
    )
}
