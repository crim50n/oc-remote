package dev.minios.ocremote.data.update

import android.content.Context
import android.content.Intent
import dev.minios.ocremote.distribution.DistributionPolicy

/** Fails before inspecting files, package state or creating URI grants/intents. */
object UpdateInstaller {
    fun canRequestPackageInstalls(context: Context): Boolean = false
    fun unknownSourcesSettingsIntent(context: Context): Intent {
        DistributionPolicy.requireApkInstall()
        error("Unavailable")
    }
    fun createInstallIntent(context: Context, apkPath: String): Intent {
        DistributionPolicy.requireApkInstall()
        error("Unavailable")
    }
}
