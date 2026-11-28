package dev.minios.ocremote.ui.screens.sessions

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.EllipsisVertical
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Pencil
import com.composables.icons.lucide.Plus
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.domain.model.ServerSchedule
import dev.minios.ocremote.ui.components.ApiFeatureMessage
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.AppDialogShape
import dev.minios.ocremote.ui.components.AppDropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.SettingsModalClose
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.appDialogContainerColor
import dev.minios.ocremote.ui.components.hardwareSubmit
import dev.minios.ocremote.ui.components.rememberVisibleWindowSize
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ScheduleDialog(state: ScheduleUiState, connected: Boolean, manager: ScheduleManager) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, connected) {
        fun update() = manager.setForeground(connected && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ -> update() }
        lifecycle.addObserver(observer); update()
        onDispose { lifecycle.removeObserver(observer); manager.setForeground(false) }
    }
    val window = rememberVisibleWindowSize()
    val roomy = window.width >= 840.dp
    val desktop = LocalSettingsDesktopLayout.current
    var removing by remember(state.target) { mutableStateOf<ServerSchedule?>(null) }
    var discarding by remember(state.target) { mutableStateOf(false) }
    val enabled = connected && !state.working && !state.contextChanged &&
        state.availability == FeatureAvailability.AVAILABLE
    val refreshEnabled = connected && !state.working && !state.loading && state.target != null

    Dialog(onDismissRequest = manager::close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(if (roomy) 24.dp else 0.dp),
            contentAlignment = Alignment.Center) {
            Surface(Modifier.widthIn(max = 1040.dp).fillMaxWidth().fillMaxHeight(),
                shape = if (roomy) AppDialogShape else RectangleShape,
                color = appDialogContainerColor(), border = appAmoledBorder()) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.schedules_title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        if (desktop) TextButton(onClick = manager::close) { Text(stringResource(R.string.close)) }
                    }
                    HorizontalDivider()
                    if (state.loading || state.working) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
                    Column(Modifier.weight(1f).fillMaxWidth().testTag("schedule-content").verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        state.session?.directory?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        Text(stringResource(R.string.schedules_description), style = MaterialTheme.typography.bodySmall)
                        if (!connected) ScheduleError(stringResource(R.string.chat_server_disconnected))
                        state.availability?.takeIf { !it.allowsActions }?.let { ApiFeatureMessage(it) }
                        if (state.contextChanged) {
                            ScheduleError(stringResource(R.string.schedule_context_changed))
                            state.draftTarget?.directory?.let {
                                Text(stringResource(R.string.schedule_original_scope, it), style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton(onClick = manager::prepareCopy,
                                enabled = connected && !state.working && state.draft != null && state.target != null) {
                                Text(stringResource(R.string.schedule_prepare_copy))
                            }
                        }
                        state.acknowledgement?.let {
                            Text(stringResource(when (it) {
                                ScheduleAcknowledgement.CREATED -> R.string.schedule_created
                                ScheduleAcknowledgement.PAUSED -> R.string.schedule_paused_ack
                                ScheduleAcknowledgement.RESUMED -> R.string.schedule_resumed_ack
                                ScheduleAcknowledgement.DELETED -> R.string.schedule_deleted
                            }), Modifier.testTag("schedule-ack"), color = MaterialTheme.colorScheme.primary)
                        }
                        if (state.error) ScheduleError(stringResource(R.string.schedule_mutation_failed))
                        if (state.refreshError) ScheduleError(stringResource(R.string.schedule_refresh_failed))
                        if (state.editing && state.draft != null) {
                            ScheduleEditor(state, manager, enabled)
                        } else {
                            if (state.entries.isEmpty() && !state.loading && !state.refreshError) Text(stringResource(R.string.schedules_empty))
                            state.entries.forEach { entry ->
                                ScheduleEntry(entry, enabled, onPause = { manager.pause(entry) }, onRemove = { removing = entry })
                            }
                        }
                    }
                    HorizontalDivider()
                    if (desktop) {
                        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                            TextButton(onClick = { manager.refresh(force = true) }, enabled = refreshEnabled) {
                                Text(stringResource(R.string.usage_refresh))
                            }
                            if (state.editing) {
                                TextButton(onClick = { discarding = true }, enabled = !state.working) {
                                    Text(stringResource(R.string.schedule_discard_draft))
                                }
                                TextButton(onClick = manager::keepDraft) { Text(stringResource(R.string.schedule_keep_draft)) }
                            }
                            SchedulePrimaryAction(state, manager, enabled, compact = false)
                        }
                    } else {
                        SchedulePhoneActions(state, manager, enabled, refreshEnabled, onDiscard = { discarding = true })
                    }
                }
            }
        }
    }
    if (discarding) AppDialog(onDismissRequest = { discarding = false }) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.schedule_discard_confirm))
            AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.schedule_discard_draft),
                onDismiss = { discarding = false }, onConfirm = { manager.discardDraft(); discarding = false },
                confirmEnabled = !state.working, destructiveConfirm = true)
        }
    }
    removing?.let { entry ->
        AppDialog(onDismissRequest = { removing = null }) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(entry.name ?: entry.id, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.schedules_remove_confirm))
                AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.delete),
                    onDismiss = { removing = null }, onConfirm = { manager.remove(entry); removing = null },
                    confirmEnabled = enabled && entry in state.entries, destructiveConfirm = true)
            }
        }
    }
}

