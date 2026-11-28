package dev.minios.ocremote.ui.screens.chat

import android.app.Activity
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mikepenz.markdown.m3.Markdown
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.FeatureAvailability
import dev.minios.ocremote.logging.AppLogger
import dev.minios.ocremote.ui.components.ApiFeatureMessage
import dev.minios.ocremote.ui.components.AppDialogShape
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.ResizeFloatingDialogForIme
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.appDialogContainerColor
import dev.minios.ocremote.ui.components.rememberVisibleWindowSize
import dev.minios.ocremote.ui.screens.server.GenerationUiState

/** A separate working surface, never a synthetic message in the conversation timeline. */
@Composable
internal fun SideQuestionDialog(
    state: GenerationUiState,
    target: SideQuestionTarget?,
    controller: SideQuestionController,
    connected: Boolean,
) {
    val desktop = LocalSettingsDesktopLayout.current
    val window = rememberVisibleWindowSize()
    val roomy = desktop && window.width >= 840.dp
    val clipboard = LocalClipboardManager.current
    var exportError by remember { mutableStateOf(false) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        controller.generation.completeExport(result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK })
    }
    fun export() {
        val snapshot = controller.generation.prepareTextExport() ?: return
        exportError = false
        try {
            saver.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(snapshot.mime).putExtra(Intent.EXTRA_TITLE, snapshot.name))
        } catch (e: Exception) {
            AppLogger.e("SideQuestion", "Cannot open answer export destination", IllegalStateException(e.javaClass.simpleName))
            controller.generation.cancelExport()
            exportError = true
        }
    }

    // Compose 1.7 uses the resize mode for decorFitsSystemWindows = false below API 31.
    val fitPhoneWindow = !desktop && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    Dialog(
        onDismissRequest = controller::close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = fitPhoneWindow),
    ) {
        val viewport = if (fitPhoneWindow) {
            ResizeFloatingDialogForIme()
            // The full-width floating Dialog otherwise measures to screenHeightDp even when the
            // native window resizes. Its visible frame already excludes the keyboard and system bars.
            Modifier.heightIn(max = rememberVisibleWindowSize().height).fillMaxSize()
        } else {
            Modifier.fillMaxSize().systemBarsPadding().imePadding()
        }
        Box(viewport.padding(if (roomy) 24.dp else 0.dp), contentAlignment = Alignment.Center) {
            Surface(Modifier.widthIn(max = 1120.dp).fillMaxWidth().fillMaxHeight(),
                shape = if (roomy) AppDialogShape else androidx.compose.ui.graphics.RectangleShape,
                color = appDialogContainerColor(), border = appAmoledBorder()) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.side_question_title), Modifier.weight(1f),
                            style = MaterialTheme.typography.titleLarge)
                        if (desktop) TextButton(onClick = controller::close) { Text(stringResource(R.string.close)) }
                    }
                    HorizontalDivider()
                    if (roomy) {
                        Row(Modifier.weight(1f)) {
                            LazyColumn(Modifier.weight(0.42f).fillMaxHeight(), contentPadding = PaddingValues(20.dp)) {
                                item { SideQuestionEditor(state, target, controller, connected, inlineActions = true) }
                            }
                            VerticalDivider()
                            LazyColumn(Modifier.weight(0.58f).fillMaxHeight(), contentPadding = PaddingValues(24.dp)) {
                                item { SideQuestionAnswer(state, target,
                                    onCopy = { controller.generation.copyText { clipboard.setText(AnnotatedString(it)) } },
                                    onExport = ::export) }
                            }
                        }
                    } else {
                        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(20.dp)) {
                            item { SideQuestionEditor(state, target, controller, connected, inlineActions = desktop) }
                            item { HorizontalDivider() }
                            item { SideQuestionAnswer(state, target,
                                onCopy = { controller.generation.copyText { clipboard.setText(AnnotatedString(it)) } },
                                onExport = ::export) }
                        }
                    }
                    if (exportError) Text(stringResource(R.string.generation_error),
                        Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                    if (!desktop) {
                        HorizontalDivider()
                        SideQuestionRequestActions(
                            state, target, controller, connected,
                            closeInFooter = true,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SideQuestionEditor(
    state: GenerationUiState,
    target: SideQuestionTarget?,
    controller: SideQuestionController,
    connected: Boolean,
    inlineActions: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(state.prompt, controller::setQuestion, Modifier.fillMaxWidth(),
            enabled = !state.busy, minLines = 2, maxLines = 8,
            label = { Text(stringResource(R.string.side_question_question)) })
        Text(stringResource(R.string.side_question_hint), style = MaterialTheme.typography.bodySmall)
        SideQuestionConfiguration(target)
        if (!connected) Text(stringResource(R.string.chat_server_disconnected), color = MaterialTheme.colorScheme.error)
        if (target == null) Text(stringResource(R.string.side_question_context_unavailable), color = MaterialTheme.colorScheme.error)
        if (inlineActions) SideQuestionRequestActions(state, target, controller, connected)
        if (state.busy) {
            dev.minios.ocremote.ui.components.ActivityIndicatorLine()
            Text(stringResource(R.string.side_question_pending), style = MaterialTheme.typography.bodySmall)
        } else if (state.contextRequest != null && state.contextResult?.request != state.contextRequest && !state.error && !state.invalidInput) {
            Text(stringResource(R.string.side_question_interrupted), style = MaterialTheme.typography.bodySmall)
        }
        if (state.error) {
            if (state.availability == FeatureAvailability.UNKNOWN) {
                Text(stringResource(if (state.contextRequestFailed) R.string.side_question_error else R.string.generation_error),
                    color = MaterialTheme.colorScheme.error)
            } else ApiFeatureMessage(state.availability)
            state.errorKind?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        if (state.invalidInput) Text(stringResource(R.string.generation_invalid), color = MaterialTheme.colorScheme.error)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SideQuestionRequestActions(
    state: GenerationUiState,
    target: SideQuestionTarget?,
    controller: SideQuestionController,
    connected: Boolean,
    closeInFooter: Boolean = false,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, if (closeInFooter) Alignment.End else Alignment.Start),
    ) {
        if (closeInFooter) TextButton(onClick = controller::close) { Text(stringResource(R.string.close)) }
        AppPrimaryButton(controller::ask,
            enabled = connected && target != null && !state.busy && !state.exporting && state.prompt.isNotBlank()) {
            Text(stringResource(if (state.contextRequestFailed && state.contextRequest?.question == state.prompt)
                R.string.side_question_retry else R.string.side_question_ask))
        }
        if (state.busy || state.exporting) AppSecondaryButton(controller.generation::cancel) {
            Text(stringResource(R.string.cancel))
        }
    }
}

@Composable
private fun SideQuestionConfiguration(target: SideQuestionTarget?) {
    val unknown = stringResource(R.string.side_question_server_selected)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.side_question_configuration), style = MaterialTheme.typography.labelLarge)
        SelectionContainer {
            Column {
                Text(stringResource(R.string.side_question_provider, target?.providerId ?: unknown))
                Text(stringResource(R.string.side_question_model, target?.modelId ?: unknown))
                Text(stringResource(R.string.side_question_variant, target?.variant ?: unknown))
                Text(stringResource(R.string.side_question_agent, target?.agent ?: unknown))
                target?.let {
                    Text(stringResource(R.string.side_question_session, it.sessionId), style = MaterialTheme.typography.bodySmall)
                    Text(it.directory, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SideQuestionAnswer(state: GenerationUiState, target: SideQuestionTarget?, onCopy: () -> Unit, onExport: () -> Unit) {
    val result = state.text
    val metadata = state.contextResult
    var page by remember(result) { mutableIntStateOf(0) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.side_question_answer), style = MaterialTheme.typography.titleMedium)
        if (result == null || metadata == null) {
            Text(stringResource(R.string.side_question_answer_hint), style = MaterialTheme.typography.bodyMedium)
            return@Column
        }
        // The draft can change and a retry can fail. An answer always keeps its actual question/configuration.
        SelectionContainer { Text(metadata.request.question, style = MaterialTheme.typography.titleSmall) }
        val resultTarget = metadata.request.identity as? SideQuestionTarget
        if (resultTarget != target) Text(stringResource(R.string.side_question_previous_context),
            color = MaterialTheme.colorScheme.tertiary)
        SideQuestionConfiguration(resultTarget)
        Text(stringResource(R.string.side_question_duration, metadata.durationMillis / 1000.0),
            style = MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        val pages = ((result.length + 8191) / 8192).coerceAtLeast(1)
        val shownPage = page.coerceIn(0, pages - 1)
        val preview = result.substring(shownPage * 8192, minOf((shownPage + 1) * 8192, result.length))
        if (preview.isBlank()) Text(stringResource(R.string.side_question_empty_answer))
        else SelectionContainer { Markdown(content = preview, modifier = Modifier.fillMaxWidth()) }
        if (pages > 1) {
            Text(stringResource(R.string.side_question_paged), style = MaterialTheme.typography.bodySmall)
            FlowRow(verticalArrangement = Arrangement.Center) {
                TextButton(onClick = { page = shownPage - 1 }, enabled = shownPage > 0) {
                    Text(stringResource(R.string.workspace_previous_page))
                }
                Text("${shownPage + 1} / $pages", Modifier.padding(12.dp))
                TextButton(onClick = { page = shownPage + 1 }, enabled = shownPage + 1 < pages) {
                    Text(stringResource(R.string.workspace_next_page))
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppSecondaryButton(onCopy) { Text(stringResource(R.string.generation_copy_complete)) }
            AppSecondaryButton(onExport, enabled = !state.busy && !state.exporting) {
                Text(stringResource(R.string.generation_export_text))
            }
        }
        if (state.copyTooLarge) Text(stringResource(R.string.generation_copy_limit), color = MaterialTheme.colorScheme.error)
        if (state.exporting) dev.minios.ocremote.ui.components.LoadingLine(Modifier.fillMaxWidth())
        if (state.saved) Text(stringResource(R.string.generation_saved))
    }
}
