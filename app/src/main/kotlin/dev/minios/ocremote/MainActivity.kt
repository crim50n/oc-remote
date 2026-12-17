package dev.minios.ocremote

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.ServerConnectionCommands
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.voice.PhoneVoiceKeyStore
import dev.minios.ocremote.data.voice.VoicePreferences
import dev.minios.ocremote.domain.model.InterfaceColors
import dev.minios.ocremote.service.OpenCodeConnectionService
import dev.minios.ocremote.ui.navigation.ACTION_OPEN_PUSH_SESSION
import dev.minios.ocremote.ui.navigation.NavGraph
import dev.minios.ocremote.ui.navigation.SessionNotificationDelivery
import dev.minios.ocremote.ui.navigation.notificationSessionTarget
import dev.minios.ocremote.ui.navigation.pushNotificationSessionTarget
import dev.minios.ocremote.ui.screens.chat.ChatTouchTraceWindow
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import dev.minios.ocremote.ui.theme.appThemeUsesDarkColors
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID
import javax.inject.Inject

/** Unresolved saved-profile target from a notification tap. Push taps also carry their enrollment revision. */
data class SessionDeepLink(
    val serverId: String,
    val sessionId: String,
    val deliveryId: String,
    val profileRevision: String? = null,
)

/**
 * Main Activity - Single Activity architecture with Jetpack Compose
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        ChatTouchTraceWindow.record(ev)
        return super.dispatchTouchEvent(ev)
    }

    private val appExitReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == OpenCodeConnectionService.ACTION_APP_EXIT) {
                finishAndRemoveTask()
            }
        }
    }
    
    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var serverRepository: ServerRepository

    @Inject
    lateinit var sessionUnread: dev.minios.ocremote.data.repository.SessionUnreadRepository

    @Inject
    lateinit var sessionWorkspace: dev.minios.ocremote.data.repository.SessionWorkspaceRepository

    @Inject
    lateinit var eventReducer: ServerEventStore

    @Inject
    lateinit var serverConnectionStateRepository: ServerConnectionStateRepository

    @Inject
    lateinit var serverConnectionCommands: ServerConnectionCommands

    @Inject
    lateinit var updateRepository: dev.minios.ocremote.data.update.UpdateRepository
    @Inject lateinit var clientMcp: dev.minios.ocremote.data.repository.ClientMcpRepository
    @Inject lateinit var fileTransfers: dev.minios.ocremote.data.repository.GlobalFileTransferManager
    private val showFileTransfers = kotlinx.coroutines.flow.MutableStateFlow(false)
    private val clientMcpOwner = java.util.UUID.randomUUID().toString()

    private var updateCheckJob: kotlinx.coroutines.Job? = null
    
    private val sessionNotifications = SessionNotificationDelivery()
    private val _syncSettingsFlow = MutableSharedFlow<Unit>(replay = 1)
    private val _voiceCallFlow = MutableSharedFlow<String>(replay = 1)
    @Inject lateinit var voiceCalls: dev.minios.ocremote.data.voice.VoiceCallRuntime
    @Inject lateinit var voicePreferences: VoicePreferences
    @Inject lateinit var voiceOwners: dev.minios.ocremote.ui.screens.server.VoiceSessionOwners
    @Inject lateinit var voiceAppLocation: dev.minios.ocremote.data.voice.VoiceAppLocationHub
    @Inject lateinit var voiceAppNavigation: dev.minios.ocremote.data.voice.VoiceAppNavigation
    @Inject lateinit var voiceUserApproval: dev.minios.ocremote.data.voice.VoiceUserApproval
    @Inject lateinit var voiceScreenshots: dev.minios.ocremote.data.voice.VoiceAppScreenshotHub

    private val voiceAssistantConfigured by lazy {
        combine(voicePreferences.hasAudioModel, PhoneVoiceKeyStore(applicationContext).savedAudioKeyConfigured) {
            model, credential -> model && credential
        }.distinctUntilChanged()
    }

    /**
     * Replay the latest incoming share until navigation takes ownership of the draft handoff.
     */
    private val _sharedAttachmentsFlow = MutableSharedFlow<SharedAttachmentIntent>(replay = 1)
    private var pendingShareIntent: SharedAttachmentIntent? = null

    /** Language code applied via attachBaseContext for this Activity instance. */
    private var appliedLanguage: String = ""

    // Optional key interceptor used by terminal screen (e.g., virtual CTRL/FN via volume keys).
    private var terminalKeyInterceptor: ((KeyEvent) -> Boolean)? = null

    fun setTerminalKeyInterceptor(interceptor: ((KeyEvent) -> Boolean)?) {
        terminalKeyInterceptor = interceptor
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (terminalKeyInterceptor?.invoke(event) == true) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun attachBaseContext(newBase: Context) {
        // Read stored language synchronously from SharedPreferences (no Hilt needed).
        val languageCode = SettingsRepository.getStoredLanguage(newBase)
        appliedLanguage = languageCode

        if (languageCode.isNotEmpty()) {
            val locale = parseLocale(languageCode)
            Locale.setDefault(locale)
            // Override only locale, not the current screen size/orientation/font scale.
            // A full configuration copy freezes those values across handled configuration changes.
            val config = android.content.res.Configuration().apply { setLocale(locale) }
            super.attachBaseContext(newBase.createConfigurationContext(config))
        } else {
            super.attachBaseContext(newBase)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        ContextCompat.registerReceiver(
            this,
            appExitReceiver,
            IntentFilter(OpenCodeConnectionService.ACTION_APP_EXIT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        // Watch for language changes AFTER initial value — drop(1) skips the
        // current value that attachBaseContext already applied, so we only
        // recreate when the user actually switches language in Settings.
        lifecycleScope.launch {
            settingsRepository.appLanguage.drop(1).collect { languageCode ->
                if (languageCode != appliedLanguage) {
                    recreate()
                }
            }
        }
        
        if (savedInstanceState == null) {
            dispatchActivityIntent(intent, UUID.randomUUID().toString())
        } else {
            restorePendingNavigation(savedInstanceState)
            if (savedInstanceState.getBoolean(STATE_PENDING_SYNC)) _syncSettingsFlow.tryEmit(Unit)
            savedInstanceState.getString(STATE_PENDING_CALL)?.takeIf(voiceCalls::isCurrent)?.let(_voiceCallFlow::tryEmit)
            showFileTransfers.value = savedInstanceState.getBoolean(STATE_PENDING_TRANSFERS)
        }

        setContent {
            // Collect theme preference
            val appTheme by settingsRepository.appTheme.collectAsState(initial = "system")
            val dynamicColor by settingsRepository.dynamicColor.collectAsState(
                initial = SettingsRepository.DEFAULT_DYNAMIC_COLOR,
            )
            val amoledDark by settingsRepository.amoledDark.collectAsState(initial = false)
            val interfaceColors by settingsRepository.interfaceColors.collectAsState(initial = InterfaceColors())
            val sessionFeatures by settingsRepository.sessionFeatures.collectAsState(
                initial = null,
            )
            val connectedServerIds by serverConnectionStateRepository.connectedServerIds.collectAsState()
            val connectingServerIds by serverConnectionStateRepository.connectingServerIds.collectAsState()
            
            OpenCodeTheme(
                darkTheme = appThemeUsesDarkColors(appTheme),
                dynamicColor = dynamicColor,
                amoledDark = amoledDark,
                accentColor = interfaceColors.accentColor,
                palette = interfaceColors.palette,
                customTheme = interfaceColors.customTheme,
            ) {
                // Match the rendered background: a palette can override the saved light/dark mode.
                val wallpaperActive = dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                val custom = interfaceColors.customTheme
                val legacyChatStyling = custom?.colors(appThemeUsesDarkColors(appTheme), amoledDark)?.let {
                    !it.isFullPalette || it.legacyChatStyling
                } == true
                val lightBackground = if (!wallpaperActive && legacyChatStyling) {
                    MaterialTheme.colorScheme.onBackground == Color.Black
                } else MaterialTheme.colorScheme.background.luminance() > 0.5f
                SideEffect {
                    val window = this.window
                    window.statusBarColor = Color.Transparent.toArgb()
                    window.navigationBarColor = Color.Transparent.toArgb()
                    
                    val insetsController = WindowCompat.getInsetsController(window, window.decorView)
                    insetsController.isAppearanceLightStatusBars = lightBackground
                    insetsController.isAppearanceLightNavigationBars = lightBackground
                }
                
                dev.minios.ocremote.ui.screens.server.VoiceScreenshotHost(voiceScreenshots, this@MainActivity)
                dev.minios.ocremote.ui.navigation.NavigationWindow {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        val unreadSessions by sessionUnread.unreadByServer.collectAsState(emptyMap())
                        if (sessionFeatures != null) androidx.compose.runtime.CompositionLocalProvider(
                            dev.minios.ocremote.ui.components.LocalUnreadSessions provides unreadSessions,
                            dev.minios.ocremote.ui.components.LocalSessionFeatures provides requireNotNull(sessionFeatures),
                        ) {
                            val transfersRequested by showFileTransfers.collectAsState()
                            dev.minios.ocremote.ui.components.GlobalFileTransfers(
                                manager = fileTransfers,
                                openRequested = transfersRequested,
                                onOpenConsumed = { showFileTransfers.value = false },
                            ) {
                                NavGraph(
                                    sessionNotifications = sessionNotifications,
                                    syncSettingsFlow = _syncSettingsFlow,
                                    sharedAttachmentsFlow = _sharedAttachmentsFlow,
                                    onExternalIntentHandled = ::acknowledgeNavigation,
                                    settingsRepository = settingsRepository,
                                    serverRepository = serverRepository,
                                    connectionState = serverConnectionStateRepository,
                                    connectionCommands = serverConnectionCommands,
                                    sessionWorkspace = sessionWorkspace,
                                    eventReducer = eventReducer,
                                    connectedServerIds = connectedServerIds,
                                    connectingServerIds = connectingServerIds,
                                    voiceCallFlow = _voiceCallFlow,
                                    resolveVoiceCall = voiceCalls::launch,
                                    voiceCallRuntime = voiceCalls,
                                    voiceAssistantConfigured = voiceAssistantConfigured,
                                    voiceOwners = voiceOwners,
                                    voiceAppLocation = voiceAppLocation,
                                    voiceAppNavigation = voiceAppNavigation,
                                    voiceUserApproval = voiceUserApproval,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        voiceUserApproval.setForeground(true)
        fileTransfers.setAppForeground(true)
        clientMcp.setForeground(clientMcpOwner, true)
        if (updateCheckJob?.isActive != true) {
            updateCheckJob = lifecycleScope.launch {
                updateRepository.restore()
                updateRepository.check(manual = false)
            }
        }
    }

    override fun onDestroy() {
        clientMcp.setForeground(clientMcpOwner, false)
        unregisterReceiver(appExitReceiver)
        super.onDestroy()
    }

    override fun onStop() {
        voiceUserApproval.setForeground(false)
        fileTransfers.setAppForeground(false)
        clientMcp.setForeground(clientMcpOwner, false)
        super.onStop()
    }
    
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        dispatchActivityIntent(intent, UUID.randomUUID().toString())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_PENDING_SYNC, _syncSettingsFlow.replayCache.isNotEmpty())
        outState.putString(STATE_PENDING_CALL, _voiceCallFlow.replayCache.lastOrNull())
        outState.putBoolean(STATE_PENDING_TRANSFERS, showFileTransfers.value)
        sessionNotifications.pending.value?.link?.let {
            val fields = arrayListOf(it.deliveryId, it.serverId, it.sessionId)
            it.profileRevision?.let(fields::add)
            outState.putStringArrayList(STATE_PENDING_SESSION, fields)
        }
        pendingShareIntent?.let {
            outState.putStringArrayList(STATE_PENDING_SHARE, ArrayList(listOf(it.deliveryId) + it.uris.map(Uri::toString)))
            outState.putString(STATE_PENDING_SHARE_TEXT, it.text)
        }
        super.onSaveInstanceState(outState)
    }

    private fun restorePendingNavigation(state: Bundle?) {
        state?.getStringArrayList(STATE_PENDING_SESSION)?.takeIf { it.size in 3..4 }?.let {
            val revision = if (it.size == 4) it[3] ?: return@let else null
            sessionNotifications.submit(SessionDeepLink(it[1], it[2], it[0], revision))
        }
        state?.getStringArrayList(STATE_PENDING_SHARE)?.takeIf { it.isNotEmpty() }?.let {
            sharedDraftDelivery(
                this, it.first(), it.asSequence().drop(1).map(Uri::parse), state.getString(STATE_PENDING_SHARE_TEXT),
            )?.let(::publishSharedDraft)
        }
    }

    private fun acknowledgeNavigation(deliveryId: String) {
        if (pendingShareIntent?.deliveryId == deliveryId) pendingShareIntent = null
    }

    private fun dispatchActivityIntent(intent: Intent?, deliveryId: String) {
        handleSessionIntent(intent, deliveryId)
        handleVoiceCallIntent(intent)
        handleSyncSettingsIntent(intent)
        handleShareIntent(intent, deliveryId)
        if (intent?.action == dev.minios.ocremote.service.FileTransferService.ACTION_SHOW_FILE_TRANSFERS) {
            showFileTransfers.value = true
            intent.getStringExtra(dev.minios.ocremote.service.FileTransferService.EXTRA_TRANSFER_ID)?.let {
                fileTransfers.requestOpen(it, transferOpenAction(intent))
                intent.removeExtra(dev.minios.ocremote.service.FileTransferService.EXTRA_TRANSFER_ID)
            }
        }
    }

    private fun transferOpenAction(intent: Intent): dev.minios.ocremote.data.repository.FileOpenAction =
        intent.getStringExtra("file_open_action")?.let { value ->
            dev.minios.ocremote.data.repository.FileOpenAction.entries.firstOrNull { it.name == value }
        } ?: dev.minios.ocremote.data.repository.FileOpenAction.OPEN
    
    private fun handleVoiceCallIntent(intent: Intent?) {
        if (intent?.action != dev.minios.ocremote.service.VoiceCallNotifications.ACTION_OPEN) return
        val id = intent.getStringExtra(dev.minios.ocremote.service.VoiceCallNotifications.EXTRA_CALL_ID) ?: return
        if (voiceCalls.isCurrent(id)) _voiceCallFlow.tryEmit(id)
    }

    private fun handleSessionIntent(intent: Intent?, deliveryId: String) {
        intent ?: return
        val target = when (intent.action) {
            OpenCodeConnectionService.ACTION_OPEN_SESSION -> notificationSessionTarget(intent::getStringExtra)
            ACTION_OPEN_PUSH_SESSION -> pushNotificationSessionTarget(intent.data)
            else -> null
        } ?: return
        sessionNotifications.submit(SessionDeepLink(target.serverId, target.sessionId, deliveryId, target.profileRevision))
    }

    private fun handleSyncSettingsIntent(intent: Intent?) {
        if (intent?.action == ACTION_OPEN_SYNC_SETTINGS) _syncSettingsFlow.tryEmit(Unit)
    }

    private fun handleShareIntent(intent: Intent?, deliveryId: String) {
        val share = intent?.sharedDraft(this, deliveryId) ?: return
        for (uri in share.uris) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
                // Some senders only provide a temporary read grant.
            } catch (_: IllegalArgumentException) {
                // Ignore a malformed grant; the draft text is independent of the URI.
            }
        }
        publishSharedDraft(share)
    }

    private fun publishSharedDraft(target: SharedAttachmentIntent) {
        pendingShareIntent?.let { acknowledgeNavigation(it.deliveryId) }
        pendingShareIntent = target
        _sharedAttachmentsFlow.tryEmit(target)
    }

    companion object {
        const val ACTION_OPEN_SYNC_SETTINGS = "dev.minios.ocremote.OPEN_SYNC_SETTINGS"
        private const val STATE_PENDING_SESSION = "ocremote.pending_session_intent"
        private const val STATE_PENDING_SHARE = "ocremote.pending_share_intent"
        private const val STATE_PENDING_SHARE_TEXT = "ocremote.pending_share_text"
        private const val STATE_PENDING_SYNC = "ocremote.pending_sync_intent"
        private const val STATE_PENDING_CALL = "ocremote.pending_call_intent"
        private const val STATE_PENDING_TRANSFERS = "ocremote.pending_transfers_intent"

        /** Parse BCP 47 tag (e.g. "pt-BR", "zh-CN", "en") into a [Locale]. */
        fun parseLocale(tag: String): Locale {
            val parts = tag.split("-")
            return if (parts.size >= 2) {
                Locale(parts[0], parts[1].uppercase())
            } else {
                Locale(parts[0])
            }
        }
    }
}
