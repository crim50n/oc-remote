package dev.minios.ocremote.service

import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.minios.ocremote.data.repository.ServerConnectionCommands
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AndroidServerConnectionCommands @Inject constructor(
    @ApplicationContext private val context: Context,
) : ServerConnectionCommands {
    override fun connect(serverId: String, onAdmissionFinished: (() -> Unit)?) =
        dispatch(OpenCodeConnectionService.ACTION_CONNECT, serverId, onFinished = onAdmissionFinished?.let { { _: Int -> it() } })

    override fun connectRevision(serverId: String, revision: String, onAdmissionFinished: (Boolean) -> Unit) {
        require(revision.isNotBlank())
        dispatch(OpenCodeConnectionService.ACTION_CONNECT, serverId, revision) { code ->
            onAdmissionFinished(code == OpenCodeConnectionService.RESULT_CONNECTION_ADMITTED)
        }
    }

    override fun disconnect(serverId: String, onProcessed: (() -> Unit)?) =
        dispatch(OpenCodeConnectionService.ACTION_DISCONNECT, serverId, onFinished = onProcessed?.let { { _: Int -> it() } })

    private fun dispatch(action: String, serverId: String, revision: String? = null, onFinished: ((Int) -> Unit)?) {
        require(serverId.isNotBlank())
        val intent = serviceIntent(context).setAction(action)
            .putExtra(OpenCodeConnectionService.EXTRA_SERVER_ID, serverId)
        if (revision != null) intent.putExtra(OpenCodeConnectionService.EXTRA_CONNECTION_REVISION, revision)
        if (onFinished != null) {
            val completion = object : ResultReceiver(Handler(Looper.getMainLooper())) {
                override fun onReceiveResult(resultCode: Int, resultData: Bundle?) = onFinished(resultCode)
            }
            intent.putExtra(OpenCodeConnectionService.EXTRA_COMMAND_COMPLETED, completion)
        }
        // A visible client does not need a foreground-service start: push-only profiles can
        // open their SSE streams without ever posting the persistent connection notification.
        // An exempt background caller still uses the platform's foreground-service path.
        try {
            context.startService(intent)
        } catch (_: IllegalStateException) {
            ContextCompat.startForegroundService(
                context, intent.putExtra(OpenCodeConnectionService.EXTRA_FOREGROUND_START, true),
            )
        }
    }

    companion object {
        private fun serviceIntent(context: Context) = Intent(context, OpenCodeConnectionService::class.java)

        // Home's existing binding is for state observation and service-owned auto-connect, not commands.
        internal fun bindForObservation(context: Context, connection: ServiceConnection): Boolean =
            context.bindService(serviceIntent(context), connection, Context.BIND_AUTO_CREATE)

        internal fun unbindFromObservation(context: Context, connection: ServiceConnection) =
            context.unbindService(connection)
    }
}
