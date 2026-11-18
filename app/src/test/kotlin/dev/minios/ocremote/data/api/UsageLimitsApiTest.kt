package dev.minios.ocremote.data.api

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class UsageLimitsApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://limits.example", "Bearer fixture")
    private val info = """{
      "workspace":{"id":"w","name":"Team","usageURL":"https://opencode.ai/w/activity"},
      "go":{"rolling":{"percent":42.5,"limited":false,"resetsAt":1700000000000},
        "weekly":{"percent":100,"limited":true,"resetsAt":1700100000000},
        "monthly":{"percent":3,"limited":false,"resetsAt":1700200000000}},
      "budgets":[{"id":"budget","limit":150,"spent":12.5,"scope":"each","per":"model",
        "coverage":"models","models":[{"providerID":"opencode","modelID":"model","name":"Model","spent":12.5}],
        "vendors":["Vendor"],"inputPriceAtLeast":3,"picked":false,"shared":false,"resetsAt":1700200000000}]
    }"""

    @Test fun readsLocationScopedLimitsWithoutChangingMoneyUnits() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/api/experimental/usage/limits", request.url.encodedPath)
            assertEquals("/project", request.headers["x-opencode-directory"])
            FixtureResponse("""{"location":{"directory":"/project"},"data":$info}""")
        }
        fixtureClient(engine, json).use { client ->
            val result = OpenCodeV2Api(client, json).usageLimits(conn, "/project")!!
            assertEquals(42.5, result.go!!.rolling.percent, 0.0)
            assertTrue(result.go!!.weekly.limited)
            assertEquals(150.0, result.budgets.single().limit, 0.0)
            assertEquals(12.5, result.budgets.single().models.single().spent!!, 0.0)
            assertEquals("each", result.budgets.single().scope)
            assertEquals(1700000000000L, result.go!!.rolling.resetsAt)
        }
    }

    @Test fun nullMeansNotSignedInInsteadOfUnlimited() = runBlocking {
        fixtureClient(FixtureEngine { FixtureResponse("""{"data":null}""") }, json).use { client ->
            assertNull(OpenCodeV2Api(client, json).usageLimits(conn, null))
        }
    }

    @Test fun signedInWorkspaceCanHaveNoGoOrBudgets() = runBlocking {
        val body = """{"data":{"workspace":{"id":"w","usageURL":"https://opencode.ai/w"},"budgets":[]}}"""
        fixtureClient(FixtureEngine { FixtureResponse(body) }, json).use { client ->
            val result = OpenCodeV2Api(client, json).usageLimits(conn, null)!!
            assertNull(result.go)
            assertTrue(result.budgets.isEmpty())
            assertEquals("w", result.workspace.id)
        }
    }

    @Test fun invalidAllowancePercentageIsRejected() = runBlocking {
        fixtureClient(FixtureEngine { FixtureResponse("""{"data":${info.replace("42.5", "142.5")}}""") }, json).use { client ->
            try { OpenCodeV2Api(client, json).usageLimits(conn, null); fail("Invalid percentage accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun missingEndpointIsUnsupportedButServiceFailureIsAnError() = runBlocking {
        for (status in listOf(404, 405, 503)) {
            fixtureClient(FixtureEngine { FixtureResponse(status = status) }, json).use { client ->
                try { OpenCodeV2Api(client, json).usageLimits(conn, null); fail("Error ignored") }
                catch (e: UnsupportedOperationException) { assertTrue(status == 404 || status == 405) }
                catch (e: OpenCodeHttpException) { assertEquals(503, e.statusCode) }
            }
        }
    }
}
