package dev.minios.ocremote.distribution

import dev.minios.ocremote.BuildConfig
import java.net.URI

/** Compile-time distribution boundary. Persisted/synced preferences cannot grant these capabilities. */
object DistributionPolicy {
    const val LOCAL_RUNTIME = !BuildConfig.IS_PLAY
    const val APK_INSTALL = !BuildConfig.IS_PLAY
    const val SELF_UPDATE = !BuildConfig.IS_PLAY
    const val SERVER_GUI = !BuildConfig.IS_PLAY
    const val PLAY_LISTING = "https://play.google.com/store/apps/details?id=dev.minios.ocremote.play"

    fun requireLocalRuntime() = check(LOCAL_RUNTIME) { "Local runtime management is unavailable in this distribution" }
    fun requireApkInstall() = check(APK_INSTALL) { "APK installation is unavailable in this distribution" }
    fun requireSelfUpdate() = check(SELF_UPDATE) { "Self updates are unavailable in this distribution" }

    fun allowsTransport(value: String, play: Boolean = BuildConfig.IS_PLAY): Boolean {
        if (!play) return true
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (uri.rawUserInfo != null || uri.host.isNullOrBlank()) return false
        return when (uri.scheme?.lowercase()) {
            "https", "wss" -> true
            "http", "ws" -> uri.host.lowercase() in setOf("localhost", "127.0.0.1", "[::1]", "::1")
            else -> false
        }
    }

    fun requireTransport(value: String) = require(allowsTransport(value)) {
        "This distribution requires HTTPS/WSS except for loopback connections"
    }
}
