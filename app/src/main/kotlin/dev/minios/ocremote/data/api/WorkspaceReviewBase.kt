package dev.minios.ocremote.data.api

import kotlinx.serialization.Serializable

@Serializable
data class WorkspaceReviewBase(val name: String, val ref: String, val source: String)
