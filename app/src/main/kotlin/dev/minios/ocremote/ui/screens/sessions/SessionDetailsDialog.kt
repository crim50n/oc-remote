package dev.minios.ocremote.ui.screens.sessions

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.SessionDetails
import dev.minios.ocremote.ui.components.ApiFeatureMessage
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.AppDialogShape
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.appDialogContainerColor
import dev.minios.ocremote.ui.components.rememberVisibleWindowSize
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.serialization.json.JsonPrimitive

@Composable
internal fun SessionDetailsDialog(state: SessionDetailsUiState, connected: Boolean, manager: SessionDetailsManager) {
    // Existing ChatScreen wiring also supports the dedicated Jobs entry through openJobs(session).
    if (state.panel == SessionDetailsPanel.JOBS) {
        SessionJobsDialog(state, connected, manager)
        return
    }
    DetailsLifecycle(connected, manager)
    var removing by remember(state.target) { mutableStateOf<SessionDetails.Instruction?>(null) }
    var discarding by remember(state.target) { mutableStateOf(false) }
    val enabled = connected && !state.working && state.target != null && state.availability?.allowsActions != false
    val selectedContext = state.context.firstOrNull { it.info.id == state.selectedContextId }
    val back: (() -> Unit)? = when {
        state.panel == SessionDetailsPanel.OVERVIEW -> null
        selectedContext != null && state.panel == SessionDetailsPanel.CONTEXT -> { { manager.selectContext(null) } }
        state.panel == SessionDetailsPanel.INSTRUCTIONS && state.editing -> manager::keepInstructionDraft
        else -> { { manager.setPanel(SessionDetailsPanel.OVERVIEW) } }
    }
    SessionDetailsSurface(stringResource(panelTitle(state.panel)), state.loading || state.working,
        onClose = manager::close, onBack = back,
        onRefresh = if (state.panel == SessionDetailsPanel.OVERVIEW) null else { { manager.refresh(force = true) } },
        refreshEnabled = connected && !state.loading && !state.working && state.target != null) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("details-content"),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { SessionDetailsScope(state) }
            item { SessionDetailsNotices(state, connected) }
            when (state.panel) {
                SessionDetailsPanel.OVERVIEW -> {
                    items(listOf(SessionDetailsPanel.CONTEXT, SessionDetailsPanel.INSTRUCTIONS, SessionDetailsPanel.REFERENCES,
                        SessionDetailsPanel.GOAL, SessionDetailsPanel.STATISTICS, SessionDetailsPanel.JOBS)) { panel ->
                        DetailsNavigationRow(stringResource(panelTitle(panel)), stringResource(panelDescription(panel)),
                            onClick = { manager.setPanel(panel) })
                    }
                }
                SessionDetailsPanel.INSTRUCTIONS -> {
                    item { Text(stringResource(R.string.details_ux_instruction_scope)) }
                    if (state.editing && state.instructionDraft != null) {
                        item { InstructionEditor(state, enabled, manager, onDiscard = { discarding = true }) }
                    } else {
                        item {
                            TextButton(onClick = { manager.editInstruction() }, enabled = !state.working && state.target != null,
                                modifier = Modifier.testTag("instruction-edit")) {
                                Text(stringResource(if (state.instructionDraft == null) R.string.session_details_put else R.string.details_ux_continue_draft))
                            }
                        }
                        if (state.instructions.isEmpty() && !state.loading && !state.refreshError) item { Text(stringResource(R.string.extensions_empty)) }
                        items(state.instructions, key = { it.key }) { entry ->
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                HorizontalDivider()
                                Text(entry.key, style = MaterialTheme.typography.titleMedium)
                                DetailsPagedText(instructionText(entry))
                                DetailsActions {
                                    TextButton(onClick = { manager.editInstruction(entry) }, enabled = !state.working && state.instructionDraft == null) { Text(stringResource(R.string.artifacts_edit)) }
                                    TextButton(onClick = { removing = entry }, enabled = enabled && state.instructionDraft == null) { Text(stringResource(R.string.delete)) }
                                }
                            }
                        }
                    }
                }
                SessionDetailsPanel.REFERENCES -> {
                    item { Text(stringResource(R.string.details_ux_reference_scope)) }
                    if (state.references.isEmpty() && !state.loading && !state.refreshError) item { Text(stringResource(R.string.extensions_empty)) }
                    items(state.references) { reference ->
                        val source = referencePresentation(reference)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            HorizontalDivider()
                            Text(reference.name, style = MaterialTheme.typography.titleMedium)
                            reference.description?.let { DetailsPagedText(it) }
                            Text(stringResource(R.string.details_ux_resolved_path), style = MaterialTheme.typography.labelLarge)
                            DetailsPagedText(reference.path, monospace = true)
                            Text(stringResource(when (source.type) {
                                "local" -> R.string.details_ux_local_reference
                                "git" -> R.string.details_ux_git_reference
                                else -> R.string.details_ux_unknown_reference
                            }), style = MaterialTheme.typography.labelLarge)
                            source.location?.let { DetailsPagedText(it) }
                            source.branch?.let { Text(stringResource(R.string.details_ux_branch, it)) }
                        }
                    }
                }
                SessionDetailsPanel.CONTEXT -> {
                    item { Text(stringResource(R.string.details_ux_context_scope)) }
                    if (selectedContext == null) {
                        if (state.context.isEmpty() && !state.loading && !state.refreshError) item { Text(stringResource(R.string.extensions_empty)) }
                        items(state.context, key = { it.info.id }) { message ->
                            DetailsNavigationRow(contextPreview(message).ifBlank { stringResource(R.string.details_ux_structural_message) },
                                "${message.info.role} · ${detailsDate(message.info.time.created)}",
                                onClick = { manager.selectContext(message.info.id) })
                        }
                    } else {
                        item { Text("${selectedContext.info.role} · ${detailsDate(selectedContext.info.time.created)}", style = MaterialTheme.typography.titleMedium) }
                        val contents = contextContent(selectedContext)
                        if (contents.isEmpty()) item { Text(stringResource(R.string.details_ux_structural_message)) }
                        items(contents) { content ->
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(content.title ?: stringResource(when (content.kind) {
                                    ContextContentKind.TEXT -> R.string.details_ux_message_text
                                    ContextContentKind.REASONING -> R.string.details_ux_reasoning
                                    ContextContentKind.TOOL -> R.string.details_ux_tool
                                    ContextContentKind.FILE -> R.string.details_ux_attachment
                                    ContextContentKind.TASK -> R.string.details_ux_task
                                    ContextContentKind.PATCH -> R.string.details_ux_changed_files
                                    ContextContentKind.NOTE -> R.string.details_ux_note
                                }), style = MaterialTheme.typography.titleSmall)
                                DetailsPagedText(content.text, monospace = content.kind == ContextContentKind.TOOL)
                            }
                        }
                    }
                }
                SessionDetailsPanel.GOAL -> {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(stringResource(R.string.details_ux_goal_scope))
                            if (state.goal == null && !state.loading && !state.refreshError) Text(stringResource(R.string.session_details_no_goal))
                            state.goal?.let { goal ->
                                DetailsPagedText(goal.objective)
                                Text(stringResource(when (goal.status) {
                                    "active" -> R.string.details_ux_goal_active
                                    "paused" -> R.string.details_ux_goal_paused
                                    "complete" -> R.string.details_ux_goal_complete
                                    else -> R.string.details_ux_goal_unknown
                                }), style = MaterialTheme.typography.titleMedium)
                                goal.reason?.let { DetailsPagedText(it) }
                                Text(stringResource(R.string.session_details_rounds, goal.rounds, goal.maxRounds))
                                Text(stringResource(R.string.details_ux_updated, detailsDate(goal.updatedAt)))
                            }
                        }
                    }
                }
                SessionDetailsPanel.STATISTICS -> item { SessionStatisticsPanel(state, enabled, manager) }
                SessionDetailsPanel.JOBS -> Unit
            }
        }
    }
    removing?.let { entry ->
        val captured = state.target
        DetailsConfirm(stringResource(R.string.session_details_remove_confirm, entry.key),
            stringResource(R.string.delete), enabled, onDismiss = { removing = null },
            onConfirm = { manager.remove(entry, captured); removing = null })
    }
    if (discarding) DetailsConfirm(stringResource(R.string.details_ux_discard_confirm), stringResource(R.string.details_ux_discard),
        !state.working, onDismiss = { discarding = false }, onConfirm = { manager.discardInstructionDraft(); discarding = false })
}