@Composable
private fun SchedulePhoneActions(
    state: ScheduleUiState,
    manager: ScheduleManager,
    submitEnabled: Boolean,
    refreshEnabled: Boolean,
    onDiscard: () -> Unit,
) {
    // Menu selections execute after the exit animation; recheck guards at dispatch.
    val canRefresh by rememberUpdatedState(refreshEnabled)
    val canDiscard by rememberUpdatedState(!state.working)
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        key(state.target, state.editing) {
            var expanded by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { expanded = true }) {
                    Icon(Lucide.EllipsisVertical, stringResource(R.string.more_options))
                }
                AppDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                    AppDropdownMenuItem(
                        text = { Text(stringResource(R.string.usage_refresh)) },
                        enabled = refreshEnabled,
                        onClick = { if (canRefresh) manager.refresh(force = true) },
                    )
                    if (state.editing) {
                        AppDropdownMenuItem(
                            text = { Text(stringResource(R.string.schedule_discard_draft)) },
                            enabled = !state.working,
                            onClick = { if (canDiscard) onDiscard() },
                        )
                        AppDropdownMenuItem(
                            text = { Text(stringResource(R.string.schedule_keep_draft)) },
                            onClick = manager::keepDraft,
                        )
                    }
                }
            }
        }
        Box(Modifier.weight(1f).padding(horizontal = 4.dp), contentAlignment = Alignment.CenterEnd) {
            SchedulePrimaryAction(state, manager, submitEnabled, compact = true)
        }
        SettingsModalClose(onClose = manager::close)
    }
}

