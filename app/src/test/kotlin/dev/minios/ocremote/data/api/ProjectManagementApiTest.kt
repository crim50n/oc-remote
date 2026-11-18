package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.Project
import io.ktor.http.HttpMethod
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ProjectManagementApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val connection = ServerConnection("https://project.example", "Bearer fixture")

    @Test fun locationResolvesRequestedDirectoryToIdentityRatherThanCanonical() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("/api/location", request.url.encodedPath)
            assertEquals("Bearer fixture", request.headers["Authorization"])
            assertEquals("/second", request.headers["x-opencode-directory"])
            FixtureResponse("""{"directory":"/second","project":{"id":"global","directory":"/second","canonical":"/first"}}""")
        }
        fixtureClient(engine, json).use { client ->
            assertEquals("global", OpenCodeV2Api(client, json).projectIdAt(connection, "/second"))
            assertEquals(1, engine.requests.size)
        }
    }

    @Test fun archivedIsAnInclusiveListFilterAndRetainsBoundedTimeProjection() = runBlocking {
        val engine = FixtureEngine { request ->
            assertEquals("/api/project", request.url.encodedPath)
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("Bearer fixture", request.headers["Authorization"])
            val active = """{"id":"active","canonical":"/active","time":{"created":1,"updated":2,"active":3}}"""
            val archived = """{"id":"archived","canonical":"C:\\old","time":{"created":1,"updated":2,"active":3,"archived":0,"ignored":{"large":"skipped"}}}"""
            FixtureResponse(if (request.url.parameters["archived"] == "true") "[$active,$archived]" else "[$active]")
        }
        fixtureClient(engine, json).use { client ->
            val api = OpenCodeV2Api(client, json)
            assertFalse(api.projects(connection).single().isArchived)
            assertNull(engine.requests.single().url.parameters["archived"])
            val projects = api.projects(connection, archived = true)
            assertEquals(listOf("active", "archived"), projects.map { it.id })
            assertTrue(projects.last().isArchived) // zero is still a present archive timestamp
            assertEquals(0L, projects.last().time?.archived)
            val projected = readV2Response(json, """[{"id":"p","time":{"archived":5,"unknown":true},"unknown":true}]""".reader(), "/api/project")
            assertFalse("unknown" in projected.jsonArray.single().jsonObject)
            assertEquals(setOf("archived"), projected.jsonArray.single().jsonObject["time"]!!.jsonObject.keys)
        }
    }

    @Test fun canonicalPatchUsesServerStringsVerbatimAndLeavesMetadataUntouched() = runBlocking {
        val project = Project(id = "p", worktree = "/before", name = "Keep",
            icon = buildJsonObject { put("override", "custom"); put("color", "blue"); put("url", "server"); put("future", 1) },
            commands = buildJsonObject { put("start", "run"); put("future", true) })
        // AbsolutePath in 2.2.5 is only a branded String, including the final two values.
        val paths = listOf("/srv/project with spaces/../checkout", "C:\\Users\\me\\checkout", "\\\\host\\share\\checkout", "D:/checkout", "relative", "")
        val engine = FixtureEngine { request ->
            val patch = request.jsonBody(json)
            assertEquals(setOf("canonical"), patch.keys)
            FixtureResponse(buildJsonObject {
                put("id", "p"); put("canonical", patch["canonical"]!!); put("name", "Keep")
                put("icon", project.icon!!); put("commands", project.commands!!)
                put("sandboxes", buildJsonArray { add("/sandbox") })
            }.toString())
        }
        fixtureClient(engine, json).use { client ->
            paths.forEach { path ->
                val patch = projectMetadataPatch(project, "Keep", "custom", "blue", "run", path)
                val updated = ProjectManagementApi(client, json).update(connection, project, patch, v2 = true)
                assertEquals(JsonPrimitive(path), engine.requests.last().jsonBody(json)["canonical"])
                assertEquals(path, updated.worktree)
                assertEquals(path, updated.directory)
                assertEquals(path, updated.path)
                assertEquals(project.icon, updated.icon)
                assertEquals(project.commands, updated.commands)
                assertEquals(listOf("/sandbox"), updated.sandboxes)
            }
        }
    }

    @Test fun unsupportedMutationsAndNonStringCanonicalAreRejectedBeforeTransport() = runBlocking {
        val engine = FixtureEngine { error("Invalid project mutations must not be sent") }
        fixtureClient(engine, json).use { client ->
            val api = ProjectManagementApi(client, json)
            for ((patch, v2) in listOf(
                buildJsonObject { put("canonical", "/new") } to false,
                buildJsonObject { put("canonical", 123) } to true,
                buildJsonObject { put("canonical", JsonNull) } to true,
                buildJsonObject { put("archived", true) } to true,
                buildJsonObject { put("time", buildJsonObject { put("archived", 1) }) } to true,
            )) {
                try { api.update(connection, Project(id = "p"), patch, v2); fail("Invalid patch accepted") }
                catch (_: IllegalArgumentException) { }
            }
            try { api.initializeGit(connection, "/project", false, "hg"); fail("V1 Mercurial accepted") }
            catch (_: IllegalArgumentException) { }
            assertTrue(engine.requests.isEmpty())
        }
    }

    @Test fun mercurialInitUsesQueryAndDoesNotFallbackAfterServerErrors() = runBlocking {
        for (status in listOf(204, 400, 501)) {
            val engine = FixtureEngine { request ->
                assertEquals("/api/vcs/init", request.url.encodedPath)
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("hg", request.url.parameters["provider"])
                assertEquals("/project", request.headers["x-opencode-directory"])
                FixtureResponse(when (status) {
                    204 -> ""
                    400 -> """{"_tag":"InvalidRequestError","field":"provider","message":"Unknown VCS provider"}"""
                    else -> """{"_tag":"VcsInitNotSupportedError","providerID":"hg","message":"VCS provider does not support initialization"}"""
                }, status)
            }
            fixtureClient(engine, json).use { client ->
                try {
                    ProjectManagementApi(client, json).initializeGit(connection, "/project", true, "hg")
                    assertEquals(204, status)
                } catch (e: OpenCodeHttpException) {
                    assertEquals(status, e.statusCode)
                    assertEquals(if (status == 400) "InvalidRequestError" else "VcsInitNotSupportedError", e.kind)
                }
                assertEquals(1, engine.requests.size)
            }
        }
    }

    @Test fun projectListRetainsEditorFieldsAcrossReload() = runBlocking {
        val response = """[{"id":"p","canonical":"/project","icon":{"url":"original","override":"custom","color":"blue","future":7},"commands":{"start":"run","future":true}}]"""
        fixtureClient(FixtureEngine { FixtureResponse(response) }, json).use { client ->
            val project = OpenCodeV2Api(client, json).projects(connection).single()
            assertEquals("custom", project.icon!!["override"]!!.jsonPrimitive.content)
            assertEquals("run", project.commands!!["start"]!!.jsonPrimitive.content)
            assertTrue(projectMetadataPatch(project, "", "custom", "blue", "run").isEmpty())
            val edited = projectMetadataPatch(project, "", "new", "blue", "run")
            assertEquals(JsonPrimitive(7), edited["icon"]!!.jsonObject["future"])
            assertFalse("commands" in edited)
        }
    }

    @Test fun deeplyNestedProjectMutationResponseIsRejected() = runBlocking {
        val response = """{"id":"p","canonical":"/project","unknown":""" + "[".repeat(200) + "0" + "]".repeat(200) + "}"
        fixtureClient(FixtureEngine { FixtureResponse(response) }, json).use { client ->
            try {
                ProjectManagementApi(client, json).update(connection, Project(id = "p"), buildJsonObject { put("name", "new") }, true)
                fail("Unbounded project JSON accepted")
            } catch (_: V2ResponseLimitException) { }
        }
    }

    @Test fun editPreservesUnknownNestedFieldsAndOmitsUnchangedFields() {
        val project = Project(name = "Before", icon = buildJsonObject { put("url", "original"); put("override", "old"); put("future", 7) },
            commands = buildJsonObject { put("start", "old command"); put("future", true) })
        val patch = projectMetadataPatch(project, "Before", "new", "blue", "new command")
        assertFalse("name" in patch)
        assertEquals(JsonPrimitive("original"), patch["icon"]!!.jsonObject["url"])
        assertEquals(JsonPrimitive(7), patch["icon"]!!.jsonObject["future"])
        assertEquals(JsonPrimitive(true), patch["commands"]!!.jsonObject["future"])
        assertEquals(JsonPrimitive("new command"), patch["commands"]!!.jsonObject["start"])
    }

    @Test fun nativeProjectResponsesAndInitializationUseVersionSpecificRoutes() = runBlocking {
        for (v2 in listOf(false, true)) {
            val engine = FixtureEngine { request ->
                assertEquals("Bearer fixture", request.headers["Authorization"])
                if (request.method == HttpMethod.Patch) {
                    assertEquals(if (v2) "/api/project/p" else "/project/p", request.url.encodedPath)
                    assertEquals(buildJsonObject { put("name", "New") }, request.jsonBody(json))
                    FixtureResponse("""{"id":"p","name":"New","${if (v2) "canonical" else "worktree"}":"/project","commands":{"start":"keep"}}""")
                } else {
                    assertEquals(if (v2) "/api/vcs/init" else "/project/git/init", request.url.encodedPath)
                    assertEquals("/project", request.headers["x-opencode-directory"])
                    if (v2) assertEquals("git", request.url.parameters["provider"])
                    else assertEquals("/project", request.url.parameters["directory"])
                    FixtureResponse(if (v2) "" else """{"id":"p","worktree":"/project","vcs":"git"}""", if (v2) 204 else 200)
                }
            }
            fixtureClient(engine, json).use { client ->
                val api = ProjectManagementApi(client, json)
                val result = api.update(connection, Project(id = "p", worktree = "/project"), buildJsonObject { put("name", "New") }, v2)
                assertEquals("New", result.name)
                assertEquals("keep", result.commands!!["start"]!!.jsonPrimitive.content)
                api.initializeGit(connection, "/project", v2)
            }
        }
    }
}
