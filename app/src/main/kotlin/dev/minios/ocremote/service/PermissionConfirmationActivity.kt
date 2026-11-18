package dev.minios.ocremote.service

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.activity.ComponentActivity
import dagger.hilt.android.AndroidEntryPoint
import dev.minios.ocremote.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Notification Always has the very same confirmation and saved-rule scope as PermissionCard. */
@AndroidEntryPoint
class PermissionConfirmationActivity : ComponentActivity() {
    @Inject lateinit var notifications: PermissionNotifications
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var dialog: AlertDialog? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(permissionNotificationContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The AlertDialog owns the only visible surface/dim layer of this short-lived task.
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.setDimAmount(0f)
        val token = intent.getStringExtra("permission_token")
        if (token == null || intent.data?.toString() != permissionActionIdentity(token, "always")) {
            finish()
            return
        }
        scope.launch {
            val record = withContext(Dispatchers.IO) { runCatching { notifications.confirmation(token) }.getOrNull() }
            if (record == null) {
                notifications.dismiss(token)
                finish()
                return@launch
            }
            val message = buildString {
                append(getString(R.string.permission_always_confirm_message))
                if (record.always.isNotEmpty()) {
                    append("\n\n")
                    append(getString(R.string.permission_always_scope, record.always.joinToString(", ")))
                }
            }
            dialog = AlertDialog.Builder(this@PermissionConfirmationActivity)
                .setTitle(R.string.permission_always_confirm_title)
                .setMessage(message)
                .setNegativeButton(R.string.cancel) { _, _ -> finish() }
                .setPositiveButton(R.string.permission_allow_always) { _, _ ->
                    // Dispatch only after explicit confirmation; receiver owns bounded async lifetime.
                    val answer = permissionActionIntent(this@PermissionConfirmationActivity, token, PermissionNotificationDecision.ALWAYS)
                        .setClass(this@PermissionConfirmationActivity, PermissionActionReceiver::class.java)
                        .putExtra("permission_confirmed", true)
                    sendBroadcast(answer)
                    finish()
                }
                .setOnCancelListener { finish() }
                .show()
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        scope.cancel()
        super.onDestroy()
    }
}
