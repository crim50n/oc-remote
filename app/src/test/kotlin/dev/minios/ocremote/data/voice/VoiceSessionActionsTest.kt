package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.*
import dev.minios.ocremote.data.repository.ServerConnectionSnapshot
import dev.minios.ocremote.domain.model.Session
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VoiceSessionActionsTest {
    private val original = Session("ses_original", directory = "/original", projectId = "prj_one",
        serverId = "server-one", time = Session.Time(1, 2))
    private val other = original.copy(id = "ses_other")
    private val conn = ServerConnection("https://fixture.invalid", "Bearer SECRET")
    private class Gateway : VoiceSessionActionsGateway {
        var creates = 0
        var switches = 0
        var aborts = 0
        var abortFailure = false
        var createdLocation: VoiceSessionDraftLocation? = null
        var returnedTitle: String? = null
        var throwCreate = false
        var throwSwitch = false
        var v2 = true
        var returned: Session? = null
        var catalog = ProviderCatalogResponse(listOf(ProviderInfo("p", "Provider",
            models = mapOf("m" to ProviderModel("m", "p", "Model",
                variants = mapOf("high" to JsonObject(emptyMap())))))), connected = listOf("p"))
        override suspend fun create(location: VoiceSessionDraftLocation, title: String): Session {
            creates++
            createdLocation = location
            returnedTitle = title
            if (throwCreate) throw IllegalStateException("Lost ACK")
            return Session("ses_created", title = title, directory = location.directory,
                projectId = location.projectId.orEmpty(), workspaceId = location.workspaceId,
                serverId = location.serverId, time = Session.Time(1, 2))
        }
        override suspend fun models(scope: VoiceAppReadTools.Scope) = catalog
        override suspend fun models(location: VoiceSessionDraftLocation) = catalog
        override suspend fun protocol(scope: VoiceAppReadTools.Scope) =
            if (v2) ServerProtocol.V2 else ServerProtocol.V1
        override suspend fun model(scope: VoiceAppReadTools.Scope, provider: String, id: String, variant: String?) {
            switches++
            returned = scope.session.copy(model = Session.Model(id, provider, variant))
            if (throwSwitch) throw IllegalStateException("Lost ACK")
        }
        override suspend fun session(scope: VoiceAppReadTools.Scope): Session =
            returned ?: scope.session
        override suspend fun abort(scope: VoiceAppReadTools.Scope): Boolean {
            aborts++
            if (abortFailure) throw IllegalStateException("Lost abort acknowledgement")
            return true
        }
    }
    private var alive = true
    private var current = true
    private var busy = true
    private var approval = true
    private var task: String? = "run_one"
    private var afterApproval: () -> Unit = {}
    private var favorites: Set<Pair<String, String>>? = null
    private var showSucceeds = true
    private var openSucceeds = true
    private var submitThrows = false
    private var submitCancelled = false
    private var submissionResult = """{"status":"admitted","task_id":"task_fixture"}"""
    private var afterCurrent: () -> Unit = {}
    private val actionOrder = mutableListOf<String>()
    private val retained = mutableListOf<Triple<String, String, VoiceCreatedMessageRecovery>>()
    private val shown = mutableListOf<Triple<String, String, String>>()
    private val opened = mutableListOf<String>()
    private val submitted = mutableListOf<Triple<String, String, String>>()
    private val scopes = mutableListOf<String>()
    private val anotherProject = VoiceSessionDraftLocation("server-two", conn,
        ServerConnectionSnapshot(true, true, 1L, 1L), "/another", "prj_two")
    private fun fixture(api: Gateway, projectAccess: Boolean = false, originalId: String? = "ses_original") =
        VoiceSessionActions(api, { id ->
            scopes += id
            (when (id) {
                "ses_original" -> original
                "ses_other" -> other
                else -> null
            })?.let {
                VoiceAppReadTools.Scope("server-one", it, conn,
                    ServerConnectionSnapshot(true, true, 1L, 1L))
            }
        }, { afterCurrent(); current }, originalId, { alive }, { busy }, { afterApproval(); approval },
            resolveDraft = if (projectAccess) { server, directory ->
                anotherProject.takeIf { (server == null || server == it.serverId) &&
                    (directory == null || directory == it.directory) }
            } else null,
            draftCurrent = if (projectAccess) { location -> current && location == anotherProject } else null,
            showDraft = { id, location, title ->
                shown += Triple(id, location.directory, title)
                showSucceeds
            },
            openSession = { _, session -> actionOrder += "open"; opened += session.id; openSucceeds },
            submitCreated = { location, session, text ->
                actionOrder += "send"
                submitted += Triple(location.directory, session.id, text)
                if (submitCancelled) throw CancellationException("Call ended")
                if (submitThrows) throw IllegalStateException("Lost message ACK")
                submissionResult
            },
            activeTask = { task }, favoriteModels = { favorites },
            retainCreatedMessage = { location, session, text, recovery ->
                actionOrder += "retain"
                retained += Triple(location.serverId + ":" + session.id, text, recovery)
                true
            })
    private fun args(vararg p: Pair<String, JsonElement>) = buildJsonObject { p.forEach { (k, v) -> put(k, v) } }
    private fun result(s: String) = Json.parseToJsonElement(s).jsonObject
    private fun reason(s: String) = result(s)["reason"]!!.jsonPrimitive.content

    @Test fun draftsDoNotMutateAndCreationOnlyOnce() = runBlocking {
        val api = Gateway()
        val actions = fixture(api)
        val draft = result(actions.execute("new_session_draft", args("title" to JsonPrimitive("New one"))))
        assertEquals("draft_ready", draft["status"]!!.jsonPrimitive.content)
        assertEquals(0, api.creates)
        val id = draft["draft_id"]!!
        val created = result(actions.execute("create_session", args("draft_id" to id)))
        assertEquals("created", created["status"]!!.jsonPrimitive.content)
        assertEquals("ses_created", created["session_id"]!!.jsonPrimitive.content)
        assertEquals(1, api.creates)
        assertEquals("creation_already_attempted",
            reason(actions.execute("create_session", args("draft_id" to id))))
    }

    @Test fun creationFailureNeverSubmitsDuplicateOrPretendsSuccess() = runBlocking {
        val api = Gateway().apply { throwCreate = true }
        val actions = fixture(api)
        val id = result(actions.execute("new_session_draft",
            args("title" to JsonPrimitive("A"))))["draft_id"]!!
        assertEquals("mutation_unconfirmed", reason(actions.execute("create_session", args("draft_id" to id))))
        api.throwCreate = false
        assertEquals("creation_already_attempted", reason(actions.execute("create_session", args("draft_id" to id))))
        assertEquals(1, api.creates)
    }

    @Test fun catalogContainsOnlyConnectedModelsWithoutAuth() = runBlocking {
        val api = Gateway().apply {
            catalog = catalog.copy(all = catalog.all + ProviderInfo("other", "Other",
                key = "DONT LEAK", models = mapOf("secret" to ProviderModel("secret", "other", "Secret"))))
        }
        val actions = fixture(api)
        val response = result(actions.execute("list_models", args("session_id" to JsonNull)))
        val models = response["models"]!!.jsonArray
        assertEquals(1, models.size)
        assertEquals("m", models.single().jsonObject["model_id"]!!.jsonPrimitive.content)
        assertFalse(response.toString().contains("DONT LEAK"))
    }

    @Test fun switchesTargetOnlyAfterConfirmingProviderAndVariant() = runBlocking {
        val api = Gateway()
        val actions = fixture(api)
        assertEquals("unknown_or_disconnected_model", reason(actions.execute("switch_model",
            args("session_id" to JsonPrimitive("ses_other"),
                "provider_id" to JsonPrimitive("wrong"), "model_id" to JsonPrimitive("m"),
                "variant" to JsonPrimitive("high")))))
        val response = result(actions.execute("switch_model", args(
            "session_id" to JsonPrimitive("ses_other"), "provider_id" to JsonPrimitive("p"),
            "model_id" to JsonPrimitive("m"), "variant" to JsonPrimitive("high"))))
        assertEquals("ok", response["status"]!!.jsonPrimitive.content)
        assertEquals("ses_other", response["session_id"]!!.jsonPrimitive.content)
        assertEquals(1, api.switches)
        assertEquals("already_selected", result(actions.execute("switch_model", args(
            "session_id" to JsonPrimitive("ses_other"), "provider_id" to JsonPrimitive("p"),
            "model_id" to JsonPrimitive("m"), "variant" to JsonPrimitive("high"))))["status"]!!.jsonPrimitive.content)
        assertEquals(1, api.switches)
    }

    @Test fun switchRejectsV1AndLostAckNeverRetries() = runBlocking {
        val api = Gateway().apply { v2 = false }
        val actions = fixture(api)
        val parameters = args("session_id" to JsonPrimitive("ses_original"),
            "provider_id" to JsonPrimitive("p"), "model_id" to JsonPrimitive("m"), "variant" to JsonNull)
        assertEquals("requires_v2", reason(actions.execute("switch_model", parameters)))
        assertEquals(0, api.switches)
        api.v2 = true; api.throwSwitch = true
        assertEquals("mutation_unconfirmed", reason(actions.execute("switch_model", parameters)))
        api.throwSwitch = false
        assertEquals("model_change_already_attempted", reason(actions.execute("switch_model", parameters)))
        assertEquals(1, api.switches)
    }

    @Test fun interruptRequiresActiveSessionVisibleConfirmationAndExactServer() = runBlocking {
        val api = Gateway()
        val tool = fixture(api)
        val targetArgs = args("server_id" to JsonPrimitive("server-one"),
            "session_id" to JsonPrimitive("ses_other"))
        assertEquals("wrong_server", reason(tool.execute("interrupt_session", args(
            "server_id" to JsonPrimitive("wrong"), "session_id" to JsonPrimitive("ses_other")))))
        busy = false
        assertEquals("session_not_running", reason(tool.execute("interrupt_session", targetArgs)))
        busy = true; approval = false
        assertEquals("confirmation_denied", reason(tool.execute("interrupt_session", targetArgs)))
        assertEquals(0, api.aborts)
        approval = true
        val result = result(tool.execute("interrupt_session", targetArgs))
        assertEquals("interrupt_requested", result["status"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive("ses_other"), result["session_id"])
        assertEquals("interrupt_already_attempted", reason(tool.execute("interrupt_session", targetArgs)))
        assertEquals(1, api.aborts)
    }

    @Test fun lostInterruptAckIsNeverRetriedAndDoesNotPretendCompletion() = runBlocking {
        val api = Gateway().apply { abortFailure = true }
        val tool = fixture(api)
        val targetArgs = args("server_id" to JsonPrimitive("server-one"),
            "session_id" to JsonPrimitive("ses_other"))
        assertEquals("mutation_unconfirmed", reason(tool.execute("interrupt_session", targetArgs)))
        api.abortFailure = false
        assertEquals("interrupt_already_attempted", reason(tool.execute("interrupt_session", targetArgs)))
        assertEquals(1, api.aborts)
        current = false
        assertEquals("stale_scope", reason(tool.execute("interrupt_session", args(
            "server_id" to JsonPrimitive("server-one"), "session_id" to JsonPrimitive("ses_original")))))
        current = true
    }

    @Test fun staleCallAndDisconnectedScopeCannotWrite() = runBlocking {
        val api = Gateway()
        val actions = fixture(api)
        val draft = result(actions.execute("new_session_draft", args("title" to JsonPrimitive("New"))))
        current = false
        assertEquals("stale_scope", reason(actions.execute("create_session", args("draft_id" to draft["draft_id"]!!))))
        current = true
        alive = false
        assertEquals("call_closed", reason(actions.execute("create_session", args("draft_id" to draft["draft_id"]!!))))
        assertEquals(0, api.creates)
    }

    @Test fun blankDraftOpensUiWithoutCreatingAnything() = runBlocking {
        val api = Gateway()
        val tool = fixture(api)
        val response = result(tool.execute("new_session_draft", args("title" to JsonPrimitive(""))))
        assertEquals("draft_ready", response["status"]!!.jsonPrimitive.content)
        assertEquals("", shown.single().third)
        assertTrue(response["opened"]!!.jsonPrimitive.boolean)
        assertEquals(0, api.creates)
        assertTrue(submitted.isEmpty())
    }

    @Test fun unavailableDraftUiNeverPretendsDraftOpened() = runBlocking {
        showSucceeds = false
        val api = Gateway()
        assertEquals("draft_not_opened", reason(fixture(api).execute("new_session_draft",
            args("title" to JsonPrimitive("")))))
        assertEquals(0, api.creates)
    }

    @Test fun projectDraftIsImmutableAndCanExistWithoutOriginalSession() = runBlocking {
        val api = Gateway()
        val tool = fixture(api, projectAccess = true, originalId = null)
        val response = result(tool.execute("new_session_draft", args("title" to JsonPrimitive("New"),
            "server_id" to JsonPrimitive("server-two"), "directory" to JsonPrimitive("/another"))))
        val id = response.getValue("draft_id")
        assertEquals("/another", shown.single().second)
        assertEquals("draft_location_or_title_changed", reason(tool.execute("create_session",
            args("draft_id" to id, "directory" to JsonPrimitive("/elsewhere")))))
        assertEquals(0, api.creates)
        val created = result(tool.execute("create_session", args("draft_id" to id)))
        assertEquals("created", created["status"]!!.jsonPrimitive.content)
        assertEquals(anotherProject, api.createdLocation)
        assertEquals(listOf("ses_created"), opened)
    }

    @Test fun directCreationValidatesProjectAndSubmitsOnlyAfterConfirmedCreation() = runBlocking {
        val api = Gateway()
        val tool = fixture(api, projectAccess = true, originalId = null)
        assertEquals("unknown_or_disallowed_project", reason(tool.execute("create_session",
            args("directory" to JsonPrimitive("/unverified"), "title" to JsonPrimitive("New")))))
        val parameters = args("draft_id" to JsonNull, "server_id" to JsonPrimitive("server-two"),
            "directory" to JsonPrimitive("/another"), "title" to JsonPrimitive(""),
            "text" to JsonPrimitive("Read this project"))
        val created = result(tool.execute("create_session", parameters))
        assertEquals("created", created["status"]!!.jsonPrimitive.content)
        assertEquals("", api.returnedTitle)
        assertTrue(shown.isEmpty())
        assertEquals(Triple("/another", "ses_created", "Read this project"), submitted.single())
        assertEquals("creation_already_attempted", reason(tool.execute("create_session", parameters)))
        assertEquals(1, api.creates)
        assertEquals(1, submitted.size)
    }

    @Test fun directLostAcknowledgementNeverCreatesOrSubmitsAgain() = runBlocking {
        val api = Gateway().apply { throwCreate = true }
        val tool = fixture(api, projectAccess = true)
        val parameters = args("directory" to JsonPrimitive("/another"),
            "title" to JsonPrimitive("A"), "text" to JsonPrimitive("Check"))
        assertEquals("mutation_unconfirmed", reason(tool.execute("create_session", parameters)))
        api.throwCreate = false
        assertEquals("creation_already_attempted", reason(tool.execute("create_session", parameters)))
        assertEquals(1, api.creates)
        assertTrue(submitted.isEmpty())
    }

    @Test fun navigationOrMessageFailureDoesNotHideConfirmedCreation() = runBlocking {
        openSucceeds = false; submitThrows = true
        val api = Gateway()
        val created = result(fixture(api, projectAccess = true).execute("create_session",
            args("directory" to JsonPrimitive("/another"), "text" to JsonPrimitive("Read"))))
        assertEquals("created", created["status"]!!.jsonPrimitive.content)
        assertFalse(created["opened"]!!.jsonPrimitive.boolean)
        assertEquals("message_submission_unconfirmed", created["message_error"]!!.jsonPrimitive.content)
        assertEquals(1, api.creates)
    }

    @Test fun cataloguePagesEveryModelAndAllVariantsWithoutSkipping() = runBlocking {
        val api = Gateway()
        val inventory = (0 until 85).associate { number ->
            val id = "model_" + number.toString().padStart(3, '0')
            id to ProviderModel(id, "p", "Model " + number,
                variants = if (number == 0) (0 until 27).associate {
                    ("variant_" + it.toString().padStart(2, '0')) to JsonObject(emptyMap())
                } else null)
        }
        api.catalog = ProviderCatalogResponse(listOf(ProviderInfo("p", "Provider", models = inventory)),
            connected = listOf("p"))
        val tool = fixture(api)
        var cursor: JsonElement = JsonNull
        val seen = mutableSetOf<String>()
        val variants = mutableSetOf<String>()
        val cursors = mutableSetOf<String>()
        var pages = 0
        do {
            val page = result(tool.execute("list_models", args("session_id" to JsonNull,
                "limit" to JsonPrimitive(7), "cursor" to cursor, "query" to JsonNull)))
            assertEquals(85, page["total_models"]!!.jsonPrimitive.int)
            assertTrue(page["models"]!!.jsonArray.size <= 7)
            page["models"]!!.jsonArray.forEach { element ->
                val row = element.jsonObject
                seen += row["model_id"]!!.jsonPrimitive.content
                if (row["model_id"]!!.jsonPrimitive.content == "model_000") {
                    row["variants"]!!.jsonArray.forEach { variants += it.jsonPrimitive.content }
                }
                assertEquals(JsonNull, row["favorite"])
            }
            cursor = page["next_cursor"]!!
            if (cursor != JsonNull) assertTrue(cursors.add(cursor.jsonPrimitive.content))
            pages++
            assertTrue(pages < 30)
        } while (cursor != JsonNull)
        assertEquals(inventory.keys, seen)
        assertEquals(inventory.getValue("model_000").variants!!.keys, variants)
    }

    @Test fun queryAndCurrentFavoriteMetadataComeFromVerifiedState() = runBlocking {
        val api = Gateway()
        api.returned = original.copy(model = Session.Model("m", "p", "high"))
        favorites = setOf("p" to "m")
        val page = result(fixture(api).execute("list_models", args("session_id" to JsonNull,
            "query" to JsonPrimitive("provider model"), "limit" to JsonPrimitive(5))))
        val row = page["models"]!!.jsonArray.single().jsonObject
        assertTrue(row["current"]!!.jsonPrimitive.boolean)
        assertEquals("high", row["current_variant"]!!.jsonPrimitive.content)
        assertTrue(row["favorite"]!!.jsonPrimitive.boolean)
        assertTrue(page["favorites_available"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, page["next_cursor"])
    }

    @Test fun changedCatalogueRejectsOldCursorWithoutSkippingUnknownModels() = runBlocking {
        val api = Gateway()
        api.catalog = api.catalog.copy(all = listOf(api.catalog.all.single().copy(models = mapOf(
            "m" to ProviderModel("m", "p", "One"),
            "n" to ProviderModel("n", "p", "Two")))))
        val tool = fixture(api)
        val first = result(tool.execute("list_models", args("session_id" to JsonNull, "limit" to JsonPrimitive(1))))
        api.catalog = api.catalog.copy(all = listOf(api.catalog.all.single().copy(models = mapOf(
            "a" to ProviderModel("a", "p", "Earlier"),
            "m" to ProviderModel("m", "p", "One"),
            "n" to ProviderModel("n", "p", "Two")))))
        assertEquals("model_catalog_changed", reason(tool.execute("list_models", args("session_id" to JsonNull,
            "cursor" to first["next_cursor"]!!, "limit" to JsonPrimitive(1)))))
    }

    @Test fun subsequentExplicitModelChangesAreAllowedAfterConfirmedSuccess() = runBlocking {
        val api = Gateway()
        val tool = fixture(api)
        fun choose(variant: JsonElement) = args("session_id" to JsonPrimitive("ses_other"),
            "provider_id" to JsonPrimitive("p"), "model_id" to JsonPrimitive("m"), "variant" to variant)
        assertEquals("ok", result(tool.execute("switch_model", choose(JsonPrimitive("high"))))["status"]!!.jsonPrimitive.content)
        assertEquals("ok", result(tool.execute("switch_model", choose(JsonNull)))["status"]!!.jsonPrimitive.content)
        assertEquals("ok", result(tool.execute("switch_model", choose(JsonPrimitive("high"))))["status"]!!.jsonPrimitive.content)
        assertEquals(3, api.switches)
    }

    @Test fun confirmedInterruptAllowsOnlyDistinctNewRunningTask() = runBlocking {
        val api = Gateway()
        val tool = fixture(api)
        val target = args("server_id" to JsonPrimitive("server-one"), "session_id" to JsonPrimitive("ses_other"))
        assertEquals("interrupt_requested", result(tool.execute("interrupt_session", target))["status"]!!.jsonPrimitive.content)
        assertEquals("interrupt_already_attempted", reason(tool.execute("interrupt_session", target)))
        task = "run_two"
        assertEquals("interrupt_requested", result(tool.execute("interrupt_session", target))["status"]!!.jsonPrimitive.content)
        assertEquals(2, api.aborts)
    }

    @Test fun uncertainInterruptRemainsQuarantinedEvenIfRunningTaskChanges() = runBlocking {
        val api = Gateway().apply { abortFailure = true }
        val tool = fixture(api)
        val target = args("server_id" to JsonPrimitive("server-one"), "session_id" to JsonPrimitive("ses_other"))
        assertEquals("mutation_unconfirmed", reason(tool.execute("interrupt_session", target)))
        api.abortFailure = false; task = "run_two"
        assertEquals("interrupt_already_attempted", reason(tool.execute("interrupt_session", target)))
        assertEquals(1, api.aborts)
    }

    @Test fun taskChangingDuringApprovalCannotInterruptItsReplacement() = runBlocking {
        val api = Gateway()
        afterApproval = { task = "run_two" }
        val tool = fixture(api)
        assertEquals("running_task_changed", reason(tool.execute("interrupt_session",
            args("server_id" to JsonPrimitive("server-one"), "session_id" to JsonPrimitive("ses_other")))))
        assertEquals(0, api.aborts)
    }

    @Test fun missingTaskIdentityKeepsConservativeInterruptReplayProtection() = runBlocking {
        task = null
        val api = Gateway()
        val tool = fixture(api)
        val target = args("server_id" to JsonPrimitive("server-one"), "session_id" to JsonPrimitive("ses_other"))
        assertEquals("interrupt_requested", result(tool.execute("interrupt_session", target))["status"]!!.jsonPrimitive.content)
        task = "run_two"
        assertEquals("interrupt_already_attempted", reason(tool.execute("interrupt_session", target)))
        assertEquals(1, api.aborts)
    }

    @Test fun projectCatalogueDoesNotNeedAnExistingSessionOrInventCurrentModel() = runBlocking {
        val api = Gateway()
        val tool = fixture(api, projectAccess = true, originalId = null)
        val result = result(tool.execute("list_models", args("session_id" to JsonNull,
            "directory" to JsonPrimitive("/another"))))
        assertEquals("ok", result["status"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, result["session_id"])
        assertEquals("/another", result["directory"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, result["models"]!!.jsonArray.single().jsonObject["current"])
    }

    @Test fun nativeDraftEditsUseSameCreationLedgerAndDismissalRevokesTheDraft() = runBlocking {
        val api = Gateway()
        val tool = fixture(api)
        val draft = result(tool.execute("new_session_draft", args("title" to JsonPrimitive(""))))
        val id = draft["draft_id"]!!.jsonPrimitive.content
        assertEquals("created", result(tool.submitNativeDraft(id, "User title", "Read only"))["status"]!!.jsonPrimitive.content)
        assertEquals("User title", api.returnedTitle)
        assertTrue(tool.createdDraft(id))
        assertEquals(1, api.creates)
        assertEquals(1, submitted.size)
        val another = result(tool.execute("new_session_draft", args("title" to JsonPrimitive(""))))
        val cancelled = another["draft_id"]!!.jsonPrimitive.content
        tool.cancelDraft(cancelled)
        assertEquals("draft_cancelled", reason(tool.execute("create_session", args("draft_id" to JsonPrimitive(cancelled)))))
        assertEquals(1, api.creates)
    }

    @Test fun oversizedNativeDraftTextIsRejectedBeforeAnyCreationAttempt() = runBlocking {
        val api = Gateway()
        val tool = fixture(api)
        val draft = result(tool.execute("new_session_draft", args("title" to JsonPrimitive(""))))
        val id = draft["draft_id"]!!.jsonPrimitive.content
        val tooLong = "x".repeat(VoiceDelegationProtocol.MAX_TEXT + 1)
        assertEquals("invalid_draft", reason(tool.submitNativeDraft(id, "", tooLong)))
        assertEquals(0, api.creates)
        assertTrue(submitted.isEmpty())
        assertEquals("created", result(tool.submitNativeDraft(id, "",
            "x".repeat(VoiceDelegationProtocol.MAX_TEXT)))["status"]!!.jsonPrimitive.content)
        assertEquals(1, api.creates)
        assertEquals(VoiceDelegationProtocol.MAX_TEXT, submitted.single().third.length)
    }

    @Test fun absentExplicitSessionModelIsReportedAsUnknownCurrentModel() = runBlocking {
        val response = result(fixture(Gateway()).execute("list_models", args("session_id" to JsonNull)))
        assertEquals(JsonNull, response["models"]!!.jsonArray.single().jsonObject["current"])
        assertEquals(JsonNull, response["models"]!!.jsonArray.single().jsonObject["current_variant"])
    }

    @Test fun catalogueContinuationBoundsTheWholeEncodedResultIncludingItsEnvelope() = runBlocking {
        val api = Gateway()
        val variants = (0 until 20).associate { index ->
            ("variant_" + index.toString().padStart(2, '0') + "_" + "v".repeat(23)) to JsonObject(emptyMap())
        }
        val inventory = (0 until 60).associate { index ->
            val id = "model_" + index.toString().padStart(3, '0')
            id to ProviderModel(id, "p", "A".repeat(120), variants = variants)
        }
        api.catalog = ProviderCatalogResponse(listOf(ProviderInfo("p", "Provider", models = inventory)),
            connected = listOf("p"))
        val tool = fixture(api)
        var cursor: JsonElement = JsonNull
        val seen = linkedSetOf<String>()
        var pages = 0
        do {
            val encoded = tool.execute("list_models", args("session_id" to JsonNull,
                "limit" to JsonPrimitive(50), "cursor" to cursor))
            assertTrue(encoded.toByteArray(Charsets.UTF_8).size <= VoiceAssistantProtocol.MAX_RESULT)
            val page = result(encoded)
            assertEquals("ok", page["status"]!!.jsonPrimitive.content)
            page["models"]!!.jsonArray.forEach {
                assertTrue(seen.add(it.jsonObject["model_id"]!!.jsonPrimitive.content))
            }
            cursor = page["next_cursor"]!!
            pages++
            assertTrue(pages <= 3)
        } while (cursor != JsonNull)
        assertEquals(2, pages)
        assertEquals(inventory.keys, seen)
    }

    @Test fun failedInitialMessageIsRetainedAtTheCreatedSessionBeforeNavigation() = runBlocking {
        submissionResult = """{"status":"failed","reason":"capacity"}"""
        val api = Gateway()
        val tool = fixture(api)
        val response = result(tool.execute("create_session", args("directory" to JsonPrimitive("/original"),
            "text" to JsonPrimitive("Keep this exact request"))))
        assertEquals("created", response["status"]!!.jsonPrimitive.content)
        assertEquals("message_not_submitted", response["message_error"]!!.jsonPrimitive.content)
        assertTrue(response["draft_text_retained"]!!.jsonPrimitive.boolean)
        assertEquals(listOf("send", "retain", "open"), actionOrder)
        assertEquals(Triple("server-one:ses_created", "Keep this exact request",
            VoiceCreatedMessageRecovery.NOT_SUBMITTED), retained.single())
        assertEquals(1, api.creates)
        assertEquals("creation_already_attempted", reason(tool.execute("create_session",
            args("draft_id" to response["draft_id"]!!, "text" to JsonPrimitive("Do not repeat")))))
        assertEquals(1, submitted.size)
    }

    @Test fun merelyQueuedMessageKeepsItsOnlyCopyUntilExactAdmissionEvidenceExists() = runBlocking {
        submissionResult = """{"status":"queued","admission_attempted":false,"admission_confirmed":false}"""
        val response = result(fixture(Gateway()).execute("create_session",
            args("directory" to JsonPrimitive("/original"), "text" to JsonPrimitive("Do not lose this"))))
        assertEquals(VoiceCreatedMessageRecovery.UNCONFIRMED, retained.single().third)
        assertEquals("message_submission_unconfirmed", response["message_error"]!!.jsonPrimitive.content)
        assertTrue(response["draft_text_retained"]!!.jsonPrimitive.boolean)
        assertEquals(listOf("send", "retain", "open"), actionOrder)
    }

    @Test fun confirmedAdmissionNeedsNoDuplicateComposerDraft() = runBlocking {
        submissionResult = """{"status":"running","admission_attempted":true,"admission_confirmed":true}"""
        val response = result(fixture(Gateway()).execute("create_session",
            args("directory" to JsonPrimitive("/original"), "text" to JsonPrimitive("Run once"))))
        assertTrue(retained.isEmpty())
        assertEquals(JsonNull, response["message_error"])
        assertEquals(JsonNull, response["draft_text_retained"])
        assertEquals(listOf("send", "open"), actionOrder)
    }

    @Test fun cancellationAfterConfirmedCreationRetainsInitialTextWithoutResending() = runBlocking {
        submitCancelled = true
        val api = Gateway()
        val tool = fixture(api)
        var cancelled = false
        try {
            tool.execute("create_session", args("directory" to JsonPrimitive("/original"),
                "text" to JsonPrimitive("Keep after cancellation")))
        } catch (_: CancellationException) { cancelled = true }
        assertTrue(cancelled)
        assertEquals(1, api.creates)
        assertEquals(listOf("send", "retain"), actionOrder)
        assertEquals(Triple("server-one:ses_created", "Keep after cancellation",
            VoiceCreatedMessageRecovery.UNCONFIRMED), retained.single())
    }

    @Test fun supersededVoiceRequestCannotCreateAfterProjectPreflightButNativeActionCan() = runBlocking {
        val api = Gateway()
        val tool = fixture(api)
        var admitted = true
        afterCurrent = { admitted = false }
        val parameters = args("directory" to JsonPrimitive("/original"))
        val refused = withContext(VoiceAdmissionContext { admitted }) {
            tool.execute("create_session", parameters)
        }
        assertEquals("new_input_before_admission", reason(refused))
        assertEquals(0, api.creates)
        afterCurrent = {}
        // This separate native/user action has no retired voice-request context.
        assertEquals("created", result(tool.execute("create_session", parameters))["status"]!!.jsonPrimitive.content)
        assertEquals(1, api.creates)
    }

    @Test fun recoveryClassificationRequiresAdmissionProofAndDoesNotTreatQueuedAsNotSent() {
        assertEquals(VoiceCreatedMessageRecovery.UNCONFIRMED,
            voiceCreatedMessageRecovery("""{"status":"needs_input","admission_attempted":false}""", null))
        assertEquals(VoiceCreatedMessageRecovery.UNCONFIRMED,
            voiceCreatedMessageRecovery("""{"status":"failed","reason":"stale_scope","admission_attempted":true}""", null))
        assertEquals(VoiceCreatedMessageRecovery.NOT_SUBMITTED,
            voiceCreatedMessageRecovery("""{"status":"failed","reason":"new_input_before_admission","admission_attempted":false}""", null))
        assertEquals(VoiceCreatedMessageRecovery.UNCONFIRMED,
            voiceCreatedMessageRecovery("""{"status":"failed","reason":"call_closed"}""", null))
        assertEquals(VoiceCreatedMessageRecovery.UNCONFIRMED, voiceCreatedMessageRecovery("invalid JSON", null))
        assertEquals(VoiceCreatedMessageRecovery.UNCONFIRMED,
            voiceCreatedMessageRecovery("""{"status":{},"reason":{}}""", null))
    }
}
