package dev.minios.ocremote.ui.screens.server

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.minios.ocremote.data.api.DecisionQuestion
import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import dev.minios.ocremote.data.api.GenerationFiles
import dev.minios.ocremote.data.api.GenerationExport
import dev.minios.ocremote.data.api.writeGenerationExport
import dev.minios.ocremote.data.api.MessageImageCache
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.ServerProtocolRegistry
import dev.minios.ocremote.data.api.fixtureClient
import dev.minios.ocremote.data.api.jsonBody
import dev.minios.ocremote.data.repository.SettingsRepository
import io.ktor.client.request.HttpRequestData
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.ByteArrayOutputStream

class GenerationControllerTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val conn = ServerConnection("https://generation-controller.example", null)
    private fun model(provider: String, type: String) = """{"id":"logical","modelID":"native","providerID":"$provider","name":"Same name","type":"$type","status":"active","enabled":true,"capabilities":{"input":["text"],"output":["text"],"tools":false},"cost":[],"variants":[{"id":"fast"}]}"""
    private suspend fun fixture(handler: suspend (HttpRequestData) -> FixtureResponse,
        catalog: ((HttpRequestData) -> FixtureResponse)? = null,
        block: suspend CoroutineScope.(OpenCodeApi, GenerationFiles, FixtureEngine) -> Unit) = coroutineScope {
        ServerProtocolRegistry.clear()
        val context = object : ContextWrapper(null) { override fun getCacheDir(): File = temporary.root }
        val store = object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
        }
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/info" -> FixtureResponse("""{"version":"2.2.5"}""")
                "/api/model" -> {
                    assertNull(request.headers["x-opencode-directory"])
                    val type = request.url.parameters.getAll("types")!!.single()
                    catalog?.invoke(request) ?: FixtureResponse("""{"data":[${model("p", type)},${model("other", type)}]}""")
                }
                else -> handler(request)
            }
        }
        try { fixtureClient(engine, json).use { client ->
            block(OpenCodeApi(client, json, SettingsRepository(store, json, context), MessageImageCache(context)), GenerationFiles(context), engine)
        } } finally { ServerProtocolRegistry.clear() }
    }
    private suspend fun GenerationController.idle() = withTimeout(5000) { state.first { !it.busy && !it.catalogBusy } }

    @Test fun typedWorkingDirectorySuggestionsUseLogicalIdentityAndDraftsSurviveModes() = runBlocking {
        fixture({ request ->
            val body = request.jsonBody(json)
            assertEquals("/api/experimental/generate/text", request.url.encodedPath)
            assertEquals("other", body["model"]!!.jsonObject["providerID"]!!.jsonPrimitive.content)
            assertEquals("logical", body["model"]!!.jsonObject["id"]!!.jsonPrimitive.content)
            assertEquals("fast", body["model"]!!.jsonObject["variant"]!!.jsonPrimitive.content)
            FixtureResponse("""{"data":{"text":"transient"}}""")
        }) { api, files, engine ->
            val controller = GenerationController(this, api, conn, files, { true }, canOpen = { true })
            controller.open(); controller.idle()
            controller.setPrompt("text draft")
            controller.selectModel("other/logical")
            controller.edit { it.copy(variant = "fast") }
            controller.generate()
            assertEquals("transient", controller.idle().text)
            controller.setMode(GenerationMode.IMAGE); controller.idle()
            controller.setPrompt("image draft")
            controller.setMode(GenerationMode.DECISIONS); controller.idle()
            controller.setMode(GenerationMode.TEXT)
            val state = controller.idle()
            assertEquals("text draft", state.prompt)
            assertEquals("transient", state.text)
            assertEquals("other/logical", state.selectedModel)
            assertEquals(listOf("chat", "image", "decision", "chat"), engine.requests.filter { it.url.encodedPath == "/api/model" }.map { it.url.parameters["types"] })
            controller.close()
        }
    }

    @Test fun providerFailureRetainsInputsPreviousResultsAndRetryDoesNotTouchSession() = runBlocking {
        var posts = 0
        fixture({ request ->
            assertEquals("/api/experimental/generate/text", request.url.encodedPath)
            posts++
            if (posts == 2) FixtureResponse("""{"kind":"ProviderRequestError","message":"SECRET"}""", 400)
            else FixtureResponse("""{"data":{"text":"result$posts"}}""")
        }) { api, files, _ ->
            val controller = GenerationController(this, api, conn, files, { true }, canOpen = { true })
            controller.open(); controller.idle()
            controller.setPrompt("first"); controller.generate(); controller.idle()
            controller.setPrompt("retry draft"); controller.generate()
            val failed = controller.idle()
            assertTrue(failed.error)
            assertNull("A failed run must not announce completion for the old result", failed.runStatus)
            assertEquals("retry draft", failed.prompt)
            assertEquals("result1", failed.text)
            assertEquals("ProviderRequestError", failed.errorKind)
            assertFalse(failed.toString().contains("SECRET"))
            controller.generate(); assertEquals("result3", controller.idle().text)
            controller.close(); controller.open(); controller.idle()
            assertEquals("retry draft", controller.state.value.prompt)
            controller.close()
        }
    }

    @Test fun lateContextResponseCannotPublishAfterRevisionOrMoveAndCancelAllowsRetry() = runBlocking {
        val started = Channel<Unit>(Channel.UNLIMITED)
        val release = Channel<Unit>(Channel.UNLIMITED)
        var revision = 0L
        var identity = "/a"
        fixture({ request ->
            assertEquals("/api/session/s/generate", request.url.encodedPath)
            withContext(NonCancellable) { started.send(Unit); release.receive() }
            FixtureResponse("""{"data":{"text":"late"}}""")
        }) { api, files, engine ->
            val controller = GenerationController(this, api, conn, files, { true }, { revision }, "s", { identity }, canOpen = { true })
            controller.open(); controller.setPrompt("keep")
            controller.generate(); started.receive()
            assertEquals(GenerationRunStatus.RUNNING, controller.state.value.runStatus)
            revision++; release.send(Unit)
            val retired = controller.idle()
            assertNull(retired.text)
            assertEquals(GenerationRunStatus.STOPPED, retired.runStatus)
            controller.generate(); started.receive(); identity = "/b"; controller.contextChanged(); release.send(Unit)
            yield(); assertNull(controller.state.value.text)
            controller.generate(); started.receive(); controller.cancel(); release.send(Unit)
            yield(); assertEquals("keep", controller.state.value.prompt)
            assertNull(controller.state.value.text)
            assertEquals(GenerationRunStatus.STOPPED, controller.state.value.runStatus)
            controller.generate(); started.receive(); release.send(Unit)
            val completed = controller.idle()
            assertEquals("late", completed.text)
            assertEquals(GenerationRunStatus.COMPLETED, completed.runStatus)
            assertTrue(engine.requests.none { it.url.encodedPath == "/api/model" })
            controller.close()
        }
    }

    @Test fun catalogSelectedReferenceRequiresFreshSuggestionsAfterRevisionChange() = runBlocking {
        var revision = 1L
        fixture({ request ->
            assertEquals("/api/experimental/generate/text", request.url.encodedPath)
            FixtureResponse("""{"data":{"text":"fresh"}}""")
        }) { api, files, engine ->
            val controller = GenerationController(this, api, conn, files, { true }, { revision }, canOpen = { true })
            controller.open(); controller.idle()
            controller.selectModel("p/logical")
            revision += 2 // A -> B -> A still invalidates the old catalog.
            controller.generate(); controller.idle()
            assertTrue(engine.requests.none { it.url.encodedPath.endsWith("generate/text") })
            assertEquals(2, engine.requests.count { it.url.encodedPath == "/api/model" })
            controller.generate(); assertEquals("fresh", controller.idle().text)
            controller.close()
        }
    }

    @Test fun explicitBaseReferencesWorkForEveryModeWhenCwdCatalogFailsAndRetainOverrides() = runBlocking {
        val calls = mutableListOf<String>()
        fixture({ request ->
            calls += request.url.encodedPath
            assertNull(request.headers["x-opencode-directory"])
            assertNull(request.url.parameters["location[directory]"])
            val ref = request.jsonBody(json)["model"]!!.jsonObject
            assertEquals("global-provider", ref["providerID"]!!.jsonPrimitive.content)
            assertEquals("global-model", ref["id"]!!.jsonPrimitive.content)
            assertEquals("global-variant", ref["variant"]!!.jsonPrimitive.content)
            when {
                request.url.encodedPath.endsWith("/text") -> FixtureResponse("""{"data":{"text":"base result"}}""")
                request.url.encodedPath.endsWith("/decisions") -> FixtureResponse("""{"data":{"answers":[{"type":"predicate","name":"question1","probability":0.5}]}}""")
                else -> FixtureResponse("""{"kind":"ProviderRequestError"}""", 400) // Avoid Android bitmap stubs; request is still verified.
            }
        }, catalog = { FixtureResponse("{}", 503) }) { api, files, _ ->
            val controller = GenerationController(this, api, conn, files, { true }, canOpen = { true })
            controller.open(); controller.idle()
            for (mode in listOf(GenerationMode.TEXT, GenerationMode.IMAGE, GenerationMode.DECISIONS)) {
                controller.setMode(mode); controller.idle()
                assertFalse(controller.state.value.catalogLoaded)
                controller.edit { it.copy(modelSource = GenerationModelSource.EXPLICIT, explicitProvider = "global-provider",
                    explicitModel = "global-model", explicitVariant = "global-variant") }
                controller.generate(); controller.idle()
            }
            controller.setMode(GenerationMode.TEXT); controller.idle()
            assertEquals("global-model", controller.state.value.explicitModel)
            assertEquals("base result", controller.state.value.text)
            assertEquals(listOf("/api/experimental/generate/text", "/api/experimental/generate/image", "/api/experimental/generate/decisions"), calls)
            controller.close()
        }
    }

    @Test fun baseDefaultDoesNotRequireCwdCatalogAndInvalidExplicitRefNeverFallsBack() = runBlocking {
        var posts = 0
        fixture({ request ->
            posts++
            assertFalse(request.jsonBody(json).containsKey("model"))
            FixtureResponse("""{"data":{"text":"base default"}}""")
        }, catalog = { FixtureResponse("{}", 503) }) { api, files, _ ->
            val controller = GenerationController(this, api, conn, files, { true }, canOpen = { true })
            controller.open(); controller.idle(); controller.generate()
            assertEquals("base default", controller.idle().text)
            controller.edit { it.copy(modelSource = GenerationModelSource.EXPLICIT, explicitProvider = "p", explicitModel = "") }
            controller.generate()
            val invalid = controller.idle()
            assertTrue(invalid.invalidInput)
            assertNull(invalid.runStatus)
            assertEquals(1, posts)
            controller.close()
        }
    }

    @Test fun oversizedCopyLeavesClipboardUntouchedAndTextExportRetainsCompleteSnapshot() = runBlocking {
        val original = "Ж".repeat(40_000) + "🙂".repeat(12_000)
        var posts = 0
        fixture({
            posts++
            FixtureResponse(buildJsonObject { putJsonObject("data") { put("text", if (posts == 1) original else "replacement") } }.toString())
        }) { api, files, _ ->
            val controller = GenerationController(this, api, conn, files, { true }, canOpen = { true })
            controller.open(); controller.idle(); controller.generate(); controller.idle()
            var clipboard = "unchanged"
            controller.copyText { clipboard = it }
            assertEquals("unchanged", clipboard)
            assertTrue(controller.state.value.copyTooLarge)
            val snapshot = controller.prepareTextExport() as GenerationExport.Text
            controller.generate(); controller.idle()
            assertEquals("replacement", controller.state.value.text)
            val output = ByteArrayOutputStream()
            writeGenerationExport(snapshot, { output })
            assertArrayEquals(original.toByteArray(Charsets.UTF_8), output.toByteArray())
            controller.cancelExport()
            controller.copyText { clipboard = it }
            assertEquals("replacement", clipboard)
            controller.close()
        }
    }

    @Test fun missingOrUnsupportedModelIsNotReportedAsMissingGenerationEndpoint() = runBlocking {
        for (kind in listOf("ModelNotFoundError", "UnsupportedModelError")) fixture({
            FixtureResponse("""{"kind":"$kind"}""", 404)
        }) { api, files, _ ->
            val controller = GenerationController(this, api, conn, files, { true }, canOpen = { true })
            controller.open(); controller.idle()
            controller.setPrompt("keep this input"); controller.generate()
            val state = controller.idle()
            assertTrue(state.error)
            assertEquals(dev.minios.ocremote.domain.model.FeatureAvailability.UNKNOWN, state.availability)
            assertEquals(kind, state.errorKind)
            assertEquals("keep this input", state.prompt)
            controller.close()
        }
    }

    @Test fun nativeQuestionBuilderDistinguishesTypedChoicesAndPreservesOrderedLevels() {
        val drafts = listOf(
            QuestionDraft("c", kind = QuestionKind.CHOICE, choices = listOf(ChoiceDraft(true, "true"), ChoiceDraft(false, "true"))),
            QuestionDraft("s", kind = QuestionKind.SCORE, levels = listOf(LevelDraft("low"), LevelDraft("middle"), LevelDraft("high"))),
        )
        val questions = buildDecisionQuestions(drafts)
        val choices = (questions[0] as DecisionQuestion.Choice).choices
        assertNotEquals(choices[0].value, choices[1].value)
        assertEquals(listOf("low", "middle", "high"), (questions[1] as DecisionQuestion.Score).levels.map { it.label })
        for (invalid in listOf(drafts + drafts[0], listOf(QuestionDraft("x", kind = QuestionKind.CHOICE,
            choices = listOf(ChoiceDraft(true, "false"), ChoiceDraft(true, "false")))),
            listOf(QuestionDraft("x", kind = QuestionKind.SCORE, levels = emptyList())))) {
            try { buildDecisionQuestions(invalid); fail("invalid native fields accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }
}
