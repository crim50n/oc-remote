package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.V2ResponseLimits
import dev.minios.ocremote.data.api.readV2Response
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.StringReader
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64

internal fun subscriptionJson(json: Json, text: String): JsonObject =
    readV2Response(json, StringReader(text), "phone-subscription",
        V2ResponseLimits(16384, 256 * 1024, 24, 64 * 1024, rejectDuplicateKeys = true)) as? JsonObject
        ?: throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.PROTOCOL)

internal fun JsonObject.subscriptionString(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal class PhoneSubscriptionIdentity(val issuer: String, val subject: String, val email: String?)

/** RS256 only; rejects symmetric/none algorithms, untrusted JWT URLs and ambiguous signing keys. */
internal class PhoneSubscriptionIdValidator(private val json: Json, private val now: () -> Long) {
    fun validate(token: String, clientId: String, nonce: String?, jwks: JsonObject,
        requireNonce: Boolean = true): PhoneSubscriptionIdentity {
        try {
            if (requireNonce) require(!nonce.isNullOrBlank())
            require(token.length <= 64 * 1024)
            val parts = token.split('.')
            require(parts.size == 3)
            val decoder = Base64.getUrlDecoder()
            val header = subscriptionJson(json, decoder.decode(parts[0]).toString(Charsets.UTF_8))
            require(header.subscriptionString("alg") == "RS256" && header["crit"] == null)
            val kid = requireNotNull(header.subscriptionString("kid"))
            val keys = (jwks["keys"] as? JsonArray).orEmpty().map { it.jsonObject }
            val key = keys.single { it.subscriptionString("kid") == kid &&
                it.subscriptionString("kty") == "RSA" && it.subscriptionString("use") in setOf(null, "sig") &&
                it.subscriptionString("alg") in setOf(null, "RS256") }
            val modulus = BigInteger(1, decoder.decode(key.subscriptionString("n")))
            val exponent = BigInteger(1, decoder.decode(key.subscriptionString("e")))
            require(modulus.bitLength() in 2048..8192)
            val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent))
            val verifier = Signature.getInstance("SHA256withRSA")
            verifier.initVerify(publicKey)
            verifier.update("${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII))
            require(verifier.verify(decoder.decode(parts[2])))
            val claims = subscriptionJson(json, decoder.decode(parts[1]).toString(Charsets.UTF_8))
            require(claims.subscriptionString("iss") == SUBSCRIPTION_ISSUER)
            val audience = when (val aud = claims["aud"]) {
                is JsonPrimitive -> listOf(requireNotNull(aud.takeIf { it.isString }?.content))
                is JsonArray -> aud.map { requireNotNull((it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content) }
                else -> error("Missing audience")
            }
            require(clientId in audience && audience.isNotEmpty())
            if (audience.size > 1) require(claims.subscriptionString("azp") == clientId)
            claims.subscriptionString("azp")?.let { require(it == clientId) }
            val seconds = now() / 1000
            fun numericClaim(name: String) = requireNotNull((claims[name] as? JsonPrimitive)
                ?.takeUnless { it.isString }?.longOrNull)
            val expiry = numericClaim("exp")
            val issued = numericClaim("iat")
            require(expiry > seconds - 5 && issued <= seconds + 5 && issued < expiry)
            if (claims["nbf"] != null) require(numericClaim("nbf") <= seconds + 5)
            if (nonce != null && (requireNonce || claims["nonce"] != null))
                require(claims.subscriptionString("nonce") == nonce)
            val subject = requireNotNull(claims.subscriptionString("sub")).also { require(it.length in 1..1024) }
            return PhoneSubscriptionIdentity(SUBSCRIPTION_ISSUER, subject,
                claims.subscriptionString("email")?.takeIf { it.length <= 320 && it.none(Char::isISOControl) })
        } catch (_: Exception) { throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.IDENTITY) }
    }
}

