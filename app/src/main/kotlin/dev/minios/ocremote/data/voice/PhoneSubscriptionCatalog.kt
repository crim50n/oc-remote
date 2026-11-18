package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.V2LimitedInputStream
import dev.minios.ocremote.data.api.V2ResponseLimitException
import dev.minios.ocremote.data.api.V2ResponseLimits
import dev.minios.ocremote.data.api.readV2Response
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction

/** This is a catalog budget, NOT an authentication/credential-response budget.
 * Read the decoded HTTP stream once, discarding unused model instructions/metadata rather than
 * buffering the full response. No partial/truncated catalogs are returned on a limit or error.
 */
internal const val SUBSCRIPTION_CATALOG_MAX_BYTES = 16 * 1024 * 1024

internal fun readSubscriptionCatalog(json: Json, input: InputStream): JsonObject {
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
    try {
        return InputStreamReader(V2LimitedInputStream(input, SUBSCRIPTION_CATALOG_MAX_BYTES.toLong()), decoder).use { reader ->
            readV2Response(json, reader, "/phone-subscription-models", V2ResponseLimits(
                maxNodes = 16_384,
                maxRetainedChars = 2 * 1024 * 1024,
                maxDepth = 32,
                maxLiteralChars = 4 * 1024 * 1024,
                rejectDuplicateKeys = true,
            )) as? JsonObject ?: throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.PROTOCOL)
        }
    } catch (error: CancellationException) { throw error }
    catch (error: PhoneSubscriptionFailure) { throw error }
    catch (error: Exception) {
        throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.PROTOCOL,
            code = if (error is V2ResponseLimitException) "catalog_limit_exceeded" else "invalid_model_catalog",
            diagnostic = subscriptionExceptionFields(error))
    }
}
