package dev.minios.ocremote.service

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dagger.hilt.android.AndroidEntryPoint
import dev.minios.ocremote.R
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.domain.model.AppAccentColor
import dev.minios.ocremote.domain.model.AppPalette
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.theme.OpenCodeTheme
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
    @Inject lateinit var settings: SettingsRepository
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(permissionNotificationContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The confirmation dialog owns the only visible surface/dim layer of this short-lived task.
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
            setContent {
                val appTheme by settings.appTheme.collectAsState(initial = "system")
                val dynamic by settings.dynamicColor.collectAsState(initial = SettingsRepository.DEFAULT_DYNAMIC_COLOR)
                val amoled by settings.amoledDark.collectAsState(initial = false)
                val accent by settings.accentColor.collectAsState(initial = AppAccentColor.DEFAULT)
                val palette by settings.palette.collectAsState(initial = AppPalette.DEFAULT)
                val dark = when (appTheme) {
                    "light" -> false
                    "dark" -> true
                    else -> isSystemInDarkTheme()
                }
                var confirmed by remember { mutableStateOf(false) }
                OpenCodeTheme(
                    darkTheme = dark,
                    dynamicColor = dynamic,
                    amoledDark = amoled,
                    accentColor = accent,
                    palette = palette,
                ) {
                    AppSettingsDialog(
                        title = stringResource(R.string.permission_always_confirm_title),
                        onDismissRequest = ::finish,
                        actions = {
                            AppDialogActions(
                                dismissText = stringResource(R.string.cancel),
                                confirmText = stringResource(R.string.permission_allow_always),
                                onDismiss = ::finish,
                                confirmEnabled = !confirmed,
                                onConfirm = {
                                    if (!confirmed) {
                                        confirmed = true
                                        // Dispatch only after explicit confirmation; the receiver owns its lifetime.
                                        val answer = permissionActionIntent(
                                            this@PermissionConfirmationActivity, token, PermissionNotificationDecision.ALWAYS,
                                        ).setClass(this@PermissionConfirmationActivity, PermissionActionReceiver::class.java)
                                            .putExtra("permission_confirmed", true)
                                        sendBroadcast(answer)
                                        finish()
                                    }
                                },
                            )
                        },
                    ) {
                        Text(message)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