internal class PhoneSubscriptionAttempt(
    val state: String,
    val nonce: String,
    val verifier: String,
    val redirect: String,
    val clientId: String?,
) {
    override fun toString() = "PhoneSubscriptionAttempt(redacted)"
    fun authorizationUrl(hostId: String, account: PhoneSubscriptionAccount?): String = URLBuilder(
        "$SUBSCRIPTION_ISSUER/api/accounts/authorize",
    ).apply {
        parameters.append("client_id", clientId ?: "dynamic_agent_client")
        if (clientId == null) parameters.append("agent_name_hint", "OC Remote")
        parameters.append("ext_agent_host_id", hostId)
        parameters.append("response_type", "code")
        parameters.append("redirect_uri", redirect)
        parameters.append("scope", SUBSCRIPTION_SCOPE)
        parameters.append("resource", SUBSCRIPTION_RESOURCE)
        parameters.append("state", state)
        parameters.append("nonce", nonce)
        parameters.append("code_challenge_method", "S256")
        parameters.append("code_challenge", Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))))
        account?.tokens?.id?.let { parameters.append("id_token_hint", it) }
        account?.email?.let { parameters.append("login_hint", it) }
        if (account?.tokens?.scopes?.let { DIRECT_SCOPE !in it } == true)
            parameters.append("prompt", "consent")
    }.buildString()

    fun callback(target: String): Pair<String, String> {
        try {
            val uri = URI(target)
            require(!uri.isAbsolute && uri.rawPath == "/auth/callback" && uri.rawFragment == null)
            val values = linkedMapOf<String, String>()
            require(target.length <= 16 * 1024)
            uri.rawQuery.orEmpty().split('&').filter { it.isNotBlank() }.forEach {
                val pair = it.split('=', limit = 2)
                val name = URLDecoder.decode(pair[0], "UTF-8")
                require(name !in values)
                values[name] = URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
            }
            require(MessageDigest.isEqual(state.toByteArray(), values["state"]?.toByteArray() ?: byteArrayOf()))
            if ("error" in values) throw PhoneSubscriptionFailure(
                PhoneSubscriptionFailure.Kind.AUTHORIZATION, verifiedAuthorizationError = true)
            val issued = values["client_id"] ?: clientId
            require(!issued.isNullOrBlank() && issued != "dynamic_agent_client" &&
                issued.matches(Regex("[a-zA-Z0-9._-]{1,256}")))
            require(clientId == null || issued == clientId)
            val code = requireNotNull(values["code"]).also { require(it.isNotBlank() && it.length <= 8192) }
            return issued to code
        } catch (e: PhoneSubscriptionFailure) { throw e }
        catch (_: Exception) { throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.AUTHORIZATION) }
    }
}

