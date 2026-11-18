package dev.minios.ocremote.data.repository

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap
import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure

/** Private, one-shot PendingIntent result bridge. Nothing is read from Termux private files. */
class TermuxCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.data?.lastPathSegment ?: return
        val waiter = pending.remove(token) ?: return
        runCatching {
            val result = intent.getBundleExtra("result")
            // Typed reads distinguish absent/malformed numbers from real -1 success.
            @Suppress("DEPRECATION")
            fun value(key: String): Any? = result?.get(key)
            val stdout = value("stdout") as? String
            val length = value("stdout_original_length")
            val originalLength = (length as? String)?.toLongOrNull()
            // Do not read errmsg/stderr; they can include the full command and credentials.
            acceptedTermuxOutput(value("exitCode") as? Int, value("err") as? Int, stdout.orEmpty(), originalLength,
                lengthValid = (length == null || (originalLength != null && originalLength >= 0)) &&
                    (value("stdout") == null || stdout != null))
        }
            .onSuccess { waiter.complete(it) }
            .onFailure { waiter.completeExceptionally(if (it is LocalRuntimeProbeException) it
                else LocalRuntimeProbeException(LocalRuntimeProbeFailure.INVALID_STATUS)) }
    }

    companion object {
        internal val pending = ConcurrentHashMap<String, CompletableDeferred<String?>>()
    }
}
