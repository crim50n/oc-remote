package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceBackgroundFinalizationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val conn = ServerConnection("https://coding.example", "Bearer FIXTURE_ONLY")
    private val revision = ServerConnectionSnapshot(true, true, 1, 1)
    private class Data {
        var jobs = "[]"
        var parent = "ses_target"
        var childBusy = 50
        var childIdle = 90
        var nestedBusy: Int? = null
        var childListCursor = "{}"
        var jobStatus = HttpStatusCode.OK
        var jobsAfterFirstRead: String? = null
        var jobReads = 0
        var parentBusy = 95
        var parentIdle = 100
    }
    private fun session(id: String, parent: String? = null, busy: Int = 95, idle: Int = 100) = """{
        "id":"$id","projectID":"project","agent":"build","model":{"providerID":"fixture","id":"main","variant":"default"},
        "location":{"directory":"/project"},"time":{"created":1,"busy":$busy,"idle":$idle}${parent?.let { ",\"parentID\":\"$it\"" }.orEmpty()}
    }"""
    private val timeline = """[
        {"id":"prompt","type":"user","text":"Review"},
        {"id":"spawn","type":"assistant","time":{"completed":10},"content":[{"type":"tool","name":"subagent","state":{"status":"completed","metadata":{"sessionID":"ses_child","status":"running"}}}]},
        {"id":"progress","type":"assistant","time":{"completed":11},"content":[{"type":"text","text":"Started"}]},
        {"id":"idle1","type":"idle","outcome":"succeeded","time":{"created":12}},
        {"id":"report","type":"synthetic","metadata":{"source":"subagent","childID":"ses_child","state":"completed"}},
        {"id":"final","type":"assistant","time":{"completed":99},"content":[{"type":"text","text":"FINAL_947"}]},
        {"id":"idle2","type":"idle","outcome":"succeeded","time":{"created":100}}
    ]"""
    private val shellTimeline = """[
        {"id":"prompt","type":"user","text":"Run checks"},
        {"id":"spawn","type":"assistant","time":{"completed":10},"content":[{"type":"tool","name":"shell","state":{"status":"completed","metadata":{"shellID":"sh_owned","status":"running"}}}]},
        {"id":"progress","type":"assistant","time":{"completed":11},"content":[{"type":"text","text":"Started"}]},
        {"id":"idle1","type":"idle","outcome":"succeeded","time":{"created":12}},
        {"id":"report","type":"synthetic","metadata":{"source":"shell","shellID":"sh_owned","jobID":"sh_owned","state":"completed"}},
        {"id":"final","type":"assistant","time":{"completed":99},"content":[{"type":"text","text":"SHELL_FINAL"}]},
        {"id":"idle2","type":"idle","outcome":"succeeded","time":{"created":100}}
    ]"""
    private suspend fun exercise(data: Data, messages: String = timeline,
        body: suspend (V2VoiceDelegationRepository, VoiceCodingTarget) -> Unit) {
        ServerProtocolRegistry.clear()
        val engine = FixtureEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("Bearer FIXTURE_ONLY", request.headers["Authorization"])
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.3.0"}""")
                "/api/session/ses_target" -> FixtureResponse("""{"data":${session("ses_target", busy = data.parentBusy, idle = data.parentIdle)}}""")
                "/api/session/ses_child" -> FixtureResponse("""{"data":${session("ses_child", data.parent, data.childBusy, data.childIdle)}}""")
                "/api/session/ses_target/message" -> FixtureResponse(buildJsonObject {
                    put("data", JsonArray(json.parseToJsonElement(messages).jsonArray.reversed()))
                    putJsonObject("cursor") {}
                }.toString())
                "/api/experimental/job" -> {
                    assertEquals("ses_target", request.url.parameters["sessionID"])
                    assertEquals("true", request.url.parameters["descendants"])
                    data.jobReads++
                    val jobs = data.jobsAfterFirstRead?.takeIf { data.jobReads > 1 } ?: data.jobs
                    FixtureResponse("""{"data":$jobs}""", data.jobStatus.value)
                }
                "/api/session" -> {
                    assertEquals("65", request.url.parameters["limit"])
                    val children = if (request.url.parameters["parentID"] == "ses_child" && data.nestedBusy != null)
                        "[${session("ses_nested", "ses_child", data.nestedBusy!!, 85)}]" else "[]"
                    FixtureResponse("""{"data":$children,"cursor":${data.childListCursor}}""")
                }
                else -> error("Unexpected request ${request.url.encodedPath}")
            }
        }
        V2VoiceDelegationRepository(json, { _, _ -> revision }, voiceEngineFactory(engine)).use { repo ->
            body(repo, repo.select("server", conn, "/project", "ses_target"))
        }
        assertTrue(engine.requests.all { it.method == HttpMethod.Get })
    }

    @Test fun completedParentAndSettledFamilyReturnActualResultWithoutWrites() = runBlocking {
        exercise(Data()) { repo, target ->
            assertEquals("FINAL_947", (repo.reply(target, "prompt") as VoiceCodingReply.Final).text)
        }
    }

    @Test fun pendingOrUnconsumedJobIsNotACompletedTask() = runBlocking {
        val data = Data()
        exercise(data) { repo, target ->
            for (status in listOf("running", "completed", "error", "cancelled")) {
                data.jobs = """[{"kind":"subagent","sessionID":"ses_target","status":"$status"}]"""
                assertSame(VoiceCodingReply.Waiting, repo.reply(target, "prompt"))
            }
            data.jobs = "[]"
            assertTrue(repo.reply(target, "prompt") is VoiceCodingReply.Final)
        }
    }

    @Test fun activeOrNewlyCompletedChildCannotRecycleTheOlderParentAnswer() = runBlocking {
        val data = Data()
        exercise(data) { repo, target ->
            data.childBusy = 110
            assertSame(VoiceCodingReply.Waiting, repo.reply(target, "prompt"))
            data.childIdle = 120
            assertSame(VoiceCodingReply.Waiting, repo.reply(target, "prompt"))
        }
    }

    @Test fun activeGrandchildCountsEvenAfterChildReportedCompleted() = runBlocking {
        val data = Data().also { it.nestedBusy = 95 }
        exercise(data) { repo, target -> assertSame(VoiceCodingReply.Waiting, repo.reply(target, "prompt")) }
    }

    @Test fun foreignParentCannotBeUsedAsTaskCompletionEvidence() = runBlocking {
        exercise(Data().also { it.parent = "ses_unrelated" }) { repo, target ->
            try { repo.reply(target, "prompt"); fail("Wrong parent must be rejected") }
            catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.AMBIGUOUS_REPLY, e.reason) }
        }
    }

    @Test fun ownedShellFinalUsesBothJobFencesWithoutAChildSession() = runBlocking {
        val data = Data()
        exercise(data, shellTimeline) { repo, target ->
            assertEquals("SHELL_FINAL", (repo.reply(target, "prompt") as VoiceCodingReply.Final).text)
            assertEquals("Shell-only tasks still require the finalization fence", 2, data.jobReads)
        }
    }

    @Test fun listedShellJobsBlockEvenAnAlreadyReportedParentFinal() = runBlocking {
        val data = Data()
        exercise(data, shellTimeline) { repo, target ->
            for (status in listOf("running", "completed", "error", "cancelled")) {
                data.jobs = """[{"kind":"shell","id":"sh_owned","shellID":"sh_owned","sessionID":"ses_target","status":"$status"}]"""
                assertSame("Listed $status shell is not settled", VoiceCodingReply.Waiting, repo.reply(target, "prompt"))
            }
            data.jobs = "[]"
            assertEquals("SHELL_FINAL", (repo.reply(target, "prompt") as VoiceCodingReply.Final).text)
        }
    }

    @Test fun shellJobAppearingBetweenEmptySnapshotAndParentCheckKeepsWaiting() = runBlocking {
        val data = Data().also {
            it.jobsAfterFirstRead = """[{"kind":"shell","id":"sh_owned","shellID":"sh_owned","sessionID":"ses_target","status":"running"}]"""
        }
        exercise(data, shellTimeline) { repo, target ->
            assertSame(VoiceCodingReply.Waiting, repo.reply(target, "prompt"))
            assertEquals(2, data.jobReads)
        }
    }

    @Test fun absentShellReportCannotBeReplacedByAnEmptyJobList() = runBlocking {
        val missingReport = JsonArray(json.parseToJsonElement(shellTimeline).jsonArray.filter {
            it.jsonObject["id"]?.jsonPrimitive?.content != "report"
        }).toString()
        exercise(Data(), missingReport) { repo, target ->
            assertSame(VoiceCodingReply.Waiting, repo.reply(target, "prompt"))
        }
    }

    @Test fun busyParentAndFailedShellJobReadAreNotCompletionEvidence() = runBlocking {
        exercise(Data().also { it.parentBusy = 110 }, shellTimeline) { repo, target ->
            assertSame(VoiceCodingReply.Waiting, repo.reply(target, "prompt"))
        }
        exercise(Data().also { it.jobStatus = HttpStatusCode.ServiceUnavailable }, shellTimeline) { repo, target ->
            try { repo.reply(target, "prompt"); fail("Failed shell jobs snapshot") }
            catch (error: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.NETWORK, error.reason) }
        }
    }

    @Test fun failedJobReadAndIncompleteChildrenPageDoNotMeanNoBackgroundWork() = runBlocking {
        exercise(Data().also { it.jobStatus = HttpStatusCode.ServiceUnavailable }) { repo, target ->
            try { repo.reply(target, "prompt"); fail("Failed snapshot") }
            catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.NETWORK, e.reason) }
        }
        exercise(Data().also { it.childListCursor = """{"next":"more"}""" }) { repo, target ->
            try { repo.reply(target, "prompt"); fail("Incomplete snapshot") }
            catch (e: VoiceDelegationFailure) { assertEquals(VoiceDelegationFailure.Reason.HISTORY_LIMIT, e.reason) }
        }
    }
}
