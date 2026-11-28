package dev.minios.ocremote.ui.screens.server

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RefreshCw
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.DecisionAnswer
import dev.minios.ocremote.data.api.GenerationAsset
import dev.minios.ocremote.data.api.GenerationExport
import dev.minios.ocremote.data.api.GenerationUsage
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.ui.components.ApiFeatureMessage
import dev.minios.ocremote.ui.components.ActivityIndicatorLine
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialogLayout
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.LoadingLine
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import kotlinx.serialization.json.JsonObject

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GenerationDialog(state: GenerationUiState, controller: GenerationController, connected: Boolean) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var importTicket by remember { mutableStateOf<GenerationImportTicket?>(null) }
    var localError by remember { mutableStateOf(false) }
    var resultPage by remember(state.text) { mutableIntStateOf(0) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val ticket = importTicket
        importTicket = null
        if (uri != null && ticket != null) controller.import(uri, ticket)
    }
    // A snapshot survives the external SAF activity; later generation never changes its source.
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data?.takeIf { result.resultCode == android.app.Activity.RESULT_OK }
        controller.completeExport(uri)
    }
    fun export(snapshot: GenerationExport?) {
        if (snapshot == null) return
        try {
            saver.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(snapshot.mime).putExtra(Intent.EXTRA_TITLE, snapshot.name))
        } catch (e: Exception) {
            dev.minios.ocremote.logging.AppLogger.e("Generation", "Cannot open export destination picker", IllegalStateException(e.javaClass.simpleName))
            controller.cancelExport()
            localError = true
        }
    }
    fun share(asset: GenerationAsset) {
        try {
            if (!controller.retainForSharing(asset)) return
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", asset.file, asset.name)
            val send = Intent(Intent.ACTION_SEND).setType(asset.mime).putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            send.clipData = android.content.ClipData.newUri(context.contentResolver, asset.name, uri)
            context.startActivity(Intent.createChooser(send, null))
        } catch (e: Exception) {
            dev.minios.ocremote.logging.AppLogger.e("Generation", "Cannot share generated image", IllegalStateException(e.javaClass.simpleName))
            localError = true
        }
    }
    val desktop = LocalSettingsDesktopLayout.current
    val canRefresh = connected && !state.catalogBusy && !state.busy
    val runActions: @Composable () -> Unit = {
        AppPrimaryButton(controller::generate, enabled = connected && !state.busy &&
            (state.mode == GenerationMode.CONTEXT || state.modelSource != GenerationModelSource.CATALOG ||
                (state.catalogLoaded && state.models.any { it.generationKey == state.selectedModel && it.enabled }))) {
            Text(stringResource(R.string.generation_run))
        }
        if (state.busy || state.exporting) AppSecondaryButton(controller::cancel) { Text(stringResource(R.string.cancel)) }
    }
    AppSettingsDialogLayout(
        title = stringResource(if (state.mode == GenerationMode.CONTEXT) R.string.generation_context else R.string.generation_title),
        onDismissRequest = controller::close,
        modalClose = controller::close,
        actions = if (desktop) null else {
            {
                if (state.mode != GenerationMode.CONTEXT) {
                    IconButton(onClick = controller::refreshModels, enabled = canRefresh) {
                        Icon(Lucide.RefreshCw, stringResource(R.string.usage_refresh))
                    }
                }
                runActions()
            }
        },
    ) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text(stringResource(if (state.mode == GenerationMode.CONTEXT) R.string.generation_context_hint else R.string.generation_scope_hint),
                    style = MaterialTheme.typography.bodySmall)
                if (!connected) Text(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
                if (state.mode != GenerationMode.CONTEXT) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(GenerationMode.TEXT, GenerationMode.IMAGE, GenerationMode.DECISIONS).forEach { mode ->
                        GenerationChip(state.mode == mode, { controller.setMode(mode) }, label = { Text(stringResource(modeLabel(mode))) })
                    }
                }
            }
            if (state.mode != GenerationMode.CONTEXT) {
                item {
                    Text(stringResource(R.string.generation_model_type, state.mode.modelType!!.value), style = MaterialTheme.typography.labelMedium)
                    Text(stringResource(R.string.generation_catalog_scope), style = MaterialTheme.typography.bodySmall)
                    if (state.catalogBusy) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
                    if (desktop) AppSecondaryButton(controller::refreshModels, enabled = canRefresh) {
                        Text(stringResource(R.string.usage_refresh))
                    }
                    if (state.catalogLoaded && state.models.none { it.enabled }) Text(stringResource(R.string.generation_catalog_empty))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (state.mode == GenerationMode.TEXT) GenerationChip(
                            state.modelSource == GenerationModelSource.DEFAULT,
                            { controller.edit { it.copy(modelSource = GenerationModelSource.DEFAULT) } }, !state.busy,
                            label = { Text(stringResource(R.string.generation_default)) })
                        GenerationChip(state.modelSource == GenerationModelSource.CATALOG,
                            { controller.edit { it.copy(modelSource = GenerationModelSource.CATALOG) } }, !state.busy,
                            label = { Text(stringResource(R.string.generation_catalog_suggestions)) })
                        GenerationChip(state.modelSource == GenerationModelSource.EXPLICIT,
                            { controller.edit { it.copy(modelSource = GenerationModelSource.EXPLICIT) } }, !state.busy,
                            label = { Text(stringResource(R.string.generation_explicit_ref)) })
                    }
                    if (state.modelSource == GenerationModelSource.EXPLICIT) {
                        Text(stringResource(R.string.generation_explicit_hint), style = MaterialTheme.typography.bodySmall)
                        GenerationField(state.explicitProvider, R.string.generation_provider_id, !state.busy) { value ->
                            if (value.length <= 512) controller.edit { it.copy(explicitProvider = value) }
                        }
                        GenerationField(state.explicitModel, R.string.generation_model_id, !state.busy) { value ->
                            if (value.length <= 512) controller.edit { it.copy(explicitModel = value) }
                        }
                        GenerationField(state.explicitVariant, R.string.generation_variant_id, !state.busy) { value ->
                            if (value.length <= 256) controller.edit { it.copy(explicitVariant = value) }
                        }
                    }
                    if (state.modelSource == GenerationModelSource.CATALOG) {
                        GenerationSelector(
                            selected = state.models.firstOrNull { it.generationKey == state.selectedModel }?.let { "${it.name} · ${it.providerId}" }
                                ?: stringResource(R.string.generation_select_model),
                            enabled = !state.busy && state.catalogLoaded,
                            options = state.models.filter { it.enabled }.map { it.generationKey to "${it.name} · ${it.providerId} · ${it.status}" },
                            onSelect = controller::selectModel,
                        )
                        val model = state.models.firstOrNull { it.generationKey == state.selectedModel }
                        if (model != null && model.variants.isNotEmpty()) GenerationSelector(
                            selected = state.variant ?: stringResource(R.string.chat_default_variant), enabled = !state.busy,
                            options = listOf(null to stringResource(R.string.chat_default_variant)) + model.variants.map { it.id to it.id },
                            onSelect = { value -> controller.edit { it.copy(variant = value) } },
                        )
                    }
                }
            }
            if (state.mode == GenerationMode.DECISIONS) item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DecisionInputKind.entries.forEach { kind ->
                        GenerationChip(state.inputKind == kind, { controller.edit { it.copy(inputKind = kind) } }, enabled = !state.busy,
                            label = { Text(stringResource(if (kind == DecisionInputKind.TEXT) R.string.generation_text else R.string.generation_json)) })
                    }
                }
            }
            item {
                OutlinedTextField(state.prompt, controller::setPrompt, Modifier.fillMaxWidth(), enabled = !state.busy,
                    label = { Text(stringResource(if (state.mode == GenerationMode.DECISIONS) R.string.generation_evidence else R.string.generation_prompt)) },
                    minLines = 2, maxLines = 6)
            }
            if (state.mode == GenerationMode.IMAGE) {
                item {
                    GenerationField(state.count, R.string.generation_count, !state.busy) { value ->
                        if (value.length <= 2) controller.edit { it.copy(count = value) }
                    }
                    GenerationField(state.aspect, R.string.generation_aspect, !state.busy) { value ->
                        if (value.length <= 64) controller.edit { it.copy(aspect = value) }
                    }
                    GenerationField(state.resolution, R.string.generation_resolution, !state.busy) { value ->
                        if (value.length <= 128) controller.edit { it.copy(resolution = value) }
                    }
                }
            }
            if (state.mode == GenerationMode.IMAGE || state.mode == GenerationMode.DECISIONS) {
                item {
                    Text(stringResource(R.string.generation_attachment_limits), style = MaterialTheme.typography.bodySmall)
                    AppSecondaryButton(onClick = {
                        importTicket = controller.prepareImport()
                        if (importTicket != null) picker.launch(arrayOf(if (state.mode == GenerationMode.IMAGE) "image/*" else "*/*"))
                    }, enabled = !state.busy && state.attachments.size < 8) {
                        Text(stringResource(if (state.mode == GenerationMode.IMAGE) R.string.generation_reference else R.string.generation_attach_file))
                    }
                }
                itemsIndexed(state.attachments) { index, asset ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (state.mode == GenerationMode.IMAGE) AsyncImage(
                            model = ImageRequest.Builder(context).data(asset.file).size(128).build(),
                            contentDescription = null, modifier = Modifier.size(56.dp).padding(end = 8.dp))
                        Text("${index + 1}. ${asset.name} · ${asset.mime} · ${asset.bytes / 1024} KiB", Modifier.weight(1f), maxLines = 3)
                        TextButton(enabled = !state.busy, onClick = { controller.edit { it.copy(attachments = it.attachments.filterIndexed { i, _ -> i != index }) } }) {
                            Text(stringResource(R.string.generation_remove))
                        }
                    }
                }
            }
            if (state.mode == GenerationMode.DECISIONS) {
                itemsIndexed(state.questions) { index, question ->
                    QuestionEditor(question, index, !state.busy,
                        onChange = { value -> controller.updateQuestion(index) { value } },
                        onRemove = { controller.edit { it.copy(questions = it.questions.filterIndexed { i, _ -> i != index }) } })
                    HorizontalDivider()
                }
                item { AppSecondaryButton(controller::addQuestion, enabled = !state.busy && state.questions.size < 32) { Text(stringResource(R.string.generation_add_question)) } }
            }
            item(key = "generation-actions") {
                if (desktop) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { runActions() }
                if (state.runStatus == GenerationRunStatus.RUNNING) ActivityIndicatorLine()
                else if (state.busy || state.exporting) LoadingLine()
                Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                    when (state.runStatus) {
                        GenerationRunStatus.RUNNING -> Text(stringResource(R.string.generation_running))
                        GenerationRunStatus.COMPLETED -> Text(stringResource(R.string.generation_completed))
                        GenerationRunStatus.STOPPED -> Text(stringResource(R.string.generation_cancelled))
                        null -> Unit
                    }
                    if (state.invalidInput) Text(stringResource(R.string.generation_invalid), color = MaterialTheme.colorScheme.error)
                    if (state.error) {
                        if (state.availability == FeatureAvailability.UNKNOWN) Text(stringResource(R.string.generation_error), color = MaterialTheme.colorScheme.error)
                        else ApiFeatureMessage(state.availability)
                        state.errorKind?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                    if (localError) Text(stringResource(R.string.generation_error), color = MaterialTheme.colorScheme.error)
                    if (state.saved) Text(stringResource(R.string.generation_saved))
                }
            }
            if (state.mode in setOf(GenerationMode.TEXT, GenerationMode.CONTEXT)) state.text?.let { result ->
                item {
                    Text(stringResource(R.string.generation_result), style = MaterialTheme.typography.titleMedium)
                    val pages = ((result.length + 8191) / 8192).coerceAtLeast(1)
                    val page = resultPage.coerceIn(0, pages - 1)
                    val preview = result.substring(page * 8192, minOf((page + 1) * 8192, result.length))
                    SelectionContainer { Text(preview) }
                    FlowRow {
                        TextButton(onClick = { resultPage-- }, enabled = page > 0) { Text(stringResource(R.string.workspace_previous_page)) }
                        Text("${page + 1} / $pages", Modifier.padding(12.dp))
                        TextButton(onClick = { resultPage++ }, enabled = page + 1 < pages) { Text(stringResource(R.string.workspace_next_page)) }
                        TextButton(onClick = { controller.copyText { clipboard.setText(AnnotatedString(it)) } }) { Text(stringResource(R.string.generation_copy_complete)) }
                        TextButton(onClick = { export(controller.prepareTextExport()) },
                            enabled = !state.busy && !state.exporting) { Text(stringResource(R.string.generation_export_text)) }
                    }
                    if (state.copyTooLarge) Text(stringResource(R.string.generation_copy_limit), color = MaterialTheme.colorScheme.error)
                }
            }
            if (state.mode == GenerationMode.IMAGE) {
                itemsIndexed(state.images) { _, asset ->
                    AsyncImage(model = ImageRequest.Builder(context).data(asset.file).size(1024).build(),
                        contentDescription = asset.name, modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp, max = 320.dp))
                    FlowRow {
                        AppSecondaryButton(onClick = { export(controller.prepareImageExport(asset)) },
                            enabled = !state.busy && !state.exporting) { Text(stringResource(R.string.generation_save)) }
                        AppSecondaryButton(onClick = { share(asset) }) { Text(stringResource(R.string.workspace_share_file)) }
                    }
                }
                item { GenerationMetadata(state.imageCost, state.imageTokens, state.imageNative) }
            }
            if (state.mode == GenerationMode.DECISIONS) state.decisions?.let { result ->
                itemsIndexed(result.answers) { _, answer -> DecisionResult(answer) }
                item { GenerationMetadata(result.cost, result.tokens, result.native) }
            }
            if (state.text != null || state.images.isNotEmpty() || state.decisions != null) item {
                AppSecondaryButton(onClick = { controller.edit { it.copy(text = null, images = emptyList(), decisions = null,
                    imageCost = null, imageTokens = null, imageNative = null, copyTooLarge = false) } }, enabled = !state.busy) {
                    Text(stringResource(R.string.generation_clear_result))
                }
            }
        }
    }
}

