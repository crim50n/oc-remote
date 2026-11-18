package dev.minios.ocremote.service

import dev.minios.ocremote.data.api.PermissionRequest
import dev.minios.ocremote.domain.model.ToolRef
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class PermissionNotificationIdentityTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val request = PermissionRequest("per_shared", "ses_shared", "bash", listOf("git status"),
        mapOf("b" to JsonPrimitive(2), "a" to JsonPrimitive(1)), listOf("git *"), ToolRef("msg_1", "call_1"))
    private val record = permissionRecord().copy(requestDigest = permissionRequestDigest(json, request))

    @Test fun resolvedRequestOrAnotherSessionWithTheSameIdIsNotAnApprovalTarget() {
        assertTrue(matchesPermissionNotification(json, record, listOf(request)))
        assertFalse(matchesPermissionNotification(json, record, emptyList()))
        assertFalse(matchesPermissionNotification(json, record, listOf(request.copy(sessionId = "ses_other"))))
        assertFalse(matchesPermissionNotification(json, record, listOf(request, request.copy(sessionId = "ses_other"))))
    }

    @Test fun reusedIdWithChangedPermissionPatternsPersistentScopeOrToolIsStale() {
        val replacements = listOf(
            request.copy(permission = "external_directory"), request.copy(patterns = listOf("rm *")),
            request.copy(always = listOf("*")), request.copy(tool = ToolRef("msg_2", "call_1")),
            request.copy(metadata = mapOf("message" to JsonPrimitive("changed"))),
        )
        replacements.forEach { assertFalse(matchesPermissionNotification(json, record, listOf(it))) }
    }

    @Test fun metadataObjectOrderingDoesNotMakeTheSameRestRequestLookStale() {
        val reordered = request.copy(metadata = mapOf("a" to JsonPrimitive(1), "b" to JsonPrimitive(2)))
        assertTrue(matchesPermissionNotification(json, record, listOf(reordered)))
    }
}
