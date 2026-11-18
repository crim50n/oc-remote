package dev.minios.ocremote.domain.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class ServerShellJob(
    val id: String,
    val status: String,
    val command: String,
    val cwd: String,
    val shell: String,
    val file: String,
    val pid: Long? = null,
    val exit: Double? = null,
    val metadata: JsonObject,
    val time: Time,
) {
    @Serializable data class Time(val started: Long, val completed: Long? = null)
    @Serializable data class Output(val output: String, val cursor: Long, val size: Long, val truncated: Boolean)
}
