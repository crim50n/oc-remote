package dev.minios.ocremote

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import dev.minios.ocremote.logging.AppLogger as Log
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.minios.ocremote.data.repository.SettingsRepository
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.voice.PhoneVoiceKeyStore
import dev.minios.ocremote.data.voice.VoicePreferences
import dev.minios.ocremote.service.OpenCodeConnectionService
import dev.minios.ocremote.ui.navigation.NavGraph
import dev.minios.ocremote.ui.navigation.notificationSessionTarget
import dev.minios.ocremote.ui.screens.chat.ChatTouchTraceWindow
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.Locale
import java.util.UUID
import javax.inject.Inject

private const val TAG = "MainActivity"

/** Repository-validated target from a notification tap; the graph rechecks the IDs before routing. */
data class SessionDeepLink(
    val serverId: String,
    val sessionId: String,
    val deliveryId: String,
)

data class SharedAttachmentIntent(val deliveryId: String, val uris: List<Uri>)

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
    lateinit var sessionWorkspace: dev.minios.ocremote.data.repository.SessionWorkspaceRepository

    @Inject
    lateinit var eventReducer: ServerEventStore

    @Inject
    lateinit var serverConnectionStateRepository: ServerConnectionStateRepository

    @Inject
    lateinit var updateRepository: dev.minios.ocremote.data.update.UpdateRepository
    @Inject lateinit var clientMcp: dev.minios.ocremote.data.repository.ClientMcpRepository
    @Inject lateinit var fileTransfers: dev.minios.ocremote.data.repository.GlobalFileTransferManager
    private val showFileTransfers = kotlinx.coroutines.flow.MutableStateFlow(false)
    private val clientMcpOwner = java.util.UUID.randomUUID().toString()

    private var updateCheckJob: kotlinx.coroutines.Job? = null
    
    /**
     * Shared flow for deep-link events from notification taps.
     * NavGraph subscribes and navigates to the target session when a value is emitted.
     * Uses replay=1 so a cold-start deep-link is not lost before NavGraph starts collecting.
     */
    private val _deepLinkFlow = MutableSharedFlow<SessionDeepLink>(replay = 1)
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
     * Shared flow for attachments received via ACTION_SEND / ACTION_SEND_MULTIPLE.
     * NavGraph / ChatScreen consumes these to pre-populate attachments.
     * Uses replay=1 so a late subscriber (ChatScreen opened after share) still gets the URIs.
     */
    private val _sharedAttachmentsFlow = MutableSharedFlow<SharedAttachmentIntent>(replay = 1)
    private var pendingSessionIntent: SessionDeepLink? = null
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
            val sessionFeatures by settingsRepository.sessionFeatures.collectAsState(
                initial = null,
            )
            val connectedServerIds by serverConnectionStateRepository.connectedServerIds.collectAsState()
            val connectingServerIds by serverConnectionStateRepository.connectingServerIds.collectAsState()
            
            // Determine if dark theme should be used
            val systemDarkTheme = isSystemInDarkTheme()
            val darkTheme = when (appTheme) {
                "light" -> false
                "dark" -> true
                else -> systemDarkTheme
            }
            
            OpenCodeTheme(darkTheme = darkTheme, dynamicColor = dynamicColor, amoledDark = amoledDark) {
                
                // Set status bar color based on theme
                SideEffect {
                    val window = this.window
                    window.statusBarColor = Color.Transparent.toArgb()
                    window.navigationBarColor = Color.Transparent.toArgb()
                    
                    val insetsController = WindowCompat.getInsetsController(window, window.decorView)
                    insetsController.isAppearanceLightStatusBars = !darkTheme
                    insetsController.isAppearanceLightNavigationBars = !darkTheme
                }
                
                dev.minios.ocremote.ui.screens.server.VoiceScreenshotHost(voiceScreenshots, this@MainActivity)
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    if (sessionFeatures != null) androidx.compose.runtime.CompositionLocalProvider(
                        dev.minios.ocremote.ui.components.LocalSessionFeatures provides requireNotNull(sessionFeatures),
                    ) {
                        val transfersRequested by showFileTransfers.collectAsState()
                        dev.minios.ocremote.ui.components.GlobalFileTransfers(
                            manager = fileTransfers,
                            openRequested = transfersRequested,
                            onOpenConsumed = { showFileTransfers.value = false },
                        ) {
                        NavGraph(
                            deepLinkFlow = _deepLinkFlow,
                            syncSettingsFlow = _syncSettingsFlow,
                            sharedAttachmentsFlow = _sharedAttachmentsFlow,
                            onExternalIntentHandled = ::acknowledgeNavigation,
                            settingsRepository = settingsRepository,
                            serverRepository = serverRepository,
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
        pendingSessionIntent?.let {
            outState.putStringArrayList(STATE_PENDING_SESSION, arrayListOf(it.deliveryId, it.serverId, it.sessionId))
        }
        pendingShareIntent?.let {
            outState.putStringArrayList(STATE_PENDING_SHARE, ArrayList(listOf(it.deliveryId) + it.uris.map(Uri::toString)))
        }
        super.onSaveInstanceState(outState)
    }

    private fun restorePendingNavigation(state: Bundle?) {
        state?.getStringArrayList(STATE_PENDING_SESSION)?.takeIf { it.size == 3 }?.let {
            publishSessionIntent(SessionDeepLink(serverId = it[1], sessionId = it[2], deliveryId = it[0]))
        }
        state?.getStringArrayList(STATE_PENDING_SHARE)?.takeIf { it.size > 1 }?.let {
            publishSharedAttachments(SharedAttachmentIntent(it.first(), it.drop(1).map(Uri::parse)))
        }
    }

    private fun acknowledgeNavigation(deliveryId: String) {
        if (pendingSessionIntent?.deliveryId == deliveryId) pendingSessionIntent = null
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
        if (intent?.action != OpenCodeConnectionService.ACTION_OPEN_SESSION) return
        val target = notificationSessionTarget(intent::getStringExtra) ?: return
        publishSessionIntent(SessionDeepLink(target.serverId, target.sessionId, deliveryId))
    }

    private fun publishSessionIntent(target: SessionDeepLink) {
        pendingSessionIntent?.let { acknowledgeNavigation(it.deliveryId) }
        pendingSessionIntent = target
        lifecycleScope.launch {
            val savedServer = try {
                serverRepository.getServer(target.serverId)
            } catch (e: IOException) {
                Log.e(TAG, "Could not read saved servers for session notification", e)
                return@launch
            } ?: run {
                Log.w(TAG, "Session notification target is no longer configured")
                acknowledgeNavigation(target.deliveryId)
                return@launch
            }
            if (pendingSessionIntent?.deliveryId != target.deliveryId) return@launch

            ContextCompat.startForegroundService(
                this@MainActivity,
                OpenCodeConnectionService.connectIntent(this@MainActivity, savedServer.id),
            )

            Log.i(TAG, "Session deep-link received (serverId=${savedServer.id})")
            _deepLinkFlow.emit(target)
        }
    }

    private fun handleSyncSettingsIntent(intent: Intent?) {
        if (intent?.action == ACTION_OPEN_SYNC_SETTINGS) _syncSettingsFlow.tryEmit(Unit)
    }

    /**
     * Handle ACTION_SEND and ACTION_SEND_MULTIPLE with stream content.
     * Attachment type and size validation happens when ChatScreen reads each URI.
     * The URIs are content:// URIs that remain readable while the Activity is alive.
     */
    private fun handleShareIntent(intent: Intent?, deliveryId: String) {
        if (intent == null) return

        val uris = mutableListOf<Uri>()

        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                uri?.let { uris.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                list?.let { uris.addAll(it) }
            }
            else -> return
        }

        // Some share providers put streams only in ClipData.
        intent.clipData?.let { clipData ->
            for (index in 0 until clipData.itemCount) {
                clipData.getItemAt(index).uri?.let { uri ->
                    if (uri !in uris) uris.add(uri)
                }
            }
        }

        val contentUris = uris.filter { it.scheme == "content" }.distinct()
        if (contentUris.isNotEmpty()) {
            // Take persistable read permission so URIs survive configuration changes
            for (uri in contentUris) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (e: SecurityException) {
                    // Not all providers support persistable permissions — that's OK,
                    // the temporary grant from the share intent is still valid.
                }
            }
            Log.i(TAG, "Received ${contentUris.size} shared attachment(s)")
            publishSharedAttachments(SharedAttachmentIntent(deliveryId, contentUris))
        }
    }

    private fun publishSharedAttachments(target: SharedAttachmentIntent) {
        pendingShareIntent?.let { acknowledgeNavigation(it.deliveryId) }
        pendingShareIntent = target
        _sharedAttachmentsFlow.tryEmit(target)
    }

    companion object {
        const val ACTION_OPEN_SYNC_SETTINGS = "dev.minios.ocremote.OPEN_SYNC_SETTINGS"
        private const val STATE_PENDING_SESSION = "ocremote.pending_session_intent"
        private const val STATE_PENDING_SHARE = "ocremote.pending_share_intent"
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
