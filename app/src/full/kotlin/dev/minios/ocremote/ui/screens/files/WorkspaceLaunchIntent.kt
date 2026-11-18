package dev.minios.ocremote.ui.screens.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

internal fun workspaceLaunchIntent(context: Context, file: DownloadedWorkspaceFile, share: Boolean): Intent {
    if (!share && file.mime == "application/vnd.android.package-archive" && !context.packageManager.canRequestPackageInstalls()) {
        return Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
    }
    val intent = workspaceOpenIntent(file, share)
    return if (share) Intent.createChooser(intent, file.name) else intent
}
