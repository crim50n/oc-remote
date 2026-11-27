package dev.minios.ocremote.testing

import androidx.activity.ComponentActivity
import dagger.hilt.android.AndroidEntryPoint
import dev.minios.ocremote.data.repository.LocalServerManager
import dev.minios.ocremote.data.repository.ServerConnectionCommands
import dev.minios.ocremote.data.repository.ServerConnectionStateRepository
import dev.minios.ocremote.data.repository.ServerEventStore
import dev.minios.ocremote.data.repository.ServerRepository
import dev.minios.ocremote.data.repository.SessionWorkspaceRepository
import dev.minios.ocremote.data.repository.SettingsRepository
import kotlinx.serialization.json.Json
import javax.inject.Inject

/** Hosts the real Hilt-backed navigation graph without MainActivity's update checks. */
@AndroidEntryPoint
class OfflineChatTabFixtureActivity : ComponentActivity() {
    @Inject lateinit var servers: ServerRepository
    @Inject lateinit var settings: SettingsRepository
    @Inject lateinit var workspace: SessionWorkspaceRepository
    @Inject lateinit var events: ServerEventStore
    @Inject lateinit var connections: ServerConnectionStateRepository
    @Inject lateinit var commands: ServerConnectionCommands
    @Inject lateinit var localServer: LocalServerManager
    @Inject lateinit var json: Json
}