@Composable
private fun SchedulePrimaryAction(state: ScheduleUiState, manager: ScheduleManager, submitEnabled: Boolean, compact: Boolean) {
    val editing = state.editing
    val label = stringResource(if (editing || state.draft == null) R.string.schedules_create else R.string.schedule_continue_draft)
    AppPrimaryButton(
        onClick = if (editing) manager::submit else manager::edit,
        enabled = if (editing) submitEnabled else !state.working && state.target != null,
        modifier = Modifier.testTag(if (editing) "schedule-submit" else "schedule-edit"),
    ) {
        if (compact) {
            BoxWithConstraints {
                val labelWidth = rememberTextMeasurer().measure(label, LocalTextStyle.current, maxLines = 1).size.width
                if (labelWidth <= with(LocalDensity.current) { maxWidth.roundToPx() }) {
                    Text(label, maxLines = 1)
                } else {
                    Icon(when {
                        editing -> Lucide.Check
                        state.draft != null -> Lucide.Pencil
                        else -> Lucide.Plus
                    }, contentDescription = label)
                }
            }
        } else {
            Text(label)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun ScheduleEditor(state: ScheduleUiState, manager: ScheduleManager, canSubmit: Boolean) {
    val draft = state.draft ?: return
    // Local editing remains available offline and when the server disables schedules.
    val editable = !state.working
    val issues = state.validation.issues
    var pickingDate by remember { mutableStateOf(false) }
    var pickingTime by remember { mutableStateOf(false) }
    val submit = { manager.submit() }
    ScheduleSingleLine(draft.name, { manager.updateDraft { old -> old.copy(name = it) } },
        stringResource(R.string.schedules_name), editable, canSubmit, submit, "schedule-name")
    OutlinedTextField(draft.prompt, { manager.updateDraft { old -> old.copy(prompt = it) } },
        Modifier.fillMaxWidth().testTag("schedule-prompt"), enabled = editable, minLines = 3, maxLines = 10,
        label = { Text(stringResource(R.string.schedules_prompt)) },
        isError = state.submitted && ScheduleInputIssue.PROMPT in issues)
    if (state.submitted && ScheduleInputIssue.PROMPT in issues) ScheduleIssue(ScheduleInputIssue.PROMPT)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(ScheduleTiming.DELAY to R.string.schedules_in, ScheduleTiming.DATE to R.string.schedules_at,
            ScheduleTiming.REPEAT to R.string.schedules_every).forEach { (type, label) ->
            FilterChip(selected = draft.timing == type, enabled = editable,
                onClick = { manager.updateDraft { it.copy(timing = type) } }, label = { Text(stringResource(label)) })
        }
    }
    when (draft.timing) {
        ScheduleTiming.DELAY, ScheduleTiming.REPEAT -> {
            ScheduleSingleLine(draft.amount, { manager.updateDraft { old -> old.copy(amount = it) } },
                stringResource(R.string.schedule_amount), editable, canSubmit, submit, "schedule-amount",
                error = ScheduleInputIssue.AMOUNT in issues, keyboardType = KeyboardType.Number)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ScheduleUnit.entries.forEach { unit ->
                    FilterChip(selected = draft.unit == unit, enabled = editable,
                        onClick = { manager.updateDraft { it.copy(unit = unit) } }, label = { Text(stringResource(unit.label())) })
                }
            }
            if (ScheduleInputIssue.AMOUNT in issues) ScheduleIssue(ScheduleInputIssue.AMOUNT)
            if (ScheduleInputIssue.INTERVAL in issues) ScheduleIssue(ScheduleInputIssue.INTERVAL)
            if (draft.timing == ScheduleTiming.REPEAT) Text(stringResource(R.string.schedule_repeat_hint),
                style = MaterialTheme.typography.bodySmall)
        }
        ScheduleTiming.DATE -> {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { pickingDate = true }, enabled = editable) {
                    Text(stringResource(R.string.schedule_date_value, draft.date))
                }
                OutlinedButton(onClick = { pickingTime = true }, enabled = editable) {
                    Text(stringResource(R.string.schedule_time_value, draft.time))
                }
            }
            listOf(ScheduleInputIssue.DATE_TIME, ScheduleInputIssue.PAST, ScheduleInputIssue.DST_GAP,
                ScheduleInputIssue.DST_OVERLAP).filter { it in issues }.forEach { ScheduleIssue(it) }
        }
        ScheduleTiming.CRON -> Text(stringResource(R.string.schedule_cron_selected), style = MaterialTheme.typography.bodySmall)
    }
    ScheduleSingleLine(draft.timezone, { manager.updateDraft { old -> old.copy(timezone = it) } },
        stringResource(R.string.schedule_zone_explicit), editable, canSubmit, submit, "schedule-timezone",
        error = ScheduleInputIssue.TIMEZONE in issues)
    Text(stringResource(R.string.schedule_zone_hint), style = MaterialTheme.typography.bodySmall)
    if (ScheduleInputIssue.TIMEZONE in issues) ScheduleIssue(ScheduleInputIssue.TIMEZONE)
    if (issues.none { it in setOf(ScheduleInputIssue.DATE_TIME, ScheduleInputIssue.TIMEZONE,
            ScheduleInputIssue.PAST, ScheduleInputIssue.DST_GAP, ScheduleInputIssue.DST_OVERLAP, ScheduleInputIssue.AMOUNT) }) {
        state.validation.preview?.let { preview ->
            Text(stringResource(if (draft.timing == ScheduleTiming.DATE) R.string.schedule_exact_preview else R.string.schedule_estimated_preview,
                scheduleTime(preview.toEpochMilli(), draft.timezone)), Modifier.testTag("schedule-preview"),
                style = MaterialTheme.typography.bodyMedium)
        }
    }
    TextButton(onClick = { manager.updateDraft { it.copy(advancedExpanded = !it.advancedExpanded) } }) {
        Text(stringResource(if (draft.advancedExpanded) R.string.schedule_advanced_hide else R.string.schedule_advanced_show))
    }
    if (draft.advancedExpanded) {
        FilterChip(selected = draft.timing == ScheduleTiming.CRON, enabled = editable,
            onClick = { manager.updateDraft { it.copy(timing = ScheduleTiming.CRON) } }, label = { Text(stringResource(R.string.schedules_cron)) })
        if (draft.timing == ScheduleTiming.CRON) {
            ScheduleSingleLine(draft.cron, { manager.updateDraft { old -> old.copy(cron = it) } },
                stringResource(R.string.schedule_cron_expression), editable, canSubmit, submit, "schedule-cron",
                error = ScheduleInputIssue.CRON in issues)
            Text(stringResource(R.string.schedule_cron_hint), style = MaterialTheme.typography.bodySmall)
        }
        OutlinedTextField(draft.advanced, { manager.updateDraft { old -> old.copy(advanced = it) } },
            Modifier.fillMaxWidth().testTag("schedule-advanced"), enabled = editable, minLines = 2, maxLines = 10,
            label = { Text(stringResource(R.string.schedules_advanced)) }, isError = ScheduleInputIssue.ADVANCED in issues)
        Text(stringResource(R.string.schedule_conditions_hint), style = MaterialTheme.typography.bodySmall)
    }
    if (ScheduleInputIssue.CRON in issues) ScheduleIssue(ScheduleInputIssue.CRON)
    if (ScheduleInputIssue.ADVANCED in issues) ScheduleIssue(ScheduleInputIssue.ADVANCED)
    if (pickingDate) {
        val initial = runCatching { LocalDate.parse(draft.date).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }.getOrNull()
        val picker = rememberDatePickerState(initialSelectedDateMillis = initial)
        DatePickerDialog(onDismissRequest = { pickingDate = false },
            confirmButton = { TextButton(onClick = {
                picker.selectedDateMillis?.let { millis -> manager.updateDraft {
                    it.copy(date = Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC).toLocalDate().toString())
                } }; pickingDate = false
            }, enabled = picker.selectedDateMillis != null) { Text(stringResource(R.string.ok)) } },
            dismissButton = { TextButton(onClick = { pickingDate = false }) { Text(stringResource(R.string.cancel)) } }) {
            DatePicker(picker, modifier = Modifier.verticalScroll(rememberScrollState()))
        }
    }
    if (pickingTime) {
        val initial = runCatching { LocalTime.parse(draft.time) }.getOrDefault(LocalTime.NOON)
        val picker = rememberTimePickerState(initial.hour, initial.minute, is24Hour = true)
        AppDialog(onDismissRequest = { pickingTime = false }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TimeInput(picker)
                AppDialogActions(stringResource(R.string.cancel), stringResource(R.string.ok),
                    onDismiss = { pickingTime = false }, onConfirm = {
                        manager.updateDraft { it.copy(time = LocalTime.of(picker.hour, picker.minute)
                            .format(DateTimeFormatter.ofPattern("HH:mm"))) }; pickingTime = false
                    })
            }
        }
    }
}

