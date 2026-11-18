package dev.minios.ocremote.service

import dev.minios.ocremote.data.api.PermissionRequest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

internal fun permissionRequestDigest(json: Json, request: PermissionRequest): String =
    permissionDigest(canonicalPermissionJson(json.parseToJsonElement(json.encodeToString(request))).toString())

internal fun matchesPermissionNotification(
    json: Json,
    record: PermissionNotificationRecord,
    pending: List<PermissionRequest>,
): Boolean {
    val matchingIds = pending.filter { it.id == record.requestId }
    return matchingIds.size == 1 && matchingIds.single().sessionId == record.sessionId &&
        permissionRequestDigest(json, matchingIds.single()) == record.requestDigest
}

private fun canonicalPermissionJson(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonicalPermissionJson(it.value) })
    is JsonArray -> JsonArray(value.map(::canonicalPermissionJson))
    else -> value
}
