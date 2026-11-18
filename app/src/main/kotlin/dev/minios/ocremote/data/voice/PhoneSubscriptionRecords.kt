package dev.minios.ocremote.data.voice

import kotlinx.serialization.Serializable

internal const val SUBSCRIPTION_ISSUER = "https://auth.openai.com"
internal const val SUBSCRIPTION_RESOURCE = "https://api.openai.com/v1"
internal const val SUBSCRIPTION_SCOPE = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
internal const val DIRECT_SCOPE = "chatgpt.tokens.use.direct"

/** Never place these records in UI, SavedState, diagnostics, server configuration or exports. */
@Serializable
internal class PhoneSubscriptionTokens(
    val access: String,
    val refresh: String,
    val id: String,
    val scopes: Set<String>,
    val expiresAt: Long,
    val refreshExpiresAt: Long,
    val earliestRefreshAt: Long?,
    val nonce: String? = null,
) {
    override fun toString() = "PhoneSubscriptionTokens(redacted)"
    fun withNonce(value: String?) =
        PhoneSubscriptionTokens(access, refresh, id, scopes, expiresAt, refreshExpiresAt, earliestRefreshAt, value)
}

@Serializable
internal class PhoneSubscriptionAccount(
    val key: String,
    val clientId: String,
    val issuer: String,
    val subject: String,
    val email: String?,
    val tokens: PhoneSubscriptionTokens? = null,
    val welcomed: Boolean = false,
    /** Revocation-only replacement; never usable as an inference credential before validation. */
    val pendingRefresh: String? = null,
    val revocationUnconfirmed: Boolean = false,
) {
    override fun toString() = "PhoneSubscriptionAccount(redacted)"
    fun withTokens(value: PhoneSubscriptionTokens?) =
        PhoneSubscriptionAccount(key, clientId, issuer, subject, email, value, welcomed)
    fun quarantined(refresh: String?) =
        PhoneSubscriptionAccount(key, clientId, issuer, subject, email, null, welcomed, refresh, true)
    fun cleared(unconfirmed: Boolean) =
        PhoneSubscriptionAccount(key, clientId, issuer, subject, email, null, welcomed, null, unconfirmed)
}

@Serializable
internal class PhoneSubscriptionPending(val key: String, val clientId: String) {
    override fun toString() = "PhoneSubscriptionPending(redacted)"
}

@Serializable
internal class PhoneSubscriptionRecords(
    val version: Int = 1,
    val hostId: String,
    val accounts: List<PhoneSubscriptionAccount> = emptyList(),
    val pending: List<PhoneSubscriptionPending> = emptyList(),
) {
    override fun toString() = "PhoneSubscriptionRecords(redacted)"
}

/** Only allowlisted diagnostic fields, never exception causes/bodies/URLs. */
internal class PhoneSubscriptionFailure(
    val kind: Kind,
    val status: Int? = null,
    val code: String? = null,
    val requestId: String? = null,
    val bodyShape: String? = null,
    val errorParam: String? = null,
    val verifiedAuthorizationError: Boolean = false,
    val stage: PhoneSubscriptionStage? = null,
    val diagnostic: String? = null,
) : Exception("Phone subscription: ${kind.name}") {
    enum class Kind { STORAGE, AUTHORIZATION, IDENTITY, PLAN_DISABLED, REFRESH, HTTP, NETWORK, PROTOCOL, FAILED, INCOMPLETE, INTERRUPTED }
}

data class PhoneSubscriptionAccountLabel(
    val key: String,
    val label: String,
    val signedIn: Boolean,
    val planEnabled: Boolean,
    val canSignOut: Boolean = false,
    val revocationUnconfirmed: Boolean = false,
)
data class PhoneSubscriptionModel(val slug: String, val displayName: String)
data class PhoneSubscriptionState(
    val accounts: List<PhoneSubscriptionAccountLabel> = emptyList(),
    val busy: Boolean = false,
    val catalogAccount: String? = null,
    val models: List<PhoneSubscriptionModel> = emptyList(),
    val loadingModels: Boolean = false,
    val error: String? = null,
    val errorAccount: String? = null,
    val remoteRevocationUnconfirmed: Boolean = false,
    val revocationAccount: String? = null,
    val welcomeAccount: String? = null,
) {
    fun ready(account: String, model: String) = !busy && !loadingModels &&
        accounts.any { it.key == account && it.signedIn && it.planEnabled } &&
        catalogAccount == account && models.any { it.slug == model }
}