/** Field-scoped submission: prompt and advanced JSON deliberately retain newline/IME behavior. */
@Composable
private fun ScheduleSingleLine(value: String, onChange: (String) -> Unit, label: String, editable: Boolean,
    canSubmit: Boolean, submit: () -> Unit, tag: String, error: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text) {
    var field by remember { mutableStateOf(TextFieldValue(value)) }
    if (field.text != value) field = TextFieldValue(value)
    OutlinedTextField(field, { field = it; onChange(it.text) },
        Modifier.fillMaxWidth().testTag(tag).hardwareSubmit(singleLine = true, enabled = canSubmit,
            isComposing = field.composition != null, onSubmit = submit),
        singleLine = true, enabled = editable, isError = error, label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { if (canSubmit && field.composition == null) submit() }))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleEntry(entry: ServerSchedule, enabled: Boolean, onPause: () -> Unit, onRemove: () -> Unit) {
    HorizontalDivider()
    Text(entry.name ?: entry.id, style = MaterialTheme.typography.titleMedium)
    Text(stringResource(when (entry.status) {
        "active" -> R.string.schedule_status_active
        "paused" -> R.string.schedule_status_paused
        "done" -> R.string.schedule_status_done
        else -> R.string.schedule_status_unknown
    }), style = MaterialTheme.typography.labelLarge)
    val timing = listOf("in" to R.string.schedules_in, "at" to R.string.schedules_at,
        "every" to R.string.schedules_every, "cron" to R.string.schedules_cron).firstOrNull { it.first in entry.timing }
    timing?.let { (key, label) ->
        val value = entry.timing[key]?.jsonPrimitive?.contentOrNull.orEmpty()
        Text(stringResource(R.string.schedule_timing_summary, stringResource(label), value), style = MaterialTheme.typography.bodySmall)
    }
    Text(entry.tz, style = MaterialTheme.typography.bodySmall)
    entry.action["prompt"]?.jsonPrimitive?.contentOrNull?.let { Text(it, maxLines = 6, style = MaterialTheme.typography.bodyMedium) }
    entry.nextDueAt?.let { Text(stringResource(R.string.schedule_next_run, scheduleTime(it, entry.tz))) }
    entry.lastOutcome?.let { outcome ->
        val label = when (outcome) {
            "fired" -> R.string.schedule_outcome_fired
            "late" -> R.string.schedule_outcome_late
            "checked" -> R.string.schedule_outcome_checked
            "expired" -> R.string.schedule_outcome_expired
            "skipped" -> R.string.schedule_outcome_skipped
            "disabled" -> R.string.schedule_outcome_disabled
            "failed" -> R.string.schedule_outcome_failed
            else -> R.string.schedule_outcome_unknown
        }
        Text(stringResource(R.string.schedule_last_outcome, stringResource(label)), style = MaterialTheme.typography.bodySmall)
    }
    entry.lastOutput?.takeIf(String::isNotBlank)?.let { Text(it.takeLast(4096), style = MaterialTheme.typography.bodySmall) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (entry.status in setOf("active", "paused")) TextButton(onClick = onPause, enabled = enabled) {
            Text(stringResource(if (entry.status == "active") R.string.schedules_pause else R.string.schedules_resume))
        }
        TextButton(onClick = onRemove, enabled = enabled) { Text(stringResource(R.string.delete)) }
    }
}

