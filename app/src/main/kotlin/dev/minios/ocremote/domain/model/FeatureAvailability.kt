package dev.minios.ocremote.domain.model

enum class FeatureAvailability {
    UNKNOWN, AVAILABLE, UNSUPPORTED, DISABLED, RESTRICTED, SERVICE_UNAVAILABLE,
    AUTHENTICATION_REQUIRED, NETWORK_UNAVAILABLE, RESOURCE_NOT_FOUND;

    val allowsActions: Boolean get() = this == UNKNOWN || this == AVAILABLE
}
