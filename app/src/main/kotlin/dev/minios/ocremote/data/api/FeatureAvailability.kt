package dev.minios.ocremote.data.api

import dev.minios.ocremote.domain.model.FeatureAvailability

internal class FeatureUnavailableException(val availability: FeatureAvailability) :
    IllegalStateException("Server feature is unavailable: $availability")

internal fun apiFailureAvailability(error: Exception): FeatureAvailability? = when (error) {
    is FeatureUnavailableException -> error.availability
    is UnsupportedOperationException -> FeatureAvailability.UNSUPPORTED
    is ServerAuthenticationException -> FeatureAvailability.AUTHENTICATION_REQUIRED
    is OpenCodeHttpException -> when {
        error.kind == "integration_policy" -> FeatureAvailability.RESTRICTED
        error.statusCode == 401 -> FeatureAvailability.AUTHENTICATION_REQUIRED
        error.statusCode == 403 -> FeatureAvailability.RESTRICTED
        error.statusCode == 404 && error.kind in setOf(
            "SessionNotFoundError", "LocationNotFoundError", "PtyNotFoundError", "ShellNotFoundError",
            "ArtifactNotFoundError", "FileNotFoundError", "NotFoundError", "ScheduleNotFoundError",
            "IntegrationAttemptNotFoundError", "IntegrationMethodNotFoundError", "IntegrationNotFoundError",
        ) -> FeatureAvailability.RESOURCE_NOT_FOUND
        error.statusCode in setOf(404, 405, 501) -> FeatureAvailability.UNSUPPORTED
        error.statusCode == 429 || error.statusCode >= 500 -> FeatureAvailability.SERVICE_UNAVAILABLE
        else -> null
    }
    else -> if (generateSequence(error as Throwable?) { it.cause }.take(8).any {
        it is java.net.ConnectException || it is java.net.UnknownHostException || it is java.net.SocketTimeoutException
    }) FeatureAvailability.NETWORK_UNAVAILABLE else null
}
