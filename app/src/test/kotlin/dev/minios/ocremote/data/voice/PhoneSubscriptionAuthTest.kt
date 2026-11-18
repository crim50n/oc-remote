package dev.minios.ocremote.data.voice

import io.ktor.http.Url
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.net.URLEncoder
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class PhoneSubscriptionAuthTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val now = 1_800_000_000_000L
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private fun encoded(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun encoded(value: String) = encoded(value.toByteArray(Charsets.UTF_8))
    private val jwks get() = buildJsonObject {
        val key = keys.public as RSAPublicKey
        fun unsigned(value: java.math.BigInteger) = value.toByteArray().let { if (it[0] == 0.toByte()) it.drop(1).toByteArray() else it }
        putJsonArray("keys") { add(buildJsonObject {
            put("kid", "fixture"); put("kty", "RSA"); put("alg", "RS256"); put("use", "sig")
            put("n", encoded(unsigned(key.modulus))); put("e", encoded(unsigned(key.publicExponent)))
        }) }
    }
    private fun claims() = buildJsonObject {
        put("iss", SUBSCRIPTION_ISSUER); put("sub", "subscriber")
        put("aud", "issued-client"); put("exp", now / 1000 + 3600); put("iat", now / 1000)
        put("nonce", "nonce"); put("email", "fixture@example.invalid")
    }
    private fun jwt(claims: JsonObject, algorithm: String = "RS256"): String {
        val prefix = encoded("""{"alg":"$algorithm","kid":"fixture"}""") + "." + encoded(claims.toString())
        val signature = Signature.getInstance("SHA256withRSA").apply {
            initSign(keys.private); update(prefix.toByteArray(Charsets.US_ASCII))
        }.sign()
        return "$prefix.${encoded(signature)}"
    }
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Unverified authorization must fail") }
        catch (_: PhoneSubscriptionFailure) { }
    }

    @Test fun initialRegistrationUsesActualAppStableHostFreshStateNoncePkceAndExactLoopback() {
        val attempt = PhoneSubscriptionAttempt("state", "nonce", "verifier", "http://127.0.0.1:23456/auth/callback", null)
        val url = Url(attempt.authorizationUrl("host", null))
        assertEquals("auth.openai.com", url.host)
        assertEquals("/api/accounts/authorize", url.encodedPath)
        assertEquals("dynamic_agent_client", url.parameters["client_id"])
        assertEquals("OC Remote", url.parameters["agent_name_hint"])
        assertEquals(SUBSCRIPTION_SCOPE, url.parameters["scope"])
        assertEquals(SUBSCRIPTION_RESOURCE, url.parameters["resource"])
        assertEquals("S256", url.parameters["code_challenge_method"])
        assertEquals("state", url.parameters["state"])
        assertEquals("nonce", url.parameters["nonce"])
        assertEquals("http://127.0.0.1:23456/auth/callback", url.parameters["redirect_uri"])
        assertFalse(url.parameters.names().contains("client_secret"))
        assertNotEquals(subscriptionRandom(), subscriptionRandom())
    }

    @Test fun returningRegistrationNeverUsesDynamicIdAndHintsStayOnSelectedAccount() {
        val tokens = PhoneSubscriptionTokens("access", "refresh", "hint", setOf(DIRECT_SCOPE), now + 3600000, now + 9999999, null)
        val account = PhoneSubscriptionAccount("local", "issued-client", SUBSCRIPTION_ISSUER, "subscriber", "fixture@example.invalid", tokens)
        val attempt = PhoneSubscriptionAttempt("state", "nonce", "verifier", "http://127.0.0.1:2222/auth/callback", "issued-client")
        val url = Url(attempt.authorizationUrl("same-host", account))
        assertEquals("issued-client", url.parameters["client_id"])
        assertEquals("same-host", url.parameters["ext_agent_host_id"])
        assertNull(url.parameters["agent_name_hint"])
        assertEquals("hint", url.parameters["id_token_hint"])
        assertEquals(account.email, url.parameters["login_hint"])
        assertEquals("issued-client" to "code", attempt.callback("/auth/callback?state=state&code=code"))
        rejects { attempt.callback("/auth/callback?state=state&code=code&client_id=other") }
    }

    @Test fun callbacksRejectMissingDynamicOrReplacedClientStateErrorsDuplicatesAndWrongPaths() {
        val attempt = PhoneSubscriptionAttempt("state", "nonce", "verifier", "http://127.0.0.1:2222/auth/callback", null)
        for (query in listOf(
            "/auth/callback?state=wrong&code=code&client_id=issued",
            "/auth/callback?state=state&code=code",
            "/auth/callback?state=state&code=code&client_id=dynamic_agent_client",
            "/auth/callback?state=state&error=access_denied&code=code&client_id=issued",
            "/auth/callback?state=state&state=state&code=code&client_id=issued",
            "/callback?state=state&code=code&client_id=issued",
            "http://localhost:2222/auth/callback?state=state&code=code&client_id=issued",
        )) rejects { attempt.callback(query) }
        val code = URLEncoder.encode("a+b/c", "UTF-8")
        assertEquals("issued" to "a+b/c", attempt.callback("/auth/callback?state=state&code=$code&client_id=issued"))
    }

    @Test fun validatesSignedIssuerClientAudienceExpiryIssuedTimeAndNonce() {
        val validator = PhoneSubscriptionIdValidator(json) { now }
        val identity = validator.validate(jwt(claims()), "issued-client", "nonce", jwks)
        assertEquals("subscriber", identity.subject)
        assertEquals(SUBSCRIPTION_ISSUER, identity.issuer)
        for ((name, wrong) in listOf(
            "iss" to JsonPrimitive("https://attacker.invalid"),
            "aud" to JsonPrimitive("other-client"),
            "exp" to JsonPrimitive(now / 1000 - 60),
            "iat" to JsonPrimitive(now / 1000 + 60),
            "nonce" to JsonPrimitive("wrong"),
            "sub" to JsonPrimitive(""),
        )) rejects { validator.validate(jwt(JsonObject(claims() + (name to wrong))), "issued-client", "nonce", jwks) }
        rejects { validator.validate(jwt(JsonObject(claims() - "iat")), "issued-client", "nonce", jwks) }
    }

    @Test fun rejectsUnsignedWrongSignatureSymmetricAlgorithmsAndAmbiguousKeys() {
        val validator = PhoneSubscriptionIdValidator(json) { now }
        rejects { validator.validate(jwt(claims(), "none"), "issued-client", "nonce", jwks) }
        rejects { validator.validate(jwt(claims(), "HS256"), "issued-client", "nonce", jwks) }
        val valid = jwt(claims())
        rejects { validator.validate(valid.substringBeforeLast('.') + ".AAAA", "issued-client", "nonce", jwks) }
        val doubled = buildJsonObject { put("keys", JsonArray(jwks["keys"]!!.jsonArray + jwks["keys"]!!.jsonArray)) }
        rejects { validator.validate(valid, "issued-client", "nonce", doubled) }
    }

    @Test fun multiAudienceRequiresAuthorizedPartyAndSupportsAudienceArray() {
        val validator = PhoneSubscriptionIdValidator(json) { now }
        val multiple = JsonObject(claims() + ("aud" to JsonArray(listOf(JsonPrimitive("issued-client"), JsonPrimitive("other")))))
        rejects { validator.validate(jwt(multiple), "issued-client", "nonce", jwks) }
        validator.validate(jwt(JsonObject(multiple + ("azp" to JsonPrimitive("issued-client")))), "issued-client", "nonce", jwks)
    }

    @Test fun catalogUsesVisibleDisplayNamesAndExactSlugsInServerOrder() {
        val models = PhoneSubscriptionRepository.decodeModels(subscriptionJson(json, """{"models":[
            {"slug":"z-route","display_name":"First choice","visibility":"list"},
            {"slug":"secret","display_name":"Hidden","visibility":"hide"},
            {"slug":"a-route","display_name":"Second choice","visibility":"list"}]}"""))
        assertEquals(listOf("z-route", "a-route"), models.map { it.slug })
        assertEquals(listOf("First choice", "Second choice"), models.map { it.displayName })
    }
}