private fun scheduleTime(millis: Long, zone: String): String {
    val timeZone = runCatching { ZoneId.of(zone) }.getOrDefault(ZoneOffset.UTC)
    val date = Instant.ofEpochMilli(millis).atZone(timeZone)
    return "${date.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM))} · ${date.zone.id} (${date.offset})"
}

private fun ScheduleUnit.label() = when (this) {
    ScheduleUnit.SECONDS -> R.string.schedule_unit_seconds
    ScheduleUnit.MINUTES -> R.string.schedule_unit_minutes
    ScheduleUnit.HOURS -> R.string.schedule_unit_hours
    ScheduleUnit.DAYS -> R.string.schedule_unit_days
    ScheduleUnit.WEEKS -> R.string.schedule_unit_weeks
}

@Composable
private fun ScheduleIssue(issue: ScheduleInputIssue) = ScheduleError(stringResource(when (issue) {
    ScheduleInputIssue.PROMPT -> R.string.schedule_invalid_prompt
    ScheduleInputIssue.AMOUNT -> R.string.schedule_invalid_amount
    ScheduleInputIssue.INTERVAL -> R.string.schedule_invalid_interval
    ScheduleInputIssue.TIMEZONE -> R.string.schedule_invalid_zone
    ScheduleInputIssue.DATE_TIME -> R.string.schedule_invalid_datetime
    ScheduleInputIssue.PAST -> R.string.schedule_invalid_past
    ScheduleInputIssue.DST_GAP -> R.string.schedule_invalid_gap
    ScheduleInputIssue.DST_OVERLAP -> R.string.schedule_invalid_overlap
    ScheduleInputIssue.CRON -> R.string.schedule_invalid_cron
    ScheduleInputIssue.ADVANCED -> R.string.schedule_invalid_advanced
}))

@Composable
private fun ScheduleError(text: String) = Text(text, color = MaterialTheme.colorScheme.error,
    style = MaterialTheme.typography.bodySmall)
