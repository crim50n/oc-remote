package dev.minios.ocremote.data.voice

import dev.minios.ocremote.data.api.FixtureEngine
import dev.minios.ocremote.data.api.FixtureResponse
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class PhoneSubscriptionRepositoryTest {
    private val now = 1_800_000_000_000L
    private val json = Json { ignoreUnknownKeys = true }
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private fun encoded(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun signedIdentity(subject: String = "subscriber", nonce: String? = null): String {
        val header = encoded("""{"alg":"RS256","kid":"fixture"}""".toByteArray())
        val claims = buildJsonObject {
            put("iss", SUBSCRIPTION_ISSUER); put("aud", "issued-first"); put("sub", subject)
            put("exp", now / 1000 + 3600); put("iat", now / 1000)
            if (nonce != null) put("nonce", nonce)
        }
        val payload = encoded(claims.toString().toByteArray())
        val data = "$header.$payload"
        val signature = Signature.getInstance("SHA256withRSA").apply { initSign(keys.private); update(data.toByteArray()) }.sign()
        return "$data.${encoded(signature)}"
    }
    private fun jwks(): String {
        val key = keys.public as RSAPublicKey
        fun unsigned(value: java.math.BigInteger) = value.toByteArray().let { if (it[0] == 0.toByte()) it.drop(1).toByteArray() else it }
        return """{"keys":[{"kid":"fixture","kty":"RSA","alg":"RS256","n":"${encoded(unsigned(key.modulus))}","e":"${encoded(unsigned(key.publicExponent))}"}]}"""
    }
    private fun discovery() = """{"issuer":"$SUBSCRIPTION_ISSUER","authorization_endpoint":"$SUBSCRIPTION_ISSUER/api/accounts/authorize","token_endpoint":"$SUBSCRIPTION_ISSUER/api/accounts/oauth/token","jwks_uri":"$SUBSCRIPTION_ISSUER/.well-known/jwks.json","revocation_endpoint":"$SUBSCRIPTION_ISSUER/revoke"}"""
    private fun tokenResponse(subject: String = "subscriber", nonce: String? = null) = buildJsonObject {
        put("access_token", "new-access"); put("refresh_token", "new-refresh")
        put("id_token", signedIdentity(subject, nonce)); put("scope", SUBSCRIPTION_SCOPE); put("token_type", "Bearer")
        put("expires_in", 3600); put("earliest_refresh_at", JsonNull)
    }.toString()
    private fun records(scopes: Set<String> = setOf(DIRECT_SCOPE), nearExpiry: Boolean = true): PhoneSubscriptionRecords {
        fun account(key: String) = PhoneSubscriptionAccount(key, "issued-$key", SUBSCRIPTION_ISSUER, "subscriber",
            "same@example.invalid", PhoneSubscriptionTokens("$key-access", "$key-refresh", "old-id", scopes,
                now + if (nearExpiry) 1000 else 3600000, now + 30L * 86400000, null))
        return PhoneSubscriptionRecords(hostId = "stable-host", accounts = listOf(account("first"), account("second")))
    }
    private class MemoryStore(var records: PhoneSubscriptionRecords) : PhoneSubscriptionPersistence {
        val barriers = mutableSetOf<String>()
        val rotations = mutableSetOf<String>()
        val history = mutableListOf<PhoneSubscriptionRecords>()
        var writes = 0
        var failWrites = false
        var failBarrier = false
        var failWriteAt: Int? = null
        var attempts = 0
        override fun read() = PhoneSubscriptionRecords(hostId = records.hostId, pending = records.pending,
            accounts = records.accounts.map {
                if (it.key in rotations) it.quarantined(it.pendingRefresh)
                else if (it.key in barriers) it.cleared(it.revocationUnconfirmed || it.tokens != null || it.pendingRefresh != null)
                else it
            })
        override fun write(records: PhoneSubscriptionRecords) {
            attempts++
            if (failWrites || attempts == failWriteAt) throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.STORAGE)
            this.records = records; writes++; history += records
        }
        override fun forget(key: String) { barriers.add(key); rotations.remove(key) }
        override fun allow(key: String) { barriers.remove(key); rotations.remove(key) }
        override fun beginRotation(key: String) {
            if (failBarrier) throw PhoneSubscriptionFailure(PhoneSubscriptionFailure.Kind.STORAGE)
            rotations.add(key)
        }
    }
    private fun repository(store: MemoryStore, engine: FixtureEngine) =
        PhoneSubscriptionRepository(store, PhoneSubscriptionAuth(json, voiceBrokerClient(voiceEngineFactory(engine))) { now }) { now }

    @Test fun concurrentRequestsSerializeOneRotatingRefreshAndAtomicallyReplaceWholeTokenSet() = runBlocking {
        val store = MemoryStore(records())
        var refreshes = 0
        val engine = FixtureEngine { request ->
            when (request.url.encodedPath) {
                "/api/accounts/oauth/token" -> { refreshes++; delay(20); FixtureResponse(tokenResponse()) }
                "/.well-known/openid-configuration" -> FixtureResponse(discovery())
                "/.well-known/jwks.json" -> FixtureResponse(jwks())
                else -> error("Only supported direct authentication endpoints allowed")
            }
        }
        val repository = repository(store, engine)
        val values = coroutineScope { List(8) { async { repository.withAccess("first") { it } } }.awaitAll() }
        assertEquals(List(8) { "new-access" }, values)
        assertEquals(1, refreshes)
        assertEquals(2, store.writes)
        assertNull(store.history.first().accounts.first().tokens)
        assertEquals("new-refresh", store.history.first().accounts.first().pendingRefresh)
        val saved = store.records.accounts.first().tokens!!
        assertEquals("new-refresh", saved.refresh)
        assertEquals(now + 3600000, saved.expiresAt)
        assertEquals("second-access", store.records.accounts[1].tokens!!.access)
        assertEquals("stable-host", store.records.hostId)
    }

    @Test fun missingGrantedDirectScopeCannotRefreshDiscoverModelsOrInfer() = runBlocking {
        val engine = FixtureEngine { error("No network is authorized by an identity-only sign-in") }
        val store = MemoryStore(records(setOf("openid")))
        val repository = repository(store, engine)
        try { repository.withAccess("first") { fail("Must not yield access") }; fail("Missing permission") }
        catch (e: PhoneSubscriptionFailure) { assertEquals(PhoneSubscriptionFailure.Kind.PLAN_DISABLED, e.kind) }
        assertTrue(engine.requests.isEmpty())
        assertNotNull(store.records.accounts.first().tokens)
    }

    @Test fun terminalRefreshClearsOnlyUnusableTokensAndRetainsIssuedRegistration() = runBlocking {
        val engine = FixtureEngine { FixtureResponse("""{"error":"invalid_grant"}""", 400) }
        val store = MemoryStore(records())
        val repository = repository(store, engine)
        try { repository.withAccess("first") { fail("Invalid refresh cannot infer") }; fail("Must require sign-in") }
        catch (e: PhoneSubscriptionFailure) { assertEquals("invalid_grant", e.code) }
        assertNull(store.records.accounts.first().tokens)
        assertEquals("issued-first", store.records.accounts.first().clientId)
        assertNotNull(store.records.accounts[1].tokens)
        assertEquals(1, engine.requests.size)
    }

    @Test fun transientRefreshFailurePreservesCredentialsAndNeverRetriesOrFallsBack() = runBlocking {
        val engine = FixtureEngine { FixtureResponse("""{"detail":"temporary infrastructure failure"}""", 503) }
        val store = MemoryStore(records())
        val repository = repository(store, engine)
        try { repository.withAccess("first") { fail("No inference on failed refresh") }; fail("Must fail") }
        catch (e: PhoneSubscriptionFailure) { assertEquals(503, e.status) }
        assertEquals("first-refresh", store.records.accounts.first().tokens!!.refresh)
        assertEquals(0, store.writes)
        assertEquals(1, engine.requests.size)
    }

    @Test fun refreshIdentityMismatchCannotReplaceAccountOrYieldAnAccessToken() = runBlocking {
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/accounts/oauth/token" -> FixtureResponse(tokenResponse("another-subscriber"))
            "/.well-known/openid-configuration" -> FixtureResponse(discovery())
            "/.well-known/jwks.json" -> FixtureResponse(jwks())
            else -> error("Unexpected endpoint")
        } }
        val store = MemoryStore(records())
        val repository = repository(store, engine)
        try { repository.withAccess("first") { fail("Wrong account cannot infer") }; fail("Must fail") }
        catch (e: PhoneSubscriptionFailure) { assertEquals(PhoneSubscriptionFailure.Kind.IDENTITY, e.kind) }
        assertNull(store.records.accounts.first().tokens)
        assertEquals("new-refresh", store.records.accounts.first().pendingRefresh)
        assertEquals("subscriber", store.records.accounts.first().subject)
        assertTrue(store.records.accounts.first().revocationUnconfirmed)
    }

    @Test fun logoutCancelsInferenceClearsTokensDespiteUnconfirmedRevocationAndPreservesOtherAccounts() = runBlocking {
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/.well-known/openid-configuration" -> FixtureResponse(discovery())
            "/revoke" -> FixtureResponse("", 503)
            else -> error("Logout must not refresh or infer")
        } }
        val store = MemoryStore(records(nearExpiry = false))
        val repository = repository(store, engine)
        val started = CompletableDeferred<Unit>()
        val request = launch {
            repository.withAccess("first") { started.complete(Unit); awaitCancellation() }
        }
        started.await()
        repository.signOut("first")
        request.join()
        assertTrue(request.isCancelled)
        assertNull(store.records.accounts.first().tokens)
        assertNotNull(store.records.accounts[1].tokens)
        assertEquals("stable-host", store.records.hostId)
        assertTrue(repository.state.value.remoteRevocationUnconfirmed)
        assertTrue("first" in store.barriers)
    }

    @Test fun syntheticLoopbackRegistrationUsesIssuedClientAndCommitsOnlyAfterSignedNonceValidation() = runBlocking {
        var nonce: String? = null
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/accounts/oauth/token" -> {
                val body = (request.body as io.ktor.http.content.TextContent).text
                val fields = io.ktor.http.parseQueryString(body)
                assertEquals("issued-first", fields["client_id"])
                assertEquals(SUBSCRIPTION_RESOURCE, fields["resource"])
                assertFalse(fields.names().contains("client_secret"))
                FixtureResponse(tokenResponse(nonce = nonce))
            }
            "/.well-known/openid-configuration" -> FixtureResponse(discovery())
            "/.well-known/jwks.json" -> FixtureResponse(jwks())
            else -> error("No provider/model/server call allowed during sign-in")
        } }
        val store = MemoryStore(PhoneSubscriptionRecords(hostId = "stable-host"))
        val repository = repository(store, engine)
        var callback: Job? = null
        repository.signIn(null) { authorization ->
            val url = io.ktor.http.Url(authorization)
            nonce = url.parameters["nonce"]
            assertEquals("dynamic_agent_client", url.parameters["client_id"])
            assertEquals("stable-host", url.parameters["ext_agent_host_id"])
            val redirect = java.net.URI(url.parameters["redirect_uri"])
            val state = url.parameters["state"]
            callback = launch(Dispatchers.IO) {
                java.net.Socket("127.0.0.1", redirect.port).use { peer ->
                    peer.soTimeout = 5000
                    peer.getOutputStream().write(("GET /auth/callback?state=$state&code=fixture-code&client_id=issued-first HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:${redirect.port}\r\n\r\n").toByteArray())
                    assertTrue(peer.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 200"))
                }
            }
        }
        callback?.join()
        assertEquals(1, store.records.accounts.size)
        val saved = store.records.accounts.single()
        assertEquals("issued-first", saved.clientId)
        assertEquals("subscriber", saved.subject)
        assertEquals("new-refresh", saved.tokens!!.refresh)
        assertTrue(DIRECT_SCOPE in saved.tokens!!.scopes)
        assertTrue(store.records.pending.isEmpty())
        assertEquals("stable-host", store.records.hostId)
        assertEquals(saved.key, repository.state.value.welcomeAccount)
    }

    @Test fun logoutDuringRotatingRefreshRevokesLatestReplacementAndCannotRestoreLoggedOutTokens() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var revoked: String? = null
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/accounts/oauth/token" -> {
                started.complete(Unit); release.await(); FixtureResponse(tokenResponse())
            }
            "/.well-known/openid-configuration" -> FixtureResponse(discovery())
            "/.well-known/jwks.json" -> FixtureResponse(jwks())
            "/revoke" -> {
                revoked = io.ktor.http.parseQueryString((request.body as io.ktor.http.content.TextContent).text)["token"]
                FixtureResponse("", 200)
            }
            else -> error("No inference after logout")
        } }
        val store = MemoryStore(records())
        val repository = repository(store, engine)
        val inference = launch { repository.withAccess("first") { fail("Logout canceled this request") } }
        started.await()
        val logout = launch { repository.signOut("first") }
        yield()
        release.complete(Unit)
        logout.join(); inference.join()
        assertEquals("new-refresh", revoked)
        assertNull(store.records.accounts.first().tokens)
        assertNotNull(store.records.accounts[1].tokens)
        assertTrue(inference.isCancelled)
        assertFalse(repository.state.value.remoteRevocationUnconfirmed)
    }

    @Test fun postRefreshDiscoveryOrJwksFailureQuarantinesReplacementAndLogoutNeverUsesConsumedToken() = runBlocking {
        for (stage in listOf("discovery", "jwks")) {
            var validationAvailable = false
            var refreshes = 0
            var revoked: String? = null
            val engine = FixtureEngine { request -> when (request.url.encodedPath) {
                "/api/accounts/oauth/token" -> { refreshes++; FixtureResponse(tokenResponse()) }
                "/.well-known/openid-configuration" ->
                    if (stage == "discovery" && !validationAvailable) FixtureResponse("{}", 503) else FixtureResponse(discovery())
                "/.well-known/jwks.json" ->
                    if (!validationAvailable) FixtureResponse("{}", 503) else FixtureResponse(jwks())
                "/revoke" -> {
                    revoked = io.ktor.http.parseQueryString((request.body as io.ktor.http.content.TextContent).text)["token"]
                    FixtureResponse("", 200)
                }
                else -> error("Unvalidated replacement cannot infer or discover models")
            } }
            val store = MemoryStore(records())
            val repository = repository(store, engine)
            try { repository.withAccess("first") { fail("No unvalidated access") }; fail("Validation must fail") }
            catch (e: PhoneSubscriptionFailure) { assertEquals(503, e.status) }
            assertNull(store.records.accounts.first().tokens)
            assertEquals("new-refresh", store.records.accounts.first().pendingRefresh)
            assertTrue(store.records.accounts.first().revocationUnconfirmed)
            assertEquals("second-access", store.records.accounts[1].tokens!!.access)
            try { repository.withAccess("first") { fail("No stale fallback") }; fail("Reauthorization required") }
            catch (e: PhoneSubscriptionFailure) { assertEquals(PhoneSubscriptionFailure.Kind.AUTHORIZATION, e.kind) }
            assertEquals(1, refreshes)
            validationAvailable = true
            repository.signOut("first")
            assertEquals("new-refresh", revoked)
            assertNull(store.records.accounts.first().pendingRefresh)
            assertFalse(repository.state.value.remoteRevocationUnconfirmed)
        }
    }

    @Test fun postRefreshPersistenceFailureNeverYieldsAccessOrRestoresConsumedGrant() = runBlocking {
        for (failureAt in listOf(1, 2)) {
            var refreshed = 0
            var revoked: String? = null
            val engine = FixtureEngine { request -> when (request.url.encodedPath) {
                "/api/accounts/oauth/token" -> { refreshed++; FixtureResponse(tokenResponse()) }
                "/.well-known/openid-configuration" -> FixtureResponse(discovery())
                "/.well-known/jwks.json" -> FixtureResponse(jwks())
                "/revoke" -> {
                    revoked = io.ktor.http.parseQueryString((request.body as io.ktor.http.content.TextContent).text)["token"]
                    FixtureResponse("", 200)
                }
                else -> error("No inference after failed persistence")
            } }
            val store = MemoryStore(records()).apply { failWriteAt = failureAt }
            val repository = repository(store, engine)
            try { repository.withAccess("first") { fail("Failed commit cannot yield access") }; fail("Must fail") }
            catch (e: PhoneSubscriptionFailure) { assertEquals(PhoneSubscriptionFailure.Kind.STORAGE, e.kind) }
            assertNull(store.read().accounts.first().tokens)
            assertEquals("new-refresh", store.records.accounts.first().pendingRefresh)
            assertEquals("subscriber", store.records.accounts.first().subject)
            assertEquals(1, refreshed)
            repository.signOut("first")
            assertEquals("new-refresh", revoked)
        }
    }

    @Test fun persistentStorageFailureAfterRotationRestartsBlockedAndLogoutStaysUnconfirmed() = runBlocking {
        var refreshes = 0
        var revokes = 0
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/accounts/oauth/token" -> { refreshes++; FixtureResponse(tokenResponse()) }
            "/revoke" -> { revokes++; error("Consumed old refresh must never be used for revocation") }
            else -> error("Prepared replacement could not be persisted; no validation/inference should start")
        } }
        val store = MemoryStore(records()).apply { failWrites = true }
        val firstOwner = repository(store, engine)
        try { firstOwner.withAccess("first") { fail("No access") }; fail("Must fail") }
        catch (e: PhoneSubscriptionFailure) { assertEquals(PhoneSubscriptionFailure.Kind.STORAGE, e.kind) }
        assertEquals(1, refreshes)
        assertEquals("first-refresh", store.records.accounts.first().tokens!!.refresh) // Old file is physically unchanged.
        assertNull(store.read().accounts.first().tokens) // Durable rotation barrier prevents its restoration.
        assertTrue(store.read().accounts.first().revocationUnconfirmed)
        val restartedOwner = repository(store, engine)
        try { restartedOwner.withAccess("first") { fail("No stale restart access") }; fail("Reauthorization required") }
        catch (e: PhoneSubscriptionFailure) { assertEquals(PhoneSubscriptionFailure.Kind.AUTHORIZATION, e.kind) }
        restartedOwner.signOut("first")
        assertEquals(1, refreshes)
        assertEquals(0, revokes)
        assertTrue(restartedOwner.state.value.remoteRevocationUnconfirmed)
        assertNull(store.read().accounts.first().tokens)
    }

    @Test fun durableBarrierFailurePreventsRefreshGrant() = runBlocking {
        val engine = FixtureEngine { error("Storage must admit rotation before any consuming grant") }
        val store = MemoryStore(records()).apply { failBarrier = true }
        try { repository(store, engine).withAccess("first") { fail("No access") }; fail("Must fail") }
        catch (e: PhoneSubscriptionFailure) { assertEquals(PhoneSubscriptionFailure.Kind.STORAGE, e.kind) }
        assertTrue(engine.requests.isEmpty())
        assertEquals("first-refresh", store.records.accounts.first().tokens!!.refresh)
    }

    @Test fun cancellationAfterRotationWithFailedValidationStillRevokesReplacement() = runBlocking {
        val validating = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var revoked: String? = null
        var discoveries = 0
        val engine = FixtureEngine { request -> when (request.url.encodedPath) {
            "/api/accounts/oauth/token" -> FixtureResponse(tokenResponse())
            "/.well-known/openid-configuration" -> {
                discoveries++
                if (discoveries == 1) {
                    validating.complete(Unit); release.await(); FixtureResponse("{}", 503)
                } else FixtureResponse(discovery())
            }
            "/revoke" -> {
                revoked = io.ktor.http.parseQueryString((request.body as io.ktor.http.content.TextContent).text)["token"]
                FixtureResponse("", 200)
            }
            else -> error("No inference/unvalidated-key use")
        } }
        val store = MemoryStore(records())
        val repository = repository(store, engine)
        val inference = launch {
            try { repository.withAccess("first") { fail("Canceled request cannot infer") } }
            catch (_: PhoneSubscriptionFailure) { }
        }
        validating.await()
        assertNull(store.records.accounts.first().tokens)
        assertEquals("new-refresh", store.records.accounts.first().pendingRefresh)
        val logout = launch { repository.signOut("first") }
        yield()
        release.complete(Unit)
        logout.join(); inference.join()
        assertEquals("new-refresh", revoked)
        assertNull(store.records.accounts.first().tokens)
        assertNull(store.records.accounts.first().pendingRefresh)
        assertFalse(repository.state.value.remoteRevocationUnconfirmed)
    }
}
