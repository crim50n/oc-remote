package dev.minios.ocremote.ui.components

import android.view.ContextThemeWrapper
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentDialog
import androidx.activity.addCallback
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCompositionContext
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.semantics.dialog
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

/**
 * Compose 1.7's platform-width-disabled Dialog measures to configuration.screenHeightDp and
 * uses a floating theme on API 31+. The floating decor can consume IME insets while that
 * fixed-height content still extends below the keyboard. Use a non-floating window and let
 * its ComposeView receive the actual window constraints and insets instead.
 */
@Composable
internal fun FullScreenAppWindow(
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
            val appWindow = requireNotNull(window)
            appWindow.requestFeature(Window.FEATURE_NO_TITLE)
            appWindow.setBackgroundDrawableResource(android.R.color.transparent)
            // Compose owns both directions of the transition and honors the duration scale.
            appWindow.setWindowAnimations(0)
            appWindow.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            WindowCompat.setDecorFitsSystemWindows(appWindow, false)
            appWindow.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            val parentFlags = (parent.rootView.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0
            if (parentFlags and WindowManager.LayoutParams.FLAG_SECURE != 0) {
                appWindow.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            val root = FullScreenAppView(context, appWindow) {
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
                ?.getChildAt(0) as? FullScreenAppView)?.disposeComposition()
        }
    }
}

private class FullScreenAppView(
    context: android.content.Context,
    override val window: Window,
    private val content: @Composable () -> Unit,
) : AbstractComposeView(context), DialogWindowProvider {
    @Composable
    override fun Content() = content()
}