@Composable
private fun InstructionEditor(state: SessionDetailsUiState, enabled: Boolean, manager: SessionDetailsManager, onDiscard: () -> Unit) {
    val draft = state.instructionDraft ?: return
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (state.instructionContextChanged) {
            DetailsError(stringResource(R.string.details_ux_draft_moved))
            state.instructionTarget?.let { Text(stringResource(R.string.details_ux_original_directory, it.directory)) }
            TextButton(onClick = manager::prepareInstructionCopy, enabled = enabled) { Text(stringResource(R.string.details_ux_use_current_scope)) }
        }
        OutlinedTextField(draft.key, { manager.updateInstructionDraft { d -> d.copy(key = it) } },
            Modifier.fillMaxWidth(), enabled = !state.working && draft.originalKey == null, singleLine = true,
            label = { Text(stringResource(R.string.details_ux_instruction_name)) },
            supportingText = { Text(stringResource(R.string.session_details_key)) })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(draft.advanced, manager::useAdvancedInstruction, enabled = !state.working)
            Text(stringResource(R.string.details_ux_advanced_json), Modifier.padding(start = 8.dp))
        }
        if (draft.advanced) Text(stringResource(R.string.details_ux_json_help), style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(if (draft.advanced) draft.jsonText else draft.text,
            { manager.updateInstructionDraft { d -> if (d.advanced) d.copy(jsonText = it) else d.copy(text = it) } },
            Modifier.fillMaxWidth().testTag("instruction-text"), enabled = !state.working, minLines = 5, maxLines = 18,
            label = { Text(stringResource(if (draft.advanced) R.string.session_details_value else R.string.details_ux_instruction_text)) })
        state.instructionIssue?.let { issue -> DetailsError(stringResource(when (issue) {
            InstructionIssue.KEY -> R.string.details_ux_invalid_key
            InstructionIssue.JSON -> R.string.details_ux_invalid_json
            InstructionIssue.TOO_LARGE -> R.string.details_ux_value_too_large
        })) }
        DetailsActions {
            TextButton(onClick = onDiscard, enabled = !state.working) { Text(stringResource(R.string.details_ux_discard)) }
            TextButton(onClick = manager::keepInstructionDraft) { Text(stringResource(R.string.details_ux_keep_draft)) }
            AppPrimaryButton(onClick = { manager.saveInstruction() }, enabled = enabled && !state.instructionContextChanged,
                modifier = Modifier.testTag("instruction-save")) { Text(stringResource(R.string.server_save)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionStatisticsPanel(state: SessionDetailsUiState, enabled: Boolean, manager: SessionDetailsManager) {
    val draft = state.statisticsDraft
    var dateField by remember { mutableStateOf<Int?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.details_ux_stats_scope))
        Text(stringResource(R.string.details_ux_stats_date_help), style = MaterialTheme.typography.bodySmall)
        listOf(draft.from, draft.to).forEachIndexed { index, value ->
            TextButton(onClick = { dateField = index }, enabled = !state.working) {
                Text(stringResource(if (index == 0) R.string.details_ux_from_date else R.string.details_ux_before_date,
                    value.ifBlank { stringResource(R.string.details_ux_any_date) }))
            }
            if (value.isNotBlank()) TextButton(onClick = {
                manager.updateStatistics { if (index == 0) it.copy(from = "") else it.copy(to = "") }
            }, enabled = !state.working) { Text(stringResource(R.string.details_ux_clear_date)) }
        }
        OutlinedTextField(draft.timezone, { manager.updateStatistics { d -> d.copy(timezone = it) } }, Modifier.fillMaxWidth(),
            enabled = !state.working, singleLine = true, label = { Text(stringResource(R.string.session_stats_timezone)) })
        OutlinedTextField(draft.project, { manager.updateStatistics { d -> d.copy(project = it) } }, Modifier.fillMaxWidth(),
            enabled = !state.working, singleLine = true, label = { Text(stringResource(R.string.saved_permissions_project)) })
        if (state.statisticsInvalid) DetailsError(stringResource(R.string.details_ux_stats_invalid))
        Button(onClick = { manager.setStatisticsRange(draft.from, draft.to, draft.timezone, draft.project) }, enabled = enabled && !state.loading) {
            Text(stringResource(R.string.details_ux_apply_range))
        }
        state.statistics?.let { stats ->
            val numbers = java.text.NumberFormat.getNumberInstance()
            val filters = state.statisticsApplied ?: DetailsStatisticsDraft()
            val zone = java.time.ZoneId.of(filters.timezone)
            Text(stringResource(R.string.details_ux_loaded_range, detailsDate(stats.range.from, zone), detailsDate(stats.range.to, zone), zone.id),
                style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.details_ux_loaded_project, filters.project.ifBlank { stringResource(R.string.details_ux_all_projects) }),
                style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.session_stats_totals, stats.sessions, stats.prompts, stats.steps), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.session_stats_tokens, numbers.format(stats.tokens.total)))
            Text(stringResource(R.string.session_stats_cost, java.math.BigDecimal.valueOf(stats.cost).stripTrailingZeros().toPlainString()))
            stats.tools.totals?.let { totals -> Text(stringResource(R.string.session_stats_tools, totals.calls, totals.succeeded, totals.failed, totals.unfinished)) }
            stats.tools.usage.take(100).forEach { Text("${it.name}: ${it.succeeded}/${it.calls}") }
            stats.models.take(100).forEach { usage ->
                val model = (usage.model["id"] as? JsonPrimitive)?.content.orEmpty()
                val provider = (usage.model["providerID"] as? JsonPrimitive)?.content.orEmpty()
                Text("${listOf(provider, model).filter { it.isNotBlank() }.joinToString(" / ")} · ${numbers.format(usage.tokens.total)} · ${usage.cost} USD")
            }
            stats.activity.takeLast(90).forEach { Text("${it.date}: ${it.steps}") }
            if (stats.tools.usage.size > 100 || stats.models.size > 100 || stats.activity.size > 90) Text(stringResource(R.string.persistent_truncated))
        }
    }
    dateField?.let { field ->
        val date = if (field == 0) draft.from else draft.to
        val picker = rememberDatePickerState(initialSelectedDateMillis = runCatching {
            java.time.LocalDate.parse(date).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }.getOrNull())
        DatePickerDialog(onDismissRequest = { dateField = null }, confirmButton = {
            TextButton(onClick = {
                picker.selectedDateMillis?.let { millis ->
                    val value = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toString()
                    manager.updateStatistics { if (field == 0) it.copy(from = value) else it.copy(to = value) }
                }
                dateField = null
            }) { Text(stringResource(R.string.server_save)) }
        }, dismissButton = { TextButton(onClick = { dateField = null }) { Text(stringResource(R.string.cancel)) } }) {
            DatePicker(picker, showModeToggle = true)
        }
    }
}