@Composable
private fun GenerationSelector(selected: String, enabled: Boolean, options: List<Pair<String?, String>>, onSelect: (String?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        AppSecondaryButton(onClick = { expanded = true }, enabled = enabled) { Text(selected) }
        dev.minios.ocremote.ui.components.AppDropdownMenu(expanded, { expanded = false }) {
            options.forEach { (id, label) ->
                dev.minios.ocremote.ui.components.AppDropdownMenuItem(text = { Text(label) }, onClick = { expanded = false; onSelect(id) })
            }
        }
    }
}

@Composable
private fun GenerationField(value: String, label: Int, enabled: Boolean, onChange: (String) -> Unit) {
    OutlinedTextField(value, { if (it.length <= 4096) onChange(it) }, Modifier.fillMaxWidth(), enabled = enabled,
        label = { Text(stringResource(label)) }, singleLine = true)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuestionEditor(question: QuestionDraft, index: Int, enabled: Boolean, onChange: (QuestionDraft) -> Unit, onRemove: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.generation_question, index + 1), style = MaterialTheme.typography.titleSmall)
        GenerationField(question.name, R.string.generation_name, enabled) { if (it.length <= 256) onChange(question.copy(name = it)) }
        GenerationField(question.instructions, R.string.generation_instructions, enabled) { onChange(question.copy(instructions = it)) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            QuestionKind.entries.forEach { kind ->
                GenerationChip(question.kind == kind, { onChange(question.copy(kind = kind)) }, enabled = enabled,
                    label = { Text(stringResource(questionLabel(kind))) })
            }
        }
        if (question.kind == QuestionKind.CHOICE) {
            question.choices.forEachIndexed { i, choice ->
                fun change(value: ChoiceDraft) = onChange(question.copy(choices = question.choices.mapIndexed { j, old -> if (i == j) value else old }))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    GenerationChip(!choice.boolean, { change(choice.copy(boolean = false)) }, enabled = enabled, label = { Text(stringResource(R.string.generation_string)) })
                    GenerationChip(choice.boolean, { change(choice.copy(boolean = true, value = "true")) }, enabled = enabled, label = { Text(stringResource(R.string.generation_boolean)) })
                }
                if (choice.boolean) GenerationSelector(choice.value, enabled, listOf("true" to "true", "false" to "false")) { change(choice.copy(value = it!!)) }
                else GenerationField(choice.value, R.string.generation_choice_value, enabled) { change(choice.copy(value = it)) }
                GenerationField(choice.description, R.string.generation_description_field, enabled) { change(choice.copy(description = it)) }
                TextButton(onClick = { onChange(question.copy(choices = question.choices.filterIndexed { j, _ -> j != i })) }, enabled = enabled) { Text(stringResource(R.string.generation_remove)) }
            }
            AppSecondaryButton(onClick = { onChange(question.copy(choices = question.choices + ChoiceDraft())) }, enabled = enabled && question.choices.size < 64) { Text(stringResource(R.string.generation_add_choice)) }
        }
        if (question.kind == QuestionKind.SCORE) {
            Text(stringResource(R.string.generation_levels_hint), style = MaterialTheme.typography.bodySmall)
            question.levels.forEachIndexed { i, level ->
                fun change(value: LevelDraft) = onChange(question.copy(levels = question.levels.mapIndexed { j, old -> if (i == j) value else old }))
                Text("${i}", style = MaterialTheme.typography.labelMedium)
                GenerationField(level.label, R.string.generation_level, enabled) { change(level.copy(label = it)) }
                GenerationField(level.description, R.string.generation_description_field, enabled) { change(level.copy(description = it)) }
                FlowRow {
                    TextButton(onClick = { onChange(question.copy(levels = question.levels.toMutableList().apply { add(i - 1, removeAt(i)) })) }, enabled = enabled && i > 0) { Text(stringResource(R.string.generation_move_up)) }
                    TextButton(onClick = { onChange(question.copy(levels = question.levels.toMutableList().apply { add(i + 1, removeAt(i)) })) }, enabled = enabled && i + 1 < question.levels.size) { Text(stringResource(R.string.generation_move_down)) }
                    TextButton(onClick = { onChange(question.copy(levels = question.levels.filterIndexed { j, _ -> j != i })) }, enabled = enabled) { Text(stringResource(R.string.generation_remove)) }
                }
            }
            AppSecondaryButton(onClick = { onChange(question.copy(levels = question.levels + LevelDraft())) }, enabled = enabled && question.levels.size < 64) { Text(stringResource(R.string.generation_add_level)) }
        }
        TextButton(onClick = onRemove, enabled = enabled) { Text(stringResource(R.string.generation_remove_question)) }
    }
}

