package dev.minios.ocremote.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PersistentTerminal(
    val id: String,
    @SerialName("sessionID") val sessionId: String,
    val title: String,
    val cwd: String,
    val status: String,
    val pid: Long,
    val size: Size,
    val output: Output,
    val foregroundProcess: String? = null,
    val userTitle: String? = null,
) {
    @Serializable data class Size(val cols: Int, val rows: Int)
    @Serializable data class Output(val head: Long, val tail: Long)
    @Serializable data class Cursor(val x: Int, val y: Int)
    @Serializable data class Snapshot(val info: PersistentTerminal, val text: String, val cursor: Cursor, val checkpoint: String? = null)
    @Serializable data class ReadResult(
        @SerialName("ptyID") val ptyId: String, val title: String, val cwd: String,
        val foregroundProcess: String? = null, val screen: Screen,
    )
    @Serializable data class Screen(val text: String, val cols: Int, val rows: Int, val cursor: Cursor)
}
