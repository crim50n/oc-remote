package dev.minios.ocremote.data.api

import dev.minios.ocremote.data.repository.EventReducer
import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.ui.screens.chat.subagentRecoveryChildren
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class SubagentRecoveryApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://recovery-fixture.example", null)
    private fun row(id: String) = """{"id":"$id","parentID":"parent","time":{"created":1,"updated":1}}"""

    @Test fun childBudgetStopsActualPaginationAtRemainingFamilyCap() = runBlocking {
        val engine = FixtureEngine { request ->
            val cursor = request.url.parameters["cursor"]
            when (cursor) {
                null -> {
                    assertEquals("parent", request.url.parameters["parentID"])
                    assertEquals("5", request.url.parameters["limit"])
                    FixtureResponse("""{"data":[${row("a")},${row("b")}],"cursor":{"next":"p2"}}""")
                }
                "p2" -> {
                    assertEquals("3", request.url.parameters["limit"])
                    FixtureResponse("""{"data":[${row("c")},${row("d")}],"cursor":{"next":"p3"}}""")
                }
                "p3" -> {
                    assertEquals("1", request.url.parameters["limit"])
                    FixtureResponse("""{"data":[${row("e")}],"cursor":{"next":"must-not-request"}}""")
                }
                else -> error("Recovery exceeded its remaining child budget")
            }
        }
        fixtureClient(engine, json).use { client ->
            val result = OpenCodeV2Api(client, json).childSessions(conn, "/parent", "parent", 5)
            assertEquals(listOf("a", "b", "c", "d", "e"), result.map { it.id })
        }
        assertEquals(3, engine.requests.size)
    }

    @Test fun ignoredPageLimitAndRepeatedRowsStillCannotExceedBudgetRequestsOrResults() = runBlocking {
        val oversized = FixtureEngine {
            FixtureResponse("""{"data":[${(1..10).joinToString(",") { row("child-$it") }}],"cursor":{"next":"more"}}""")
        }
        fixtureClient(oversized, json).use { client ->
            assertEquals(3, OpenCodeV2Api(client, json).childSessions(conn, null, "parent", 3).size)
        }
        assertEquals(1, oversized.requests.size)
        var page = 0
        val duplicate = FixtureEngine {
            FixtureResponse("""{"data":[${row("same")}],"cursor":{"next":"p${++page}"}}""")
        }
        fixtureClient(duplicate, json).use { client ->
            assertEquals(1, OpenCodeV2Api(client, json).childSessions(conn, null, "parent", 3).size)
        }
        assertEquals(3, duplicate.requests.size)
    }

    @Test fun v1ChildDifferentWorkspaceUsesItsOwnDirectoryAndWorkspaceAndNotParentStatusScope() = runBlocking {
        val reducer = EventReducer()
        reducer.setSessions("A", listOf(
            Session("parent", directory = "/parent", workspaceId = "workspace-parent", time = Session.Time(1, 1)),
            Session("child", parentId = "parent", directory = "/child", workspaceId = "workspace-child", time = Session.Time(1, 1)),
        ))
        val targets = subagentRecoveryChildren("A", reducer.subagentEvidence.value.getValue("A"),
            listOf("child", "not-loaded"), false, "/parent", "workspace-parent")
        val target = targets.single()
        assertFalse(target.statusInParentScope)
        assertEquals("/child", target.directory)
        assertEquals("workspace-child", target.workspaceId)
        val engine = FixtureEngine { request ->
            assertEquals("/session/child", request.url.encodedPath)
            assertEquals("/child", request.headers["x-opencode-directory"])
            assertEquals("/child", request.url.parameters["directory"])
            assertEquals("workspace-child", request.url.parameters["workspace"])
            FixtureResponse("""{"id":"child","parentID":"parent","directory":"/child","workspaceID":"workspace-child",
                "time":{"created":1,"updated":1}}""")
        }
        fixtureClient(engine, json).use { client ->
            val child = getScopedV1Session(client, conn, target.sessionId, target.directory, target.workspaceId)
            assertEquals("workspace-child", child.workspaceId)
        }
        assertEquals(1, engine.requests.size)
    }
}
