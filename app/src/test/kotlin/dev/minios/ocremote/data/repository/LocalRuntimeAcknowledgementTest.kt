package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalServerChannel
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class LocalRuntimeAcknowledgementTest {
    private val requestId = "c01dcafe-cafe-4000-8000-0123456789ab"
    private val owner = """{"requestId":"$requestId","pid":123,"startTicks":"987654321","bootId":"12345678-1234-1234-1234-123456789abc","cmdlineSha256":"${"a".repeat(64)}","phase":"running","channel":"v1","version":"1.19.5","profile":"legacy-v1"}"""
    private fun receipt(ownerJson: String = owner) = """{"schemaVersion":1,"operation":"start","requestId":"$requestId","result":"started","channel":"v1","version":"1.19.5","profile":"legacy-v1","owner":$ownerJson}"""
    private fun status(ownerJson: String = owner, disk: String = "\"channel\":\"v1\",\"version\":\"1.19.5\",\"integrity\":\"ok\",\"source\":\"managed\"") =
        """{"schemaVersion":1,"installed":true,$disk,"running":"owned","busy":false,"owner":$ownerJson}"""

    @Test fun `start callback and live status retain identical exact owner proof`() {
        val accepted = parseLocalStartAcknowledgement(Json, receipt(), requestId, LocalServerChannel.V1)
        val snapshot = parseLocalRuntimeSnapshot(Json, status())
        assertEquals(accepted, snapshot.ownedProcess)
        assertEquals(requestId, accepted.attemptId)
        assertEquals(123L, accepted.pid)
        assertEquals("987654321", accepted.startTicks)
        assertEquals("1.19.5", accepted.version)
        assertEquals("owned", snapshot.runningState)
    }

    @Test fun `live ownership remains separate when disk metadata is unknown or mismatched`() {
        val snapshot = parseLocalRuntimeSnapshot(Json, status(disk = "\"channel\":\"v2\",\"version\":\"2.2.5\",\"integrity\":\"mismatch\",\"source\":\"unknown\""))
        assertNull(snapshot.installation.channel)
        assertEquals("1.19.5", snapshot.ownedProcess?.version)
        assertEquals(requestId, snapshot.ownedProcess?.attemptId)
    }

    @Test fun `exit zero stdout without a valid exact acceptance cannot authorize readiness`() {
        val invalid = listOf(
            "", "{}", """{"healthy":true,"version":"1.19.5"}""",
            receipt().replace("\"started\"", "\"rejected\""),
            receipt().replace("\"requestId\":\"$requestId\"", "\"requestId\":\"another-request\""),
            receipt().replace("\"operation\":\"start\"", "\"operation\":\"status\""),
            receipt("null"), receipt("{}"),
            receipt().replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""),
            receipt().replaceFirst("\"version\":\"1.19.5\"", "\"version\":\"1.19.3\""),
        )
        for (text in invalid) {
            assertTrue(runCatching { parseLocalStartAcknowledgement(Json, text, requestId, LocalServerChannel.V1) }.isFailure)
        }
        assertTrue(runCatching { parseLocalStartAcknowledgement(Json, receipt(), requestId, LocalServerChannel.V2) }.isFailure)
    }

    @Test fun `incomplete malformed exited or unowned process records cannot acknowledge startup`() {
        val invalidOwners = listOf(
            owner.replace("\"running\"", "\"exited\""), owner.replace("\"pid\":123", "\"pid\":\"123\""),
            owner.replace("\"pid\":123", "\"pid\":0"), owner.replace("\"startTicks\":\"987654321\"", "\"startTicks\":null"),
            owner.replace("\"cmdlineSha256\":\"${"a".repeat(64)}\"", "\"cmdlineSha256\":\"short\""),
            owner.replace("12345678-1234-1234-1234-123456789abc", "unknown"),
            owner.replace("\"channel\":\"v1\"", "\"channel\":\"v2\""),
            owner.replace("\"profile\":\"legacy-v1\"", "\"profile\":\"v2\""),
        )
        for (invalid in invalidOwners) {
            assertNull(parseLocalRuntimeSnapshot(Json, status(invalid)).ownedProcess)
            assertTrue(runCatching { parseLocalStartAcknowledgement(Json, receipt(invalid), requestId, LocalServerChannel.V1) }.isFailure)
        }
        assertNull(parseLocalRuntimeSnapshot(Json, status().replace("\"running\":\"owned\"", "\"running\":\"unknown\"")).ownedProcess)
    }
    @Test fun v2AcknowledgementRetainsTheExistingV1ProfileIdentity() {
        val v2Receipt = receipt().replace("\"channel\":\"v1\"", "\"channel\":\"v2\"")
            .replace("1.19.5", "2.2.5")
        val accepted = parseLocalStartAcknowledgement(Json, v2Receipt, requestId, LocalServerChannel.V2)
        val snapshot = parseLocalRuntimeSnapshot(Json, status()
            .replace("\"channel\":\"v1\"", "\"channel\":\"v2\"").replace("1.19.5", "2.2.5"))
        assertEquals("legacy-v1", accepted.profile)
        assertEquals(LocalServerChannel.V2, accepted.channel)
        assertEquals(accepted, snapshot.ownedProcess)
    }

}
