package dev.minios.ocremote.ui.screens.server

import android.net.Uri
import dev.minios.ocremote.data.api.DecisionChoice
import dev.minios.ocremote.data.api.DecisionInput
import dev.minios.ocremote.data.api.DecisionLevel
import dev.minios.ocremote.data.api.DecisionQuestion
import dev.minios.ocremote.data.api.GENERATION_TEXT_LIMIT
import dev.minios.ocremote.data.api.GENERATION_TOTAL_LIMIT
import dev.minios.ocremote.data.api.GenerateDecisionsRequest
import dev.minios.ocremote.data.api.GenerateDecisionsResult
import dev.minios.ocremote.data.api.GenerateImageRequest
import dev.minios.ocremote.data.api.GenerateTextRequest
import dev.minios.ocremote.data.api.GenerationAsset
import dev.minios.ocremote.data.api.GenerationExport
import dev.minios.ocremote.data.api.GenerationFiles
import dev.minios.ocremote.data.api.GenerationModelRef
import dev.minios.ocremote.data.api.GenerationUsage
import dev.minios.ocremote.data.api.OpenCodeApi
import dev.minios.ocremote.data.api.OpenCodeHttpException
import dev.minios.ocremote.data.api.RequestedModelType
import dev.minios.ocremote.data.api.ServerConnection
import dev.minios.ocremote.data.api.TypedModel
import dev.minios.ocremote.data.api.apiFailureAvailability
import dev.minios.ocremote.data.api.generationCopyText
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.logging.AppLogger as Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*

internal enum class GenerationMode(val modelType: RequestedModelType?) {
    TEXT(RequestedModelType.CHAT), IMAGE(RequestedModelType.IMAGE), DECISIONS(RequestedModelType.DECISION), CONTEXT(null),
}
internal enum class DecisionInputKind { TEXT, JSON }
internal enum class GenerationModelSource { DEFAULT, CATALOG, EXPLICIT }
internal enum class QuestionKind { PREDICATE, CHOICE, SCORE }
internal data class ChoiceDraft(val boolean: Boolean = false, val value: String = "", val description: String = "")
internal data class LevelDraft(val label: String = "", val description: String = "")
internal data class GenerationContextRequest(val question: String, val identity: Any?)
internal data class GenerationContextResult(val request: GenerationContextRequest, val durationMillis: Long)
internal data class QuestionDraft(
    val name: String, val instructions: String = "", val kind: QuestionKind = QuestionKind.PREDICATE,
    val choices: List<ChoiceDraft> = listOf(ChoiceDraft()), val levels: List<LevelDraft> = listOf(LevelDraft()),
)

internal enum class GenerationRunStatus { RUNNING, COMPLETED, STOPPED }

internal data class GenerationUiState(
    val visible: Boolean = false, val mode: GenerationMode = GenerationMode.TEXT,
    val prompt: String = "", val inputKind: DecisionInputKind = DecisionInputKind.TEXT,
    val questions: List<QuestionDraft> = listOf(QuestionDraft("question1")),
    val count: String = "", val aspect: String = "", val resolution: String = "",
    val models: List<TypedModel> = emptyList(), val selectedModel: String? = null, val variant: String? = null,
    val modelSource: GenerationModelSource = if (mode == GenerationMode.TEXT) GenerationModelSource.DEFAULT else GenerationModelSource.EXPLICIT,
    val explicitProvider: String = "", val explicitModel: String = "", val explicitVariant: String = "",
    val catalogLoaded: Boolean = false, val catalogBusy: Boolean = false, val busy: Boolean = false,
    val runStatus: GenerationRunStatus? = null,
    val availability: FeatureAvailability = FeatureAvailability.UNKNOWN, val error: Boolean = false,
    val invalidInput: Boolean = false, val errorKind: String? = null,
    val attachments: List<GenerationAsset> = emptyList(),
    val text: String? = null, val images: List<GenerationAsset> = emptyList(),
    val decisions: GenerateDecisionsResult? = null, val imageCost: Double? = null,
    val imageTokens: GenerationUsage? = null, val imageNative: JsonObject? = null,
    val saved: Boolean = false,
    val copyTooLarge: Boolean = false,
    val exporting: Boolean = false,
    val contextRequest: GenerationContextRequest? = null,
    val contextResult: GenerationContextResult? = null,
    val contextRequestFailed: Boolean = false,
)
internal data class GenerationImportTicket(val generation: Long, val revision: Long, val mode: GenerationMode)

