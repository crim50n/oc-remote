package dev.minios.ocremote.data.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PhoneSubscriptionDiagnosticTest {
    @Test fun exceptionDiagnosticsDoNotContainMessagesCredentialsOrUrls() {
        val error = IllegalArgumentException("Bearer private-token https://secret.invalid/", java.io.IOException("refresh_token=secret"))
        val fields = subscriptionExceptionFields(error)
        assertTrue(fields.contains("IllegalArgumentException"))
        assertTrue(fields.contains("IOException"))
        assertFalse(fields.contains("private-token"))
        assertFalse(fields.contains("https://"))
        assertFalse(fields.contains("refresh_token"))
    }
    @Test fun successfulHttpWithBadCatalogIsAttributedToDecodeNotAuth() = runBlocking {
        try {
            subscriptionAtStage(PhoneSubscriptionStage.CATALOG_DECODE) { require(false) { "secret response" } }
            fail("Must reject")
        } catch (error: PhoneSubscriptionFailure) {
            assertEquals(PhoneSubscriptionFailure.Kind.PROTOCOL, error.kind)
            assertEquals(PhoneSubscriptionStage.CATALOG_DECODE, error.stage)
            assertTrue(error.diagnostic!!.contains("IllegalArgumentException"))
            assertFalse(error.diagnostic!!.contains("secret response"))
        }
    }
    @Test fun transportAndHttpStatusSurviveDiagnosticWrapping() = runBlocking {
        try { subscriptionAtStage(PhoneSubscriptionStage.CATALOG_HTTP, 200) { throw java.io.IOException("secret") } }
        catch (error: PhoneSubscriptionFailure) {
            assertEquals(PhoneSubscriptionFailure.Kind.NETWORK, error.kind)
            assertEquals(200, error.status)
            assertEquals(PhoneSubscriptionStage.CATALOG_HTTP, error.stage)
        }
        try { subscriptionAtStage(PhoneSubscriptionStage.CATALOG_HTTP) { throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.HTTP, 403, "model_not_found") } }
        catch (error: PhoneSubscriptionFailure) { assertEquals(403, error.status); assertEquals("model_not_found", error.code) }
    }
    @Test fun cancellationDoesNotBecomeAProtocolError() = runBlocking {
        val cancel = CancellationException("cancel")
        try { subscriptionAtStage(PhoneSubscriptionStage.CATALOG_HTTP) { throw cancel } }
        catch (error: CancellationException) { assertSame(cancel, error) }
    }

    @Test fun outerResponseStatusCannotEraseTheInnerParseStageOrSafeOriginalLocation() = runBlocking {
        try {
            subscriptionAtStage(PhoneSubscriptionStage.RESPONSE_HTTP) {
                subscriptionAtStage(PhoneSubscriptionStage.RESPONSE_HEADERS, 200) {
                    throw subscriptionFailureAtStage(IllegalArgumentException("Bearer PRIVATE_BODY"),
                        PhoneSubscriptionStage.RESPONSE_EVENT)
                }
            }
            fail("Malformed stream must fail")
        } catch (error: PhoneSubscriptionFailure) {
            assertEquals(PhoneSubscriptionStage.RESPONSE_EVENT, error.stage)
            assertEquals(200, error.status)
            assertTrue(error.diagnostic.orEmpty().contains("IllegalArgumentException"))
            assertFalse(error.diagnostic.orEmpty().contains("PRIVATE_BODY"))
            assertNull(error.cause)
        }
    }

    @Test fun voiceDiagnosticsKeepSubscriptionClassificationWithoutCopyingArbitraryProviderFields() {
        val failure = PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.HTTP, 403,
            code = "PRIVATE_CODE", requestId = "PRIVATE_REQUEST", errorParam = "PRIVATE_PARAMETER",
            stage = PhoneSubscriptionStage.RESPONSE_HEADERS, diagnostic = "PRIVATE_DIAGNOSTIC")
        val diagnostic = voiceDiagnostic(IllegalStateException("Bearer PRIVATE_WRAPPER", failure))
        assertEquals(VoiceFault.AUTH, diagnostic.fault)
        assertEquals(403, diagnostic.httpStatus)
        assertEquals(PhoneSubscriptionFailure.Kind.HTTP, diagnostic.subscriptionKind)
        assertEquals(PhoneSubscriptionStage.RESPONSE_HEADERS, diagnostic.subscriptionStage)
        assertNull(diagnostic.providerCode)
        assertFalse(diagnostic.fields().contains("PRIVATE_"))
    }
}
