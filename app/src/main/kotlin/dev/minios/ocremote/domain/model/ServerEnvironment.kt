package dev.minios.ocremote.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ServerShellOption(val path: String, val name: String, val acceptable: Boolean)

data class ServerShellSettings(val options: List<ServerShellOption>, val effectiveShell: String?)

@Serializable
data class ConsoleOrganization(
    @SerialName("accountID") val accountId: String,
    val accountEmail: String,
    val accountUrl: String,
    @SerialName("orgID") val orgId: String,
    val orgName: String,
    val active: Boolean,
)

@Serializable
data class ConsoleOrganizationList(val orgs: List<ConsoleOrganization>)