/** Ephemeral results only: no EventReducer, prompt, inbox or session mutation dependencies. */
internal class GenerationController(
    private val scope: CoroutineScope, private val api: OpenCodeApi, private val conn: ServerConnection,
    private val files: GenerationFiles, private val connected: () -> Boolean,
    private val configurationRevision: () -> Long = { 0L }, private val sessionId: String? = null,
    private val contextIdentity: () -> Any? = { sessionId },
    private val sessionPrompt: (String) -> String = { it },
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val canOpen: () -> Boolean = { false },
) {
    private val _state = MutableStateFlow(GenerationUiState(mode = if (sessionId == null) GenerationMode.TEXT else GenerationMode.CONTEXT))
    val state = _state.asStateFlow()
    private var generation = 0L
    private var catalogGeneration = 0L
    private var job: Job? = null
    private var catalogJob: Job? = null
    private var catalogRevision: Long? = null
    private val drafts = mutableMapOf<GenerationMode, GenerationUiState>()
    private val assets = files.owner()
    private var pendingExport: GenerationExport? = null
    private var exportJob: Job? = null
    private var exportGeneration = 0L

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            cancelExport()
            assets.close()
        }
    }

    fun open() {
        if (!_state.value.visible && !canOpen()) return
        _state.update { it.copy(visible = true) }
        if (sessionId == null) refreshModels()
    }
    fun close() { cancel(); cancelCatalog(); cancelExport(); _state.update { it.copy(visible = false, runStatus = null) } }
    fun cancel() {
        generation++; job?.cancel(); job = null
        exportGeneration++; exportJob?.cancel(); exportJob = null
        _state.update {
            it.copy(
                busy = false,
                exporting = false,
                runStatus = if (it.runStatus == GenerationRunStatus.RUNNING) GenerationRunStatus.STOPPED else it.runStatus,
            )
        }
    }
    private fun cancelCatalog() { catalogGeneration++; catalogJob?.cancel(); _state.update { it.copy(catalogBusy = false) } }
    fun connectionChanged(available: Boolean) {
        if (!available) { cancel(); cancelCatalog() }
        else if (_state.value.visible && sessionId == null) refreshModels()
    }
    fun contextChanged() { cancel() }
    fun catalogChanged() { if (_state.value.visible && sessionId == null) refreshModels() }

    fun setMode(mode: GenerationMode) {
        if (!_state.value.visible) return
        if (sessionId != null || mode == GenerationMode.CONTEXT || mode == _state.value.mode) return
        cancel(); cancelCatalog()
        drafts[_state.value.mode] = _state.value
        _state.value = (drafts.remove(mode) ?: GenerationUiState(mode = mode)).copy(visible = true,
            models = emptyList(), catalogLoaded = false, error = false, availability = FeatureAvailability.UNKNOWN, runStatus = null)
        refreshModels()
    }

    fun edit(transform: (GenerationUiState) -> GenerationUiState) {
        if (!_state.value.busy) {
            val previous = _state.value.attachments + _state.value.images
            _state.update { transform(it).copy(invalidInput = false, saved = false) }
            releaseUnused(previous)
        }
    }
    fun setPrompt(value: String) { if (value.length <= GENERATION_TEXT_LIMIT) edit { it.copy(prompt = value) } }
    fun selectModel(id: String?) {
        if (id == null || _state.value.models.any { it.generationKey == id && it.enabled }) edit {
            it.copy(selectedModel = id, variant = null, modelSource = if (id == null) GenerationModelSource.DEFAULT else GenerationModelSource.CATALOG)
        }
    }
    fun updateQuestion(index: Int, transform: (QuestionDraft) -> QuestionDraft) = edit { state ->
        state.copy(questions = state.questions.mapIndexed { i, question -> if (i == index) transform(question) else question })
    }
    fun addQuestion() = edit { state ->
        if (state.questions.size >= 32) state else {
            val name = generateSequence(1) { it + 1 }.map { "question$it" }.first { candidate -> state.questions.none { it.name == candidate } }
            state.copy(questions = state.questions + QuestionDraft(name))
        }
    }

    fun refreshModels() {
        if (!_state.value.visible || !connected() || sessionId != null) return
        cancelCatalog()
        val type = _state.value.mode.modelType ?: return
        val token = ++catalogGeneration
        val revision = configurationRevision()
        _state.update { it.copy(catalogBusy = true, catalogLoaded = false, error = false, models = emptyList()) }
        catalogJob = scope.launch {
            try {
                // This endpoint defaults to process.cwd(), NOT global.config used by generate.
                // These are type-filtered suggestions only; explicit references bypass discovery.
                val models = api.typedModels(conn, setOf(type), directory = null).filter { it.type == type.value }
                ensureActive()
                if (token != catalogGeneration || revision != configurationRevision() || !connected()) return@launch
                catalogRevision = revision
                _state.update { state -> state.copy(models = models, catalogLoaded = true,
                    availability = FeatureAvailability.AVAILABLE) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (token == catalogGeneration && revision == configurationRevision()) failure(e) }
            finally { if (token == catalogGeneration) _state.update { it.copy(catalogBusy = false) } }
        }
    }

    fun prepareImport(): GenerationImportTicket? = _state.value.takeIf {
        it.visible && !it.busy && it.mode in setOf(GenerationMode.IMAGE, GenerationMode.DECISIONS)
    }?.let { GenerationImportTicket(generation, configurationRevision(), it.mode) }

    fun import(uri: Uri, ticket: GenerationImportTicket) {
        if (!validTicket(ticket) || _state.value.attachments.size >= 8) return
        operation(requireConnection = false) { current ->
            val asset = files.import(assets, uri, ticket.mode == GenerationMode.IMAGE)
            if (!current()) { assets.release(asset.file); return@operation }
            if (_state.value.attachments.sumOf { it.bytes } + asset.bytes > GENERATION_TOTAL_LIMIT) {
                assets.release(asset.file); error("Attachment total exceeds limit")
            }
            _state.update { it.copy(attachments = it.attachments + asset) }
        }
    }
    private fun validTicket(ticket: GenerationImportTicket) = ticket.generation == generation &&
        ticket.revision == configurationRevision() && ticket.mode == _state.value.mode && _state.value.visible && !_state.value.busy

    fun prepareImageExport(asset: GenerationAsset): GenerationExport? = prepareExport {
        require(asset in _state.value.images)
        GenerationExport.Image(asset, assets.pin(asset.file))
    }

    fun prepareTextExport(): GenerationExport? = prepareExport { GenerationExport.Text(requireNotNull(_state.value.text)) }

    private fun prepareExport(create: () -> GenerationExport): GenerationExport? {
        if (!_state.value.visible || _state.value.busy || _state.value.exporting) return null
        cancelExport()
        return try { create().also { pendingExport = it } }
        catch (e: Exception) { failure(e); null }
    }

    fun cancelExport() { pendingExport?.close(); pendingExport = null }

    fun completeExport(destination: Uri?) {
        val snapshot = pendingExport ?: return
        pendingExport = null
        if (destination == null) { snapshot.close(); return }
        val token = ++exportGeneration
        _state.update { it.copy(exporting = true, saved = false) }
        val transfer = scope.launch {
            try {
                files.save(snapshot, destination)
                if (token == exportGeneration && _state.value.visible) _state.update { it.copy(saved = true) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (token == exportGeneration && _state.value.visible) failure(e) }
            finally { if (token == exportGeneration) _state.update { it.copy(exporting = false) } }
        }
        exportJob = transfer
        transfer.invokeOnCompletion { snapshot.close() }
    }

    fun copyText(copy: (String) -> Unit) {
        val text = _state.value.text ?: return
        val complete = try { generationCopyText(text) }
        catch (e: IllegalArgumentException) { _state.update { it.copy(copyTooLarge = true) }; return }
        try {
            copy(complete)
            _state.update { it.copy(copyTooLarge = false) }
        } catch (e: Exception) { failure(e) }
    }

    fun retainForSharing(asset: GenerationAsset): Boolean = try {
        require(asset in _state.value.images)
        assets.retainForSharing(asset.file)
        true
    } catch (e: Exception) { failure(e); false }

    private fun releaseUnused(previous: List<GenerationAsset>) {
        val retained = (_state.value.attachments + _state.value.images + drafts.values.flatMap { it.attachments + it.images })
            .map { it.file }.toSet()
        previous.filter { it.file !in retained }.forEach { assets.release(it.file) }
    }

    fun generate() {
        val snapshot = _state.value
        if (!snapshot.visible || snapshot.busy || !connected()) return
        if (snapshot.mode != GenerationMode.CONTEXT && snapshot.modelSource == GenerationModelSource.CATALOG &&
            (catalogRevision != configurationRevision() || !snapshot.catalogLoaded)) {
            refreshModels(); return
        }
        val contextRequest = if (snapshot.mode == GenerationMode.CONTEXT) {
            GenerationContextRequest(snapshot.prompt, contextIdentity())
        } else null
        operation(isGeneration = true, contextRequest = contextRequest) { current ->
            try {
                val model = if (snapshot.mode == GenerationMode.CONTEXT) null else generationModelReference(snapshot)
                when (snapshot.mode) {
                    GenerationMode.TEXT -> {
                        val result = api.generateText(conn, GenerateTextRequest(snapshot.prompt, model), current)
                        if (current()) _state.update { it.copy(text = result, copyTooLarge = false) }
                    }
                    GenerationMode.CONTEXT -> {
                        val started = monotonicNanos()
                        val result = api.generateSessionText(conn, requireNotNull(sessionId), sessionPrompt(snapshot.prompt), current)
                        ensureActive()
                        if (current()) _state.update { it.copy(text = result, copyTooLarge = false,
                            contextResult = GenerationContextResult(requireNotNull(contextRequest),
                                ((monotonicNanos() - started) / 1_000_000).coerceAtLeast(0))) }
                    }
                    GenerationMode.IMAGE -> {
                        requireNotNull(model)
                        val count = snapshot.count.takeIf { it.isNotBlank() }?.let { requireNotNull(it.toIntOrNull()) }
                        require(count == null || count in 1..8)
                        val aspect = snapshot.aspect.ifBlank { null }
                        require(aspect == null || Regex("^\\d+(?:\\.\\d+)?:\\d+(?:\\.\\d+)?$").matches(aspect))
                        val references = snapshot.attachments.map { files.encode(it) }
                        ensureCurrent(current)
                        val result = api.generateImage(conn, GenerateImageRequest(model, snapshot.prompt,
                            references.ifEmpty { null }, count, aspect, snapshot.resolution.ifBlank { null }), current)
                        ensureCurrent(current)
                        val images = files.cache(assets, result.images)
                        if (current()) {
                            val previous = _state.value.images
                            _state.update { it.copy(images = images,
                                imageCost = result.cost, imageTokens = result.tokens, imageNative = result.native) }
                            releaseUnused(previous)
                        } else images.forEach { assets.release(it.file) }
                    }
                    GenerationMode.DECISIONS -> {
                        requireNotNull(model)
                        val input = mutableListOf<DecisionInput>()
                        input += if (snapshot.inputKind == DecisionInputKind.TEXT) DecisionInput.Text(snapshot.prompt)
                            else DecisionInput.JsonValue(parseDecisionJson(snapshot.prompt))
                        snapshot.attachments.forEach { asset -> files.encode(asset).let { input += DecisionInput.File(it.data, it.mime, it.name) } }
                        val questions = buildDecisionQuestions(snapshot.questions)
                        ensureCurrent(current)
                        val result = api.generateDecisions(conn, GenerateDecisionsRequest(model, input, questions), current)
                        if (current()) _state.update { it.copy(decisions = result) }
                    }
                }
            } catch (e: IllegalArgumentException) {
                Log.e("Generation", "Invalid generation input or response", IllegalArgumentException(e.javaClass.simpleName))
                if (current()) _state.update { it.copy(invalidInput = true,
                    contextRequestFailed = snapshot.mode == GenerationMode.CONTEXT) }
            }
        }
    }

    private fun operation(
        requireConnection: Boolean = true,
        isGeneration: Boolean = false,
        contextRequest: GenerationContextRequest? = null,
        block: suspend CoroutineScope.(current: () -> Boolean) -> Unit,
    ): Job? {
        if (_state.value.busy || !_state.value.visible || (requireConnection && !connected())) return null
        val token = ++generation
        val revision = configurationRevision()
        val identity = if (contextRequest != null) contextRequest.identity else contextIdentity()
        fun current() = token == generation && revision == configurationRevision() && identity == contextIdentity() &&
            (!requireConnection || connected()) && _state.value.visible
        _state.update { it.copy(busy = true, error = false, invalidInput = false, saved = false, errorKind = null,
            runStatus = if (isGeneration) GenerationRunStatus.RUNNING else null,
            contextRequest = contextRequest ?: it.contextRequest,
            contextRequestFailed = if (contextRequest != null) false else it.contextRequestFailed) }
        job = scope.launch {
            var completed = false
            var failed = false
            try {
                if (current()) {
                    block(::current)
                    completed = current() && !_state.value.invalidInput
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                if (current()) failure(e, contextRequestFailed = contextRequest != null)
            } finally {
                if (token == generation) _state.update {
                    it.copy(busy = false, runStatus = when {
                        !isGeneration || failed || it.invalidInput -> null
                        completed -> GenerationRunStatus.COMPLETED
                        else -> GenerationRunStatus.STOPPED
                    })
                }
            }
        }
        return job
    }
    private fun failure(e: Exception, contextRequestFailed: Boolean = false) {
        Log.e("Generation", "Generation operation failed", IllegalStateException(e.javaClass.simpleName))
        val availability = if (e is OpenCodeHttpException && e.kind in setOf("ModelNotFoundError", "ProviderNotFoundError",
                "UnsupportedModelError", "InvalidRequestError", "ProviderRequestError")) FeatureAvailability.UNKNOWN
            else apiFailureAvailability(e) ?: FeatureAvailability.UNKNOWN
        _state.update { it.copy(error = true, availability = availability, contextRequestFailed = contextRequestFailed,
            errorKind = (e as? OpenCodeHttpException)?.kind?.take(128)) }
    }
    private fun ensureCurrent(current: () -> Boolean) { if (!current()) throw CancellationException("Generation scope changed") }

    // Uses the facade's injected Json parser with bounded nesting, not an ad-hoc Json instance.
    private fun parseDecisionJson(text: String): JsonElement = api.parseGenerationJson(text)
}

internal fun buildDecisionQuestions(drafts: List<QuestionDraft>): List<DecisionQuestion> {
    require(drafts.size in 1..32 && drafts.map { it.name }.toSet().size == drafts.size)
    return drafts.map { draft ->
        require(draft.name.isNotBlank() && draft.name.length <= 256 && draft.instructions.length <= GENERATION_TEXT_LIMIT)
        when (draft.kind) {
            QuestionKind.PREDICATE -> DecisionQuestion.Predicate(draft.name, draft.instructions)
            QuestionKind.CHOICE -> {
                require(draft.choices.size in 1..64)
                val choices = draft.choices.map {
                    val value = if (it.boolean) JsonPrimitive(requireNotNull(it.value.toBooleanStrictOrNull())) else JsonPrimitive(it.value)
                    DecisionChoice(value, it.description.ifEmpty { null })
                }
                require(choices.map { it.value }.toSet().size == choices.size)
                DecisionQuestion.Choice(draft.name, draft.instructions, choices)
            }
            QuestionKind.SCORE -> {
                require(draft.levels.size in 1..64 && draft.levels.all { it.label.isNotBlank() })
                DecisionQuestion.Score(draft.name, draft.instructions, draft.levels.map { DecisionLevel(it.label, it.description.ifEmpty { null }) })
            }
        }
    }
}

internal val TypedModel.generationKey: String get() = "$providerId/$id"

internal fun generationModelReference(state: GenerationUiState): GenerationModelRef? = when (state.modelSource) {
    GenerationModelSource.DEFAULT -> { require(state.mode == GenerationMode.TEXT); null }
    GenerationModelSource.CATALOG -> {
        val model = requireNotNull(state.models.firstOrNull { it.generationKey == state.selectedModel && it.enabled })
        require(state.variant == null || model.variants.any { it.id == state.variant })
        GenerationModelRef(model.id, model.providerId, state.variant)
    }
    GenerationModelSource.EXPLICIT -> {
        val provider = state.explicitProvider.trim()
        val model = state.explicitModel.trim()
        val variant = state.explicitVariant.trim().ifEmpty { null }
        require(provider.isNotEmpty() && provider.length <= 512 && model.isNotEmpty() && model.length <= 512)
        require(variant == null || variant.length <= 256)
        GenerationModelRef(model, provider, variant)
    }
}
