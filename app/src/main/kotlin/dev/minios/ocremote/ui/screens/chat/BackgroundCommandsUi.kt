package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.minios.ocremote.ui.components.AppCardShape
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.backIcon
import dev.minios.ocremote.ui.components.forwardIcon
import dev.minios.ocremote.ui.components.LoadingLine
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.theme.CodeTypography
import dev.minios.ocremote.R
import com.composables.icons.lucide.*

/** Localized by the chat's resource owner; no server prose supplies UI labels. */
internal data class BackgroundCommandsStrings(
    val title: String,
    val running: String,
    val completed: String,
    val succeeded: String,
    val failed: String,
    val cancelled: String,
    val unknown: String,
    val unavailable: String,
    val refreshFailed: String,
    val outputUnavailable: String,
    val outputPosition: (Long, Long) -> String,
    val empty: String,
    val refresh: String,
    val back: String,
    val close: String,
    val previous: String,
    val next: String,
) {
    fun status(value: BackgroundCommandStatus) = when (value) {
        BackgroundCommandStatus.RUNNING -> running
        BackgroundCommandStatus.COMPLETED -> completed
        BackgroundCommandStatus.SUCCEEDED -> succeeded
        BackgroundCommandStatus.FAILED -> failed
        BackgroundCommandStatus.CANCELLED -> cancelled
        BackgroundCommandStatus.UNKNOWN -> unknown
    }
}

internal interface BackgroundCommandPageActions {
    fun openCommand(key: BackgroundCommandKey, requireRunning: Boolean): Boolean
    fun close(key: BackgroundCommandKey)
    fun requestCancel(shown: BackgroundCommandItem)
    fun dismissConfirmation(key: BackgroundCommandKey): Boolean
    fun dismissCancel(target: BackgroundCommandCancellationTarget)
    fun confirmCancel(target: BackgroundCommandCancellationTarget)
    fun nextPage()
    fun previousPage()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BackgroundCommandPage(
    state: BackgroundCommandsState,
    selected: BackgroundCommandItem,
    owner: String?,
    strings: BackgroundCommandsStrings,
    actions: BackgroundCommandPageActions,
    interactive: Boolean,
) {
    val cancellationStatus = state.cancellationStatuses[selected.job.key]
    val confirm = state.cancelConfirmation
    val colors = MaterialTheme.colorScheme
    val clipboard = LocalClipboardManager.current
    val notice = when (cancellationStatus) {
        BackgroundCommandCancellationStatus.REQUESTED -> R.string.background_commands_cancel_requested
        BackgroundCommandCancellationStatus.UNCONFIRMED,
        BackgroundCommandCancellationStatus.REJECTED -> R.string.background_commands_cancel_unconfirmed
        BackgroundCommandCancellationStatus.NOT_VERIFIED -> R.string.background_commands_cancel_unverified
        BackgroundCommandCancellationStatus.UNSUPPORTED -> R.string.background_commands_cancel_unsupported
        else -> null
    }
    val hasPrevious = state.previousCursors.isNotEmpty()
    val hasNext = state.output?.let { it.cursor > state.outputStart && it.cursor < it.size } == true
    val canCancel = state.canCancel(selected.job.key)
    val cancelText = stringResource(R.string.background_commands_cancel_job)
    val listState = rememberLazyListState()
    LaunchedEffect(state.selected, state.outputStart, confirm) { listState.scrollToItem(0) }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().testTag("background-commands-list"),
            contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 8.dp),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            userScrollEnabled = interactive,
        ) {
            if (confirm != null) {
                item("confirm") {
                    Text(stringResource(R.string.background_commands_cancel_confirm),
                        Modifier.fillMaxWidth().padding(horizontal = 4.dp), style = MaterialTheme.typography.labelLarge)
                }
                return@LazyColumn
            }
            if (state.refreshing || state.detailLoading || cancellationStatus == BackgroundCommandCancellationStatus.SUBMITTING)
                item("loading") { LoadingLine(Modifier.fillMaxWidth()) }
            if (!state.connected) item("offline") { BackgroundWorkNotice(strings.unknown) }
            if (state.supported == false) item("unsupported") { BackgroundWorkNotice(strings.unavailable) }
            if (state.refreshFailed) item("refresh-error") { BackgroundWorkNotice(strings.refreshFailed, colors.error) }
            if (owner != null) item("owner") { BackgroundWorkSection(owner) }
            item("command") { BackgroundCommandCodeCard(selected.job.command, interactive) }
            item("status") {
                BackgroundWorkSection(
                    strings.status(selected.status),
                    color = if (selected.status == BackgroundCommandStatus.FAILED) colors.error else colors.onSurfaceVariant,
                )
            }
            if (notice != null && (selected.status in setOf(BackgroundCommandStatus.RUNNING, BackgroundCommandStatus.UNKNOWN) ||
                    cancellationStatus == BackgroundCommandCancellationStatus.UNSUPPORTED ||
                    cancellationStatus == BackgroundCommandCancellationStatus.NOT_VERIFIED)
            ) item("cancel-status") { BackgroundWorkNotice(stringResource(notice)) }
            if (state.outputUnavailable) item("output-error") { BackgroundWorkNotice(strings.outputUnavailable, colors.error) }
            state.output?.let { output ->
                item("position") { BackgroundWorkSection(strings.outputPosition(output.cursor, output.size)) }
                item("output") { BackgroundCommandCodeCard(output.output, interactive) }
            }
        }
        val output = state.output?.output?.takeIf { it.isNotEmpty() }
        if (confirm != null) {
            if (interactive) AppDialogActions(
                dismissText = strings.back,
                confirmText = cancelText,
                onDismiss = { actions.dismissCancel(confirm) },
                onConfirm = { actions.confirmCancel(confirm) },
                confirmEnabled = canCancel,
                destructiveConfirm = true,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        } else if (hasPrevious || hasNext || canCancel || output != null) {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                if (hasPrevious || hasNext) Row {
                    BackgroundWorkIconButton(backIcon(), strings.previous, onClick = actions::previousPage,
                        enabled = interactive && state.connected && !state.detailLoading && hasPrevious)
                    BackgroundWorkIconButton(forwardIcon(), strings.next, onClick = actions::nextPage,
                        enabled = interactive && state.connected && !state.detailLoading && hasNext)
                }
                if (output != null) BackgroundWorkIconButton(
                    Lucide.Copy, stringResource(R.string.chat_copy),
                    onClick = { clipboard.setText(AnnotatedString(output)) }, enabled = interactive,
                )
                if (canCancel) AppSecondaryButton(
                    onClick = { actions.requestCancel(selected) }, enabled = interactive, destructive = true,
                ) { Text(cancelText) }
            }
        }
    }
}

@Composable
private fun BackgroundCommandCodeCard(text: String, interactive: Boolean) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = AppCardShape,
        color = if (isAmoledTheme()) colors.onSurface.copy(alpha = 0.08f) else colors.surfaceVariant.copy(alpha = 0.42f),
    ) {
        val code: @Composable () -> Unit = {
            Text(text, Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                color = colors.onSurface,
                style = CodeTypography.copy(fontSize = 12.sp, lineHeight = 17.sp, textDirection = TextDirection.Ltr))
        }
        if (interactive) SelectionContainer { code() } else code()
    }
}