@Composable
private fun DecisionResult(answer: DecisionAnswer) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(answer.name.take(256), style = MaterialTheme.typography.titleSmall)
            when (answer) {
                is DecisionAnswer.Predicate -> Text(stringResource(R.string.generation_probability, answer.probability.toString()))
                is DecisionAnswer.Choice -> {
                    Text(stringResource(R.string.generation_chosen, answer.choice.toString()))
                    Text(stringResource(R.string.generation_confidence, answer.confidence.toString()))
                    answer.probabilities.forEach { Text("${it.value}: ${it.probability}") }
                }
                is DecisionAnswer.Score -> {
                    Text(stringResource(R.string.generation_score_result, answer.score.toString()))
                    Text(stringResource(R.string.generation_confidence, answer.confidence.toString()))
                    answer.probabilities.forEach { Text("${it.value} · ${it.label.take(4096)}: ${it.probability}") }
                }
                is DecisionAnswer.Error -> {
                    Text("${answer.reason.take(4096)}\n${answer.message.orEmpty().take(8192)}", color = MaterialTheme.colorScheme.error)
                    if (answer.reason.length > 4096 || (answer.message?.length ?: 0) > 8192) Text(stringResource(R.string.persistent_truncated))
                }
            }
        }
    }
}

@Composable
private fun GenerationMetadata(cost: Double?, tokens: GenerationUsage?, native: JsonObject?) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            cost?.let { Text("USD $it", style = MaterialTheme.typography.bodySmall) }
            tokens?.let { Text(stringResource(R.string.generation_tokens, it.input?.toString() ?: "—", it.output?.toString() ?: "—"),
                style = MaterialTheme.typography.bodySmall) }
            native?.let {
                val text = remember(it) { it.toString() }
                Text(text.take(8192), style = MaterialTheme.typography.bodySmall)
                if (text.length > 8192) Text(stringResource(R.string.persistent_truncated))
            }
        }
    }
}

@Composable
private fun GenerationChip(selected: Boolean, onClick: () -> Unit, enabled: Boolean = true, label: @Composable () -> Unit) {
    val colors = if (isAmoledTheme()) FilterChipDefaults.filterChipColors(
        containerColor = Color.Black, selectedContainerColor = Color.Black,
        selectedLabelColor = MaterialTheme.colorScheme.primary,
        disabledContainerColor = Color.Black, disabledSelectedContainerColor = Color.Black,
    ) else FilterChipDefaults.filterChipColors()
    FilterChip(selected = selected, onClick = onClick, enabled = enabled, label = label, colors = colors)
}

private fun modeLabel(mode: GenerationMode) = when (mode) {
    GenerationMode.TEXT -> R.string.generation_text
    GenerationMode.IMAGE -> R.string.generation_image
    GenerationMode.DECISIONS -> R.string.generation_decisions
    GenerationMode.CONTEXT -> R.string.generation_context
}
private fun questionLabel(kind: QuestionKind) = when (kind) {
    QuestionKind.PREDICATE -> R.string.generation_predicate
    QuestionKind.CHOICE -> R.string.generation_choice
    QuestionKind.SCORE -> R.string.generation_score
}
