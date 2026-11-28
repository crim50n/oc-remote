package dev.minios.ocremote.ui.screens.files

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSnackbarHost
import dev.minios.ocremote.ui.components.LoadingLine
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.components.ServerConnectionBanner
import dev.minios.ocremote.ui.components.backIcon
import kotlin.math.ceil

/** An in-place workspace page, never a dialog or a second independently saved draft. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceFileEditorSurface(
    state: WorkspaceFileEditorState,
    connected: Boolean,
    connecting: Boolean = false,
    fileChanged: Boolean = false,
    wordWrap: Boolean = true,
    onWordWrap: (Boolean) -> Unit,
    onEdit: (Long, String) -> Unit,
    onRecover: (Long, Long) -> Unit,
    onSave: () -> Unit,
    onClose: () -> Unit,
    onConnect: () -> Unit = {},
    snackbarHost: SnackbarHostState = remember { SnackbarHostState() },
) {
    val draft = state.draft ?: return
    val session = state.editor ?: return
    val saving = draft.saveStatus == WorkspaceFileSaveStatus.PENDING
    val canSave = connected && state.pending == null && !saving
    val keyboard = LocalSoftwareKeyboardController.current
    val close = { keyboard?.hide(); onClose() }
    BackHandler(onBack = close)
    var field by rememberSaveable(draft.id, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(draft.text))
    }
    if (field.text != draft.text) field = TextFieldValue(draft.text,
        TextRange(field.selection.start.coerceAtMost(draft.text.length), field.selection.end.coerceAtMost(draft.text.length)))
    val focus = remember { FocusRequester() }
    val vertical = rememberScrollState()
    val horizontal = rememberScrollState()
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val saveLabel = stringResource(R.string.workspace_save_server)
    val desktop = LocalSettingsDesktopLayout.current
    val save = { if (canSave) onSave() }
    Scaffold(modifier = Modifier.fillMaxSize().imePadding().testTag("workspaceEditorPage"),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { AppSnackbarHost(snackbarHost) },
        bottomBar = {
            if (!desktop) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    Column(Modifier.fillMaxWidth().windowInsetsPadding(
                        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
                    )) {
                        HorizontalDivider()
                        AppPrimaryButton(
                            onClick = save,
                            enabled = canSave,
                            modifier = Modifier.align(Alignment.End)
                                .padding(horizontal = 12.dp, vertical = 4.dp).testTag("workspaceEditorSave"),
                        ) {
                            Text(saveLabel)
                        }
                    }
                }
            }
        },
        topBar = {
            TopAppBar(title = { Column {
                Text(draft.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(draft.target.path, style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } }, navigationIcon = { IconButton(onClick = close) { Icon(backIcon(), stringResource(R.string.back)) } },
                actions = {
                    IconButton(onClick = { onWordWrap(!wordWrap) }) {
                        Icon(Lucide.WrapText, stringResource(R.string.workspace_word_wrap),
                            tint = if (wordWrap) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (desktop) TooltipBox(positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                        tooltip = { PlainTooltip { Text(saveLabel) } }, state = rememberTooltipState()) {
                        IconButton(onClick = save, enabled = canSave,
                            modifier = Modifier.testTag("workspaceEditorSave")) {
                            Icon(Lucide.Save, saveLabel, tint = if (canSave) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
                        }
                    }
                }, colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface))
        }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            if (!connected) ServerConnectionBanner(connecting, onConnect)
            if (saving) LoadingLine()
            val notices = state.recoverableDrafts.isNotEmpty() || draft.recoveredFromDraftId != null ||
                fileChanged || draft.saveStatus != WorkspaceFileSaveStatus.IDLE
            if (notices) Column(Modifier.fillMaxWidth().heightIn(max = 120.dp).verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                state.recoverableDrafts.forEach { source ->
                    Text(source.name, style = MaterialTheme.typography.labelLarge)
                    Text(source.text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { onRecover(source.id, session.id) },
                        enabled = connected && state.pending == null && draft.revision == 0L) {
                        Text(stringResource(R.string.chat_pending_copy))
                    }
                }
                if (draft.recoveredFromDraftId != null) Text(stringResource(R.string.chat_pending_copy),
                    style = MaterialTheme.typography.labelMedium)
                if (fileChanged) Text(stringResource(R.string.workspace_edit_changed),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                when (draft.saveStatus) {
                    WorkspaceFileSaveStatus.PENDING -> Text(stringResource(R.string.transfer_saving), style = MaterialTheme.typography.bodySmall)
                    WorkspaceFileSaveStatus.ERROR -> Text(stringResource(R.string.workspace_file_save_failed),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    WorkspaceFileSaveStatus.SUCCESS -> Text(stringResource(R.string.workspace_file_saved), style = MaterialTheme.typography.bodySmall)
                    WorkspaceFileSaveStatus.IDLE -> Unit
                }
            }
            BasicTextField(value = field, onValueChange = { value ->
                if (!saving) { field = value; onEdit(draft.id, value.text) }
            }, modifier = Modifier.weight(1f).fillMaxWidth().padding(16.dp)
                .onSizeChanged { viewport = it }.verticalScroll(vertical)
                .then(if (!wordWrap) Modifier.horizontalScroll(horizontal) else Modifier)
                .focusRequester(focus).testTag("workspaceEditorText")
                .semantics { contentDescription = draft.name }
                .onPreviewKeyEvent { event ->
                    if (event.key == Key.S && (event.isCtrlPressed || event.isMetaPressed)) {
                        if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0 && canSave) onSave()
                        true
                    } else false
                }, readOnly = saving,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface,
                    fontFamily = FontFamily.Monospace), cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default, autoCorrectEnabled = false),
                onTextLayout = { layout = it })
        }
    }
    // Keep the actual caret visible in the activity viewport when the IME/window shrinks.
    LaunchedEffect(layout, field.selection, viewport, wordWrap) {
        val measured = layout ?: return@LaunchedEffect
        if (viewport.height <= 0 || measured.layoutInput.text.text != field.text) return@LaunchedEffect
        val caret = measured.getCursorRect(field.selection.end.coerceIn(0, field.text.length))
        val y = when {
            caret.bottom > vertical.value + viewport.height -> ceil(caret.bottom).toInt() - viewport.height
            caret.top < vertical.value -> caret.top.toInt()
            else -> vertical.value
        }
        vertical.scrollTo(y.coerceIn(0, vertical.maxValue))
        if (!wordWrap) {
            val x = when {
                caret.right > horizontal.value + viewport.width -> ceil(caret.right).toInt() - viewport.width
                caret.left < horizontal.value -> caret.left.toInt()
                else -> horizontal.value
            }
            horizontal.scrollTo(x.coerceIn(0, horizontal.maxValue))
        }
    }
    LaunchedEffect(draft.id) { focus.requestFocus() }
}
