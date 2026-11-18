package dev.minios.ocremote.ui.screens.files

import android.content.Context
import android.content.Intent

internal fun workspaceLaunchIntent(context: Context, file: DownloadedWorkspaceFile, share: Boolean): Intent {
    // workspaceOpenIntent rejects APK Open before parsing the URI or building any grant/intent.
    val intent = workspaceOpenIntent(file, share)
    return if (share) Intent.createChooser(intent, file.name) else intent
}
