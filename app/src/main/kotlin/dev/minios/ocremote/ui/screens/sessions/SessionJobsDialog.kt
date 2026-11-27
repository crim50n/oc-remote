package dev.minios.ocremote.ui.screens.sessions

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.ServerShellJob
import dev.minios.ocremote.ui.components.AppPrimaryButton

/** Dedicated non-interactive command surface; not the session's transfer-to-background action. */
@Composable
internal fun SessionJobsDialog(state: SessionDetailsUiState, connected: Boolean, manager: SessionDetailsManager) {
    DetailsLifecycle(connected, manager)
    var removing by remember(state.target, state.selectedJob?.id) { mutableStateOf<ServerShellJob?>(null) }
    var prepare by remember(state.target) { mutableStateOf(false) }
    var discard by remember(state.target) { mutableStateOf(false) }
    val enabled = connected && !state.working && state.jobsContextAvailable && state.availability?.allowsActions != false
    val selected = state.selectedJob
    SessionDetailsSurface(stringResource(R.string.session_jobs_title), state.loading || state.working,
        onClose = manager::close, onBack = {
            when {
                state.creatingJob -> manager.keepCommandDraft()
                selected != null -> manager.selectJob(null)
                else -> manager.setPanel(SessionDetailsPanel.OVERVIEW)
            }
        }, onRefresh = { manager.refresh(force = true) }, refreshEnabled = enabled && !state.loading) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("jobs-content"),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { SessionDetailsScope(state) }
            item { SessionDetailsNotices(state, connected) }
            if (state.target != null && !state.jobsContextAvailable) item {
                DetailsError(stringResource(R.string.workspace_context_unavailable))
            }
            item { Text(stringResource(R.string.jobs_ux_scope)) }
            when {
                state.creatingJob -> item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.jobs_ux_create_help))
                        if (state.commandContextChanged) {
                            DetailsError(stringResource(R.string.details_ux_draft_moved))
                            state.commandTarget?.let { Text(stringResource(R.string.details_ux_original_directory, it.directory)) }
                        }
                        if (state.commandUncertain) DetailsError(stringResource(R.string.jobs_ux_uncertain))
                        OutlinedTextField(state.command, manager::updateCommand,
                            Modifier.fillMaxWidth().testTag("job-command"), enabled = !state.working && !state.commandUncertain,
                            label = { Text(stringResource(R.string.session_jobs_command)) }, minLines = 5, maxLines = 18)
                        if (state.commandContextChanged || state.commandUncertain) {
                            TextButton(onClick = { prepare = true }, enabled = enabled) { Text(stringResource(R.string.jobs_ux_prepare_command)) }
                        }
                        DetailsActions {
                            TextButton(onClick = { discard = true }, enabled = !state.working && !state.commandUncertain) { Text(stringResource(R.string.details_ux_discard)) }
                            TextButton(onClick = manager::keepCommandDraft) { Text(stringResource(R.string.details_ux_keep_draft)) }
                            AppPrimaryButton(onClick = { manager.createJob(state.command) {} },
                                enabled = enabled && !state.commandUncertain && !state.commandContextChanged && state.command.isNotBlank(),
                                modifier = Modifier.testTag("job-run")) { Text(stringResource(R.string.session_jobs_run)) }
                        }
                    }
                }
                selected != null -> {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            DetailsPagedText(selected.command, monospace = true)
                            Text(jobStatus(selected), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(R.string.jobs_ux_working_directory, selected.cwd))
                            Text(stringResource(R.string.jobs_ux_shell, selected.shell))
                            Text(stringResource(R.string.jobs_ux_started, detailsDate(selected.time.started)))
                            selected.time.completed?.let { Text(stringResource(R.string.jobs_ux_completed, detailsDate(it))) }
                            selected.exit?.let { Text(stringResource(R.string.jobs_ux_exit, java.math.BigDecimal.valueOf(it).stripTrailingZeros().toPlainString())) }
                            Text(stringResource(R.string.jobs_ux_output_file, selected.file), style = MaterialTheme.typography.bodySmall)
                            if (state.jobMissing) DetailsError(stringResource(R.string.jobs_ux_missing))
                            TextButton(onClick = { removing = selected }, enabled = enabled && !state.jobMissing && !state.loading) {
                                Text(stringResource(if (selected.status == "running") R.string.jobs_ux_stop_remove else R.string.jobs_ux_remove_output))
                            }
                            Text(stringResource(R.string.jobs_ux_combined_output), style = MaterialTheme.typography.titleMedium)
                            state.jobOutput?.let { output ->
                                Text(stringResource(R.string.jobs_ux_output_position, state.jobPage + 1, output.cursor, output.size), style = MaterialTheme.typography.bodySmall)
                                if (output.truncated) Text(stringResource(R.string.persistent_truncated))
                                if (output.output.isEmpty()) Text(stringResource(R.string.jobs_ux_no_output))
                                else DetailsPagedText(output.output, monospace = true)
                            }
                            DetailsActions {
                                TextButton(onClick = manager::previousJobOutput, enabled = enabled && !state.loading && state.jobPage > 0) {
                                    Text(stringResource(R.string.workspace_previous_page))
                                }
                                TextButton(onClick = manager::nextJobOutput,
                                    enabled = enabled && !state.loading && state.jobOutput?.let { it.cursor < it.size && it.cursor > state.jobOutputStart } == true) {
                                    Text(stringResource(R.string.workspace_next_page))
                                }
                            }
                        }
                    }
                }
                else -> {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.jobs_ux_list_help), style = MaterialTheme.typography.bodySmall)
                            AppPrimaryButton(onClick = manager::editCommand, enabled = !state.working,
                                modifier = Modifier.testTag("job-new")) {
                                Text(stringResource(if (state.command.isBlank() && !state.commandUncertain) R.string.jobs_ux_new_command else R.string.details_ux_continue_draft))
                            }
                        }
                    }
                    if (state.jobsContextAvailable && state.jobs.isEmpty() && !state.loading && !state.refreshError) item { Text(stringResource(R.string.session_jobs_empty)) }
                    items(state.jobs, key = { it.id }) { job ->
                        DetailsNavigationRow(job.command.take(400), "${jobStatus(job)}\n${job.cwd}", onClick = { manager.selectJob(job) })
                    }
                }
            }
        }
    }
    removing?.let { job ->
        val captured = state.target
        // DELETE is the contract's only removal operation. Running removal also releases/kills the process.
        DetailsConfirm(stringResource(if (job.status == "running") R.string.jobs_ux_stop_confirm else R.string.jobs_ux_remove_confirm),
            stringResource(if (job.status == "running") R.string.jobs_ux_stop_remove else R.string.jobs_ux_remove_output), enabled,
            onDismiss = { removing = null }, onConfirm = { manager.removeJob(job, captured); removing = null })
    }
    if (prepare) DetailsConfirm(stringResource(R.string.jobs_ux_prepare_confirm), stringResource(R.string.jobs_ux_prepare_command), enabled,
        onDismiss = { prepare = false }, onConfirm = { manager.prepareAnotherCommand(); prepare = false })
    if (discard) DetailsConfirm(stringResource(R.string.details_ux_discard_confirm), stringResource(R.string.details_ux_discard), !state.working,
        onDismiss = { discard = false }, onConfirm = { manager.discardCommand(); discard = false })
}

@Composable
private fun jobStatus(job: ServerShellJob): String = stringResource(when (job.status) {
    "running" -> R.string.jobs_ux_running
    "exited" -> if (job.exit == null) R.string.jobs_ux_exited_unknown else if (job.exit == 0.0) R.string.jobs_ux_succeeded else R.string.jobs_ux_failed
    "timeout" -> R.string.jobs_ux_timeout
    "killed" -> R.string.jobs_ux_killed
    else -> R.string.jobs_ux_unknown
})
