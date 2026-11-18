package dev.minios.ocremote.data.voice

import kotlinx.coroutines.CancellationException

internal enum class PhoneSubscriptionStage {
    CATALOG_HTTP, CATALOG_DECODE, RESPONSE_HTTP, RESPONSE_HEADERS, RESPONSE_STREAM, RESPONSE_EVENT, RESPONSE_COMPLETE,
}

/** Structural diagnostics only. Never serialize exception messages, request URLs or response bodies. */
internal fun subscriptionExceptionFields(error: Throwable): String {
    val chain = generateSequence(error) { it.cause?.takeUnless { cause -> cause === it } }.take(6).toList()
    val types = chain.map { it.javaClass.name }.filter { it.matches(Regex("[a-zA-Z0-9_.$]{1,200}")) }
    val locations = chain.flatMap { it.stackTrace.asList() }.filter {
        it.className.startsWith("dev.minios.ocremote.") && it.fileName?.matches(Regex("[A-Za-z0-9_.-]{1,100}")) == true
    }.take(4).map { "${it.fileName}:${it.lineNumber}" }
    return "types=${types.joinToString(",")} locations=${locations.joinToString(",") }"
}

/** Preserve only safe structural evidence, including an innermost stage and an outer HTTP status. */
internal fun subscriptionFailureAtStage(error: Exception, stage: PhoneSubscriptionStage?, status: Int? = null): Exception {
    if (error is CancellationException || stage == null) return error
    if (error is PhoneSubscriptionFailure) {
        return PhoneSubscriptionFailure(error.kind, error.status ?: status, error.code, error.requestId,
            error.bodyShape, error.errorParam, error.verifiedAuthorizationError, error.stage ?: stage,
            error.diagnostic ?: subscriptionExceptionFields(error))
    }
    val limited = error is dev.minios.ocremote.data.api.V2ResponseLimitException
    return PhoneSubscriptionFailure(
        if (error is java.io.IOException && !limited) PhoneSubscriptionFailure.Kind.NETWORK
        else PhoneSubscriptionFailure.Kind.PROTOCOL,
        status = status, code = if (limited) "response_limit_exceeded" else null,
        stage = stage, diagnostic = subscriptionExceptionFields(error))
}

internal suspend fun <T> subscriptionAtStage(stage: PhoneSubscriptionStage?, status: Int? = null,
    block: suspend () -> T): T = try { block() }
catch (error: Exception) { throw subscriptionFailureAtStage(error, stage, status) }