/** Listener exists before browser launch; exact IPv4 loopback/path, bounded input and attempt lifetime. */
internal class PhoneSubscriptionLoopback(
    private val attemptTimeoutMs: Long = 180_000,
    private val peerTimeoutMs: Int = 2000,
) : AutoCloseable {
    private val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 100 }
    val redirect = "http://127.0.0.1:${socket.localPort}/auth/callback"
    suspend fun receive(attempt: PhoneSubscriptionAttempt, page: PhoneSubscriptionPage = PhoneSubscriptionPage(),
        complete: suspend (Pair<String, String>) -> Boolean = { false },
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        withTimeout(attemptTimeoutMs) {
            while (true) {
                ensureActive()
                val peer = try { socket.accept() } catch (_: SocketTimeoutException) { continue }
                val result = peer.use { connection ->
                    var callbackAccepted = false
                    try {
                        val deadline = System.nanoTime() + peerTimeoutMs * 1_000_000L
                        val input = connection.getInputStream()
                        val request = StringBuilder()
                        while (!request.endsWith("\r\n\r\n")) {
                            ensureActive()
                            require(request.length < 20 * 1024)
                            val remaining = (deadline - System.nanoTime()) / 1_000_000
                            if (remaining <= 0) throw SocketTimeoutException()
                            connection.soTimeout = minOf(remaining, 100).toInt().coerceAtLeast(1)
                            val char = try { input.read() } catch (_: SocketTimeoutException) { continue }
                            require(char >= 0 && char < 128)
                            request.append(char.toChar())
                        }
                        val line = request.toString().substringBefore("\r\n").split(' ')
                        if (line.size != 3 || line[0] != "GET" ||
                            line[2] !in setOf("HTTP/1.0", "HTTP/1.1") || !line[1].startsWith("/auth/callback?")) {
                            respond(connection, 404, page, PhoneSubscriptionPage.Result.FAILURE)
                            null
                        } else {
                            val callback = attempt.callback(line[1])
                            callbackAccepted = true
                            // Show success only after token/identity validation AND durable storage.
                            // A closed browser cannot discard the committed result or replay the grant.
                            val finished = complete(callback)
                            respond(connection, 200, page, if (finished) PhoneSubscriptionPage.Result.SUCCESS else PhoneSubscriptionPage.Result.RECEIVED)
                            callback
                        }
                    } catch (e: CancellationException) {
                        respond(connection, 400, page, PhoneSubscriptionPage.Result.FAILURE)
                        throw e
                    } catch (e: PhoneSubscriptionFailure) {
                        respond(connection, 400, page, PhoneSubscriptionPage.Result.FAILURE)
                        if (callbackAccepted || e.verifiedAuthorizationError) throw e
                        null
                    } catch (e: Exception) {
                        respond(connection, 400, page, PhoneSubscriptionPage.Result.FAILURE)
                        if (callbackAccepted) throw e
                        dev.minios.ocremote.logging.AppLogger.e("PhoneSubscription", "Rejected invalid loopback peer")
                        null
                    }
                }
                if (result != null) return@withTimeout result
            }
            @Suppress("UNREACHABLE_CODE")
            error("Listener ended")
        }
    }
    private fun respond(peer: java.net.Socket, status: Int, page: PhoneSubscriptionPage, result: PhoneSubscriptionPage.Result) {
        try {
            val body = page.html(result).toByteArray(Charsets.UTF_8)
            val headers = "HTTP/1.1 $status Result\r\nCache-Control: no-store\r\n" +
                "Content-Type: text/html; charset=utf-8\r\nReferrer-Policy: no-referrer\r\n" +
                "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'\r\n" +
                "X-Content-Type-Options: nosniff\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n"
            peer.getOutputStream().apply { write(headers.toByteArray(Charsets.US_ASCII)); write(body); flush() }
        } catch (_: java.io.IOException) {
            dev.minios.ocremote.logging.AppLogger.e("PhoneSubscription", "Loopback peer closed before acknowledgement")
        }
    }
    override fun close() = socket.close()
}

internal fun subscriptionRandom(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }
    .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