@Composable
internal fun DetailsLifecycle(connected: Boolean, manager: SessionDetailsManager) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, connected, manager) {
        fun update() = manager.setForeground(connected && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ -> update() }
        lifecycle.addObserver(observer); update()
        onDispose { lifecycle.removeObserver(observer); manager.setForeground(false) }
    }
}

@Composable
internal fun SessionDetailsSurface(title: String, loading: Boolean, onClose: () -> Unit, onBack: (() -> Unit)?,
    onRefresh: (() -> Unit)?, refreshEnabled: Boolean, content: @Composable ColumnScope.() -> Unit) {
    val roomy = rememberVisibleWindowSize().width >= 840.dp
    val desktop = LocalSettingsDesktopLayout.current
    Dialog(onDismissRequest = { (onBack ?: onClose).invoke() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(if (roomy) 24.dp else 0.dp), contentAlignment = Alignment.Center) {
            Surface(Modifier.widthIn(max = 1120.dp).fillMaxWidth().fillMaxHeight(),
                shape = if (roomy) AppDialogShape else RectangleShape,
                color = appDialogContainerColor(), border = appAmoledBorder()) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        onBack?.let { TextButton(onClick = it, modifier = Modifier.testTag("details-back")) { Text(stringResource(R.string.back)) } }
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        if (desktop) TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
                    }
                    HorizontalDivider()
                    if (loading) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
                    content()
                    if (onRefresh != null || !desktop) {
                        HorizontalDivider()
                        DetailsActions(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                            if (!desktop) TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
                            if (onRefresh != null) {
                                TextButton(onClick = onRefresh, enabled = refreshEnabled) { Text(stringResource(R.string.usage_refresh)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SessionDetailsScope(state: SessionDetailsUiState) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectionContainer { Text(stringResource(R.string.details_ux_server, state.serverLabel), style = MaterialTheme.typography.bodySmall) }
        state.session?.let { session ->
            SelectionContainer { Text(stringResource(R.string.details_ux_directory, session.directory), style = MaterialTheme.typography.bodySmall) }
            session.workspaceId?.let { Text(stringResource(R.string.details_ux_workspace, it), style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
internal fun SessionDetailsNotices(state: SessionDetailsUiState, connected: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!connected) DetailsError(stringResource(R.string.chat_server_disconnected))
        if (state.target == null) DetailsError(stringResource(R.string.details_ux_target_missing))
        state.availability?.takeIf { !it.allowsActions }?.let { ApiFeatureMessage(it) }
        if (state.recoveryFull) DetailsError(stringResource(R.string.details_ux_recovery_full))
        if (state.mutationUncertain && !state.working) DetailsError(stringResource(R.string.details_ux_mutation_uncertain))
        if (state.refreshError) DetailsError(stringResource(R.string.details_ux_refresh_failed))
        state.acknowledgement?.let { ack ->
            Text(stringResource(when (ack) {
                DetailsAcknowledgement.INSTRUCTION_SAVED -> R.string.details_ux_instruction_saved
                DetailsAcknowledgement.INSTRUCTION_REMOVED -> R.string.details_ux_instruction_removed
                DetailsAcknowledgement.JOB_CREATED -> R.string.jobs_ux_created
                DetailsAcknowledgement.JOB_REMOVED -> R.string.jobs_ux_removed
            }), Modifier.testTag("details-ack"), color = MaterialTheme.colorScheme.primary)
        }
    }
}

/** Long content is never silently cut; every page can be selected/copied. */
@Composable
internal fun DetailsPagedText(text: String, monospace: Boolean = false) {
    var page by remember(text) { mutableIntStateOf(0) }
    val starts = remember(text) { detailsTextPageStarts(text) }
    val pages = starts.size
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SelectionContainer { Text(text.substring(starts[page], starts.getOrElse(page + 1) { text.length }),
            style = MaterialTheme.typography.bodyLarge.copy(fontFamily = if (monospace) FontFamily.Monospace else null)) }
        if (pages > 1) {
            Text(stringResource(R.string.details_ux_text_page, page + 1, pages), style = MaterialTheme.typography.labelSmall)
            DetailsActions {
                TextButton(onClick = { page-- }, enabled = page > 0) { Text(stringResource(R.string.workspace_previous_page)) }
                TextButton(onClick = { page++ }, enabled = page + 1 < pages) { Text(stringResource(R.string.workspace_next_page)) }
            }
        }
    }
}

@Composable
internal fun DetailsNavigationRow(title: String, description: String, onClick: () -> Unit) {
    OutlinedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DetailsActions(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    FlowRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) { content() }
}

@Composable
internal fun DetailsError(text: String) { Text(text, color = MaterialTheme.colorScheme.error) }

@Composable
internal fun DetailsConfirm(text: String, confirm: String, enabled: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AppDialog(onDismissRequest = onDismiss) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(text)
            AppDialogActions(stringResource(R.string.cancel), confirm, onDismiss = onDismiss, onConfirm = onConfirm,
                confirmEnabled = enabled, destructiveConfirm = true)
        }
    }
}

private fun panelTitle(panel: SessionDetailsPanel): Int = when (panel) {
    SessionDetailsPanel.OVERVIEW -> R.string.session_details_title
    SessionDetailsPanel.INSTRUCTIONS -> R.string.session_details_instructions
    SessionDetailsPanel.REFERENCES -> R.string.session_details_references
    SessionDetailsPanel.CONTEXT -> R.string.session_details_context
    SessionDetailsPanel.GOAL -> R.string.session_details_goal
    SessionDetailsPanel.JOBS -> R.string.session_jobs_title
    SessionDetailsPanel.STATISTICS -> R.string.session_stats_title
}

private fun panelDescription(panel: SessionDetailsPanel): Int = when (panel) {
    SessionDetailsPanel.OVERVIEW -> R.string.session_details_title
    SessionDetailsPanel.INSTRUCTIONS -> R.string.details_ux_instructions_entry
    SessionDetailsPanel.REFERENCES -> R.string.details_ux_references_entry
    SessionDetailsPanel.CONTEXT -> R.string.details_ux_context_entry
    SessionDetailsPanel.GOAL -> R.string.details_ux_goal_entry
    SessionDetailsPanel.JOBS -> R.string.details_ux_jobs_entry
    SessionDetailsPanel.STATISTICS -> R.string.details_ux_stats_entry
}
