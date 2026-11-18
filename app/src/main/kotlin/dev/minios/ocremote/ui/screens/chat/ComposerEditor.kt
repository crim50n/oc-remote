package dev.minios.ocremote.ui.screens.chat

import android.view.ContextThemeWrapper
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentDialog
import androidx.activity.addCallback
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCompositionContext
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dialog
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Maximize
import com.composables.icons.lucide.Minimize
import dev.minios.ocremote.R
import dev.minios.ocremote.ui.components.isAmoledTheme

@Composable
internal fun ComposerExpandButton(text: String, onExpand: () -> Unit) {
    if (text.isEmpty()) return
    IconButton(onClick = onExpand, modifier = Modifier.size(48.dp)) {
        Icon(
            Lucide.Maximize,
            contentDescription = stringResource(R.string.composer_expand),
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
        )
    }
}

/**
 * An alternate view of the SAME TextFieldValue, not a second draft. Every edit is published
 * immediately; close, Back and disposal have no save/copy/send operation to lose or duplicate.
 * The owner removes this dialog on session change. It intentionally has no send action.
 */
@Composable
internal fun FullScreenComposerEditor(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    isShellMode: Boolean,
    onClose: (restoreKeyboard: Boolean) -> Unit,
) {
    val focus = remember { FocusRequester() }
    val scroll = rememberScrollState()
    var viewportHeight by remember { mutableIntStateOf(0) }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var closing by remember { mutableStateOf(false) }
    val close: (Boolean) -> Unit = {
        closing = true
        onClose(it)
    }
    val title = stringResource(R.string.composer_editor_title)
    ComposerEditorWindow(
        // Android dismisses the IME before delivering the next Back to this dialog.
        onDismissRequest = { close(false) },
    ) {
        val keyboard = LocalSoftwareKeyboardController.current
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = if (isAmoledTheme()) Color.Black else MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { close(true) }) {
                        Icon(Lucide.Minimize, stringResource(R.string.composer_collapse))
                    }
                }
                HorizontalDivider()
                BasicTextField(
                    value = value,
                    // Focus cleanup during window removal must not overwrite the shared selection.
                    onValueChange = { if (!closing) onValueChange(it) },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(16.dp)
                        .onSizeChanged { viewportHeight = it.height }
                        .verticalScroll(scroll)
                        .focusRequester(focus)
                        .testTag("composer_fullscreen_text")
                        .semantics { contentDescription = title },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                        fontFamily = if (isShellMode) FontFamily.Monospace else FontFamily.Default,
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    onTextLayout = { textLayout = it },
                )
            }
        }
        LaunchedEffect(textLayout, value.selection, viewportHeight) {
            val layout = textLayout ?: return@LaunchedEffect
            // IME composition adds layout annotations; compare text, not those temporary spans.
            if (viewportHeight <= 0 || layout.layoutInput.text.text != value.text) return@LaunchedEffect
            val caret = layout.getCursorRect(value.selection.end.coerceIn(0, value.text.length))
            val target = when {
                caret.bottom > scroll.value + viewportHeight -> kotlin.math.ceil(caret.bottom).toInt() - viewportHeight
                caret.top < scroll.value -> caret.top.toInt()
                else -> scroll.value
            }
            scroll.scrollTo(target.coerceIn(0, scroll.maxValue))
        }
        LaunchedEffect(Unit) {
            focus.requestFocus()
            keyboard?.show()
        }
    }
}

/**
 * Compose 1.7's platform-width-disabled Dialog measures to configuration.screenHeightDp and
 * uses a floating theme on API 31+. The floating decor can consume IME insets while that
 * fixed-height content still extends below the keyboard. Use a non-floating window and let
 * its ComposeView receive the actual window constraints and insets instead.
 */
@Composable
private fun ComposerEditorWindow(
    onDismissRequest: () -> Unit,
    content: @Composable () -> Unit,
) {
    val parent = LocalView.current
    val composition = rememberCompositionContext()
    val currentContent by rememberUpdatedState(content)
    val currentDismiss by rememberUpdatedState(onDismissRequest)
    val dialog = remember(parent) {
        ComponentDialog(
            ContextThemeWrapper(parent.context, android.R.style.Theme_DeviceDefault_NoActionBar),
        ).apply {
            val editorWindow = requireNotNull(window)
            editorWindow.requestFeature(Window.FEATURE_NO_TITLE)
            editorWindow.setBackgroundDrawableResource(android.R.color.transparent)
            WindowCompat.setDecorFitsSystemWindows(editorWindow, false)
            editorWindow.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            val parentFlags = (parent.rootView.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0
            if (parentFlags and WindowManager.LayoutParams.FLAG_SECURE != 0) {
                editorWindow.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            val root = ComposerEditorView(context, editorWindow) {
                Box(Modifier.semantics { dialog() }) { currentContent() }
            }.apply {
                setParentCompositionContext(composition)
                setViewTreeLifecycleOwner(parent.findViewTreeLifecycleOwner())
                setViewTreeViewModelStoreOwner(parent.findViewTreeViewModelStoreOwner())
                setViewTreeSavedStateRegistryOwner(parent.findViewTreeSavedStateRegistryOwner())
            }
            setContentView(root, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            setCanceledOnTouchOutside(false)
            onBackPressedDispatcher.addCallback { currentDismiss() }
        }
    }
    DisposableEffect(dialog) {
        dialog.show()
        dialog.window?.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
        )
        onDispose {
            dialog.dismiss()
            (dialog.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
                ?.getChildAt(0) as? ComposerEditorView)?.disposeComposition()
        }
    }
}

private class ComposerEditorView(
    context: android.content.Context,
    override val window: Window,
    private val content: @Composable () -> Unit,
) : AbstractComposeView(context), DialogWindowProvider {
    @Composable
    override fun Content() = content()
}
