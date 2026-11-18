package dev.minios.ocremote.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

/** Explicit, non-exported receiver. Never starts a foreground service or an Activity trampoline. */
@AndroidEntryPoint
class PermissionActionReceiver : BroadcastReceiver() {
    @Inject lateinit var notifications: PermissionNotifications

    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.getStringExtra("permission_token") ?: return
        if (runCatching { UUID.fromString(token).toString() == token }.getOrDefault(false).not()) return
        val decision = PermissionNotificationDecision.entries.firstOrNull {
            it.name == intent.getStringExtra("permission_decision")
        } ?: return
        if (intent.action != "${context.packageName}.PERMISSION_${decision.name}" ||
            intent.data?.toString() != permissionActionIdentity(token, decision.wireValue)) return
        if (decision == PermissionNotificationDecision.ALWAYS && !intent.getBooleanExtra("permission_confirmed", false)) return
        val result = goAsync()
        scope.launch {
            try { notifications.answer(token, decision) }
            finally { result.finish() }
        }
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