internal class PhoneSubscriptionAuth(
    private val json: Json,
    private val clientProvider: suspend () -> HttpClient,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(json: Json, client: HttpClient, now: () -> Long = System::currentTimeMillis) : this(json, { client }, now)
    private suspend fun discovery(): JsonObject = getJson("$SUBSCRIPTION_ISSUER/.well-known/openid-configuration").also {
        require(it.subscriptionString("issuer") == SUBSCRIPTION_ISSUER)
        require(it.subscriptionString("authorization_endpoint") == "$SUBSCRIPTION_ISSUER/api/accounts/authorize")
        require(it.subscriptionString("token_endpoint") == "$SUBSCRIPTION_ISSUER/api/accounts/oauth/token")
    }

    private fun trustedEndpoint(value: String?): String = requireNotNull(value).also {
        val url = URI(it)
        require(url.scheme == "https" && url.host == "auth.openai.com" &&
            url.port in setOf(-1, 443) && url.rawUserInfo == null && url.rawFragment == null && url.rawQuery == null)
    }

    suspend fun identity(id: String, clientId: String, nonce: String?, requireNonce: Boolean = true): PhoneSubscriptionIdentity {
        // A fresh bounded JWKS fetch also handles an unfamiliar kid without caching stale signing keys.
        val jwks = getJson(trustedEndpoint(discovery().subscriptionString("jwks_uri")))
        return PhoneSubscriptionIdValidator(json, now).validate(id, clientId, nonce, jwks, requireNonce)
    }

    suspend fun exchange(clientId: String, code: String, attempt: PhoneSubscriptionAttempt) = tokens(mapOf(
        "grant_type" to "authorization_code", "client_id" to clientId, "code" to code,
        "code_verifier" to attempt.verifier, "redirect_uri" to attempt.redirect, "resource" to SUBSCRIPTION_RESOURCE,
    ))

    suspend fun refresh(account: PhoneSubscriptionAccount): PhoneSubscriptionTokens = tokens(mapOf(
        "grant_type" to "refresh_token", "client_id" to account.clientId,
        "refresh_token" to requireNotNull(account.tokens).refresh, "resource" to SUBSCRIPTION_RESOURCE,
    ))

    suspend fun revoke(account: PhoneSubscriptionAccount, refresh: String =
        account.pendingRefresh ?: requireNotNull(account.tokens).refresh): Boolean {
        val endpoint = trustedEndpoint(discovery().subscriptionString("revocation_endpoint"))
        return clientProvider().preparePost(endpoint) {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody(listOf("token" to refresh,
                "token_type_hint" to "refresh_token", "client_id" to account.clientId).formUrlEncode())
        }.execute { it.status.value == 200 }
    }

    private suspend fun tokens(fields: Map<String, String>): PhoneSubscriptionTokens {
        val root = clientProvider().preparePost("$SUBSCRIPTION_ISSUER/api/accounts/oauth/token") {
            contentType(ContentType.Application.FormUrlEncoded)
            header(HttpHeaders.CacheControl, "no-store")
            setBody(fields.toList().formUrlEncode())
        }.execute { response -> readJson(response) }
        require(root.subscriptionString("token_type")?.equals("Bearer", true) == true)
        fun secret(name: String) = requireNotNull(root.subscriptionString(name)).also {
            require(it.length in 1..64 * 1024 && it.none { c -> c.isISOControl() || c.isWhitespace() })
        }
        val lifetime = requireNotNull(root["expires_in"]?.jsonPrimitive?.longOrNull)
        require(lifetime in 1..86400)
        val earliest = root["earliest_refresh_at"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.let {
            it.longOrNull?.let { seconds -> Math.multiplyExact(seconds, 1000) }
                ?: java.time.Instant.parse(it.content).toEpochMilli()
        }
        val savedAt = now()
        return PhoneSubscriptionTokens(secret("access_token"), secret("refresh_token"), secret("id_token"),
            requireNotNull(root.subscriptionString("scope")).split(' ').filter { it.isNotBlank() }.toSet(),
            savedAt + lifetime * 1000, savedAt + 30L * 24 * 60 * 60 * 1000, earliest)
    }

    suspend fun getJson(url: String, bearer: String? = null, stage: PhoneSubscriptionStage? = null): JsonObject =
        subscriptionAtStage(stage) {
            clientProvider().prepareGet(url) {
                if (bearer != null) header(HttpHeaders.Authorization, "Bearer $bearer")
                header(HttpHeaders.CacheControl, "no-store")
            }.execute { response -> subscriptionAtStage(stage, response.status.value) { readJson(response) } }
        }

    /** The account catalog has its own streaming budget; OAuth/JWKS keep the small readJson limit. */
    suspend fun modelCatalog(bearer: String): JsonObject = subscriptionAtStage(PhoneSubscriptionStage.CATALOG_HTTP) {
        clientProvider().prepareGet("$SUBSCRIPTION_RESOURCE/models") {
            header(HttpHeaders.Authorization, "Bearer $bearer")
            header(HttpHeaders.CacheControl, "no-store")
        }.execute { response ->
            subscriptionAtStage(PhoneSubscriptionStage.CATALOG_HTTP, response.status.value) {
                if (response.status.value != 200) readJson(response) // Preserve structured HTTP errors.
                else subscriptionAtStage(PhoneSubscriptionStage.CATALOG_DECODE, response.status.value) {
                    withContext(Dispatchers.IO) {
                        response.bodyAsChannel().toInputStream(currentCoroutineContext()[Job]).use {
                            readSubscriptionCatalog(json, it)
                        }
                    }
                }
            }
        }
    }

    private suspend fun readJson(response: HttpResponse): JsonObject {
        val text = withContext(Dispatchers.IO) {
            response.bodyAsChannel().toInputStream(currentCoroutineContext()[Job]).use {
                it.readBytesLimited(256 * 1024).toString(Charsets.UTF_8)
            }
        }
        val root = runCatching { subscriptionJson(json, text) }.getOrNull()
        if (response.status.value != 200) {
            val code = (root?.get("error") as? JsonObject)?.subscriptionString("code")
                ?: root?.subscriptionString("error")
            throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.HTTP, response.status.value,
                code?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,128}")) },
                (response.headers["x-request-id"] ?: response.headers["openai-request-id"])
                    ?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,128}")) },
                bodyShape = when { root != null -> "object"; text.isBlank() -> "empty"; else -> "non-object" })
        }
        return root ?: throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.PROTOCOL)
    }
}
