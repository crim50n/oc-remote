package dev.minios.ocremote.data.push

import dev.minios.ocremote.data.push.PushRegistrationResult.ACTIVE
import dev.minios.ocremote.data.push.PushRegistrationResult.INACTIVE
import dev.minios.ocremote.data.push.PushRegistrationResult.RETRY
import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class PushRegistrationTest {
    @Test
    fun separatesWireCredentialsAndReusesActiveRegistrationAfterRestart() = runBlocking {
        Fixture().use { f ->
            var registration = f.registration()
            assertTrue(registration.register(f.first, TOKEN, RELAY))
            val (probe, relay, server) = f.calls
            assertEquals("GET", probe.method)
            assertEquals("/proxy/api/experimental/push", probe.path)
            assertEquals("POST", relay.method)
            assertEquals("/v2/register", relay.path)
            assertNull(relay.auth)
            assertEquals(setOf("token", "environment", "ref"), relay.body!!.keys)
            assertEquals(TOKEN, relay.body.pushString("token"))
            assertEquals("fcm", relay.body.pushString("environment"))
            val ref = requireNotNull(relay.body.pushString("ref"))
            assertEquals("PUT", server.method)
            assertEquals("/proxy/api/experimental/push/device/$ref", server.path)
            val auth = "Basic " + Base64.getEncoder().encodeToString("fixture:server-secret".toByteArray())
            assertEquals(auth, probe.auth)
            assertEquals(auth, server.auth)
            assertEquals(setOf("callbackURL", "expiresAt", "publicKey", "platform", "name", "settings"), server.body!!.keys)
            assertEquals(JsonPrimitive(f.expiry), server.body["expiresAt"])
            assertEquals(JsonPrimitive("android"), server.body["platform"])
            assertEquals(Json.parseToJsonElement("""{"default":"all"}"""), server.body["settings"])
            assertFalse(server.body.toString().contains(TOKEN))
            assertFalse(f.store.encoded.orEmpty().contains(TOKEN))
            assertFalse(f.store.encoded.orEmpty().contains("server-secret"))

            registration = f.registration()
            registration.awaitCachedRegistrations()
            assertTrue(registration.registered(f.first))
            assertEquals(f.first to PAYLOAD, registration.decrypt(f.wireMessage(f.first)))
            registration.observeToken(TOKEN) // An unchanged first callback must not destroy the restored cache.
            assertTrue(registration.registered(f.first))
            assertTrue(registration.register(f.first, TOKEN, RELAY))
            assertEquals(listOf("GET", "POST", "PUT", "GET"), f.calls.map { it.method })
        }
    }

    @Test
    fun tokenRotationSuppressesEveryOldProfileAndOldBoxesBeforeReenrollment() = runBlocking {
        Fixture().use { f ->
            val registration = f.registration()
            assertTrue(registration.register(f.first, TOKEN, RELAY))
            assertTrue(registration.register(f.second, TOKEN, RELAY))
            assertNotEquals(f.device(f.first).ref, f.device(f.second).ref)
            val old = f.wireMessage(f.first)
            val other = f.wireMessage(f.second)
            val previousDevice = f.device(f.first)
            registration.observeToken(ROTATED_TOKEN)
            assertFalse(registration.registered(f.first))
            assertFalse(registration.registered(f.second))
            assertNull(registration.decrypt(old))
            val count = f.calls.size
            assertFalse(registration.register(f.first, TOKEN, RELAY)) // An older queued token read loses to the callback.
            assertEquals(count, f.calls.size)
            val restarted = f.registration()
            restarted.awaitCachedRegistrations()
            assertFalse(restarted.registered(f.first))
            assertNull(restarted.decrypt(other))
            assertTrue(registration.register(f.first, ROTATED_TOKEN, RELAY))
            assertEquals(previousDevice.ref, f.device(f.first).ref)
            assertNotEquals(previousDevice.phoneKey, f.device(f.first).phoneKey)
            assertNull(registration.decrypt(old))
            assertNotNull(registration.decrypt(f.wireMessage(f.first)))
            registration.invalidateToken()
            val invalidated = f.registration()
            invalidated.awaitCachedRegistrations()
            assertFalse(invalidated.registered(f.first))
            assertNull(invalidated.decrypt(f.wireMessage(f.first)))
        }
    }

    @Test
    fun invalidateDuringAnInFlightPutCannotPublishAnObsoleteRegistration() = runBlocking {
        Fixture().use { f ->
            val registration = f.registration()
            val putEntered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            f.beforePut = {
                putEntered.complete(Unit)
                runBlocking { withTimeout(3_000) { release.await() } }
            }
            val registering = async { registration.registerForRefresh(f.first, TOKEN, RELAY) }
            try {
                withTimeout(3_000) { putEntered.await() }
                registration.invalidateToken()
            } finally {
                release.complete(Unit)
            }
            assertEquals(INACTIVE, registering.await())
            assertFalse(registration.registered(f.first))
            assertNull(registration.decrypt(f.wireMessage(f.first)))
        }
    }

    @Test
    fun recognizesGlobalAndDevicePauseWithoutChangingServerSettings() = runBlocking {
        Fixture().use { f ->
            val registration = f.registration()
            f.globalPause = true
            assertEquals(INACTIVE, registration.registerForRefresh(f.first, TOKEN, RELAY))
            assertEquals(listOf("GET"), f.calls.map { it.method })
            f.globalPause = false
            assertTrue(registration.register(f.first, TOKEN, RELAY))
            val old = f.wireMessage(f.first)
            val clear = f.wireMessage(f.first, """{"v":1,"type":"clear","ids":["ses_x"]}""")
            f.device(f.first).paused = true
            assertEquals(INACTIVE, registration.registerForRefresh(f.first, TOKEN, RELAY))
            assertFalse(registration.registered(f.first))
            assertNull(registration.decrypt(old))
            assertNotNull(registration.decrypt(clear))
            val restarted = f.registration()
            restarted.awaitCachedRegistrations()
            assertFalse(restarted.registered(f.first))
            f.device(f.first).paused = false
            assertTrue(registration.register(f.first, TOKEN, RELAY))
            assertTrue(registration.registered(f.first))
            assertEquals(1, f.calls.count { it.method == "PUT" })
        }
    }

    @Test
    fun revisionAndRemovalAreCheckedAndFailedDeleteStillRevokesLocally() = runBlocking {
        Fixture().use { f ->
            val registration = f.registration()
            assertTrue(registration.register(f.first, TOKEN, RELAY))
            val old = f.wireMessage(f.first)
            val oldRef = f.device(f.first).ref
            val edit = f.first.copy(password = "new-password", localConnectionRevision = "new-revision")
            f.profiles.value = listOf(edit, f.second)
            assertNull(registration.decrypt(old))
            assertFalse(registration.registered(f.first))
            assertFalse(registration.register(f.first, TOKEN, RELAY))
            assertTrue(registration.register(edit, TOKEN, RELAY))
            val replacement = f.store.load().devices.getValue(edit.id)
            assertNotEquals(oldRef, replacement.ref)
            f.deleteStatus = 503
            val new = f.wireMessage(edit)
            registration.unregister(edit)
            assertEquals("DELETE", f.calls.last().method)
            assertTrue(f.calls.last().path.endsWith(replacement.ref))
            assertFalse(registration.registered(edit))
            assertNull(registration.decrypt(new))
            f.profiles.value = emptyList()
            assertFalse(registration.register(edit, TOKEN, RELAY))
            assertNull(f.store.load().devices[edit.id])
        }
    }

    @Test
    fun expiredAndDisappearedDevicesDoNotKeepReadyCache() = runBlocking {
        Fixture().use { f ->
            val registration = f.registration()
            assertTrue(registration.register(f.first, TOKEN, RELAY))
            val old = f.wireMessage(f.first)
            f.devices.clear() // The upstream server removes a device when its relay returns 404/410.
            assertTrue(registration.register(f.first, TOKEN, RELAY))
            assertEquals(2, f.calls.count { it.method == "POST" })
            f.time = f.expiry
            assertFalse(registration.registered(f.first))
            assertNull(registration.decrypt(old))
            assertFalse(registration.register(f.first, TOKEN, RELAY)) // Relay's fixture continues to return the old expiry.
        }
    }

    @Test
    fun unsupportedServerOrForeignRelayCallbackNeverAttemptsPut() = runBlocking {
        Fixture().use { f ->
            val registration = f.registration()
            f.offerStatus = 404
            assertEquals(INACTIVE, registration.registerForRefresh(f.first, TOKEN, RELAY))
            assertEquals(listOf("GET"), f.calls.map { it.method })
            f.offerStatus = 200
            f.returnedCallback = "https://other.example/v2/notify/sealed"
            assertEquals(INACTIVE, registration.registerForRefresh(f.first, TOKEN, RELAY))
            assertEquals(listOf("GET", "GET", "POST"), f.calls.map { it.method })
            assertFalse(registration.registered(f.first))
        }
    }

    @Test
    fun coldTokenRotationRetriesRelayThrottleAndOutageWithoutRevivingOldDelivery() = runBlocking {
        Fixture().use { f ->
            val initial = f.registration()
            assertTrue(initial.register(f.first, TOKEN, RELAY))
            val old = f.wireMessage(f.first)
            val cold = f.registration()
            cold.observeToken(ROTATED_TOKEN)
            f.calls.clear()
            for (status in listOf(429, 503)) {
                f.mintStatus = status
                assertEquals(RETRY, cold.registerForRefresh(f.first, ROTATED_TOKEN, RELAY))
                assertFalse(cold.registered(f.first))
                assertNull(cold.decrypt(old))
            }
            assertEquals(listOf("GET", "POST", "GET", "POST"), f.calls.map { it.method })
            f.mintStatus = 200
            assertEquals(ACTIVE, cold.registerForRefresh(f.first, ROTATED_TOKEN, RELAY))
            assertTrue(cold.registered(f.first))
            assertNull(cold.decrypt(old))
        }
    }

    @Test
    fun interruptedOrRateLimitedProbeRetriesButInvalidProfileDoesNotCallNetwork() = runBlocking {
        Fixture().use { f ->
            val registration = f.registration()
            f.timedOutMethod = "GET"
            assertEquals(RETRY, registration.registerForRefresh(f.first, TOKEN, RELAY))
            f.timedOutMethod = null
            for (status in listOf(408, 429, 502)) {
                f.offerStatus = status
                assertEquals(RETRY, registration.registerForRefresh(f.first, TOKEN, RELAY))
            }
            assertEquals(List(4) { "GET" }, f.calls.map { it.method })
            f.calls.clear()
            val stale = f.first.copy(localConnectionRevision = "old-revision")
            assertEquals(INACTIVE, registration.registerForRefresh(stale, TOKEN, RELAY))
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test
    fun retryablePutReusesPendingIdentityWithoutClaimingActive() = runBlocking {
        Fixture().use { f ->
            val registration = f.registration()
            for (status in listOf(429, 503)) {
                f.putStatus = status
                assertEquals(RETRY, registration.registerForRefresh(f.first, TOKEN, RELAY))
                assertFalse(registration.registered(f.first))
            }
            f.putStatus = 200
            assertEquals(ACTIVE, registration.registerForRefresh(f.first, TOKEN, RELAY))
            assertEquals(1, f.calls.count { it.method == "POST" })
            val writes = f.calls.filter { it.method == "PUT" }
            assertEquals(3, writes.size)
            assertEquals(1, writes.map { it.path }.distinct().size)
            assertEquals(1, writes.map { it.body?.get("publicKey") }.distinct().size)
        }
    }

    private class Fixture : Closeable {
        val first = ServerConfig("first", "https://first.example/proxy", "fixture", "server-secret",
            localConnectionRevision = "rev-1")
        val second = ServerConfig("second", "https://second.example", localConnectionRevision = "rev-2")
        val profiles = MutableStateFlow(listOf(first, second))
        val store = MemoryStore()
        val calls = CopyOnWriteArrayList<Recorded>()
        val devices = ConcurrentHashMap<String, Device>()
        val expiry = Instant.parse("2027-01-30T00:00:00Z").toEpochMilli()
        @Volatile var time = Instant.parse("2027-01-01T00:00:00Z").toEpochMilli()
        @Volatile var globalPause = false
        @Volatile var deleteStatus = 204
        @Volatile var offerStatus = 200
        @Volatile var mintStatus = 200
        @Volatile var putStatus = 200
        @Volatile var timedOutMethod: String? = null
        @Volatile var returnedCallback = "$RELAY/v2/notify/sealed"
        @Volatile var beforePut = {}
        private val client = OkHttpClient.Builder().addInterceptor(::respond).build()
        private var scopes = mutableListOf<CoroutineScope>()

        fun registration(): PushRegistration {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { scopes += it }
            return PushRegistration(store, PushTransport(client, "Fixture Phone"),
                { id -> profiles.value.singleOrNull { it.id == id } }, profiles, scope, Dispatchers.Unconfined, { time })
        }

        fun device(server: ServerConfig): Device = devices.getValue(store.load().devices.getValue(server.id).ref)

        fun wireMessage(server: ServerConfig, text: String = PAYLOAD.toString()): Map<String, String> {
            val device = device(server)
            val shared = PushCrypto.agree(device.serverKey.privateKey, device.phoneKey, device.ref)
            val key = SecretKeySpec(PushCrypto.decodeBase64(shared), "AES")
            val nonce = ByteArray(12) { it.toByte() }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
            cipher.updateAAD("OpenCode mobile notifications v2:${device.ref}".toByteArray())
            return envelope(device.ref, PushCrypto.encodeBase64(nonce + cipher.doFinal(text.toByteArray())))
        }

        private fun respond(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val body = request.body?.let {
                val buffer = Buffer()
                it.writeTo(buffer)
                // OkHttp's delete() supplies a non-null, zero-byte request body.
                if (buffer.exhausted()) null else Json.parseToJsonElement(buffer.readUtf8()) as JsonObject
            }
            calls += Recorded(request.method, request.url.encodedPath, request.header("Authorization"), body)
            if (request.method == timedOutMethod) throw SocketTimeoutException("fixture timeout")
            val ref = request.url.pathSegments.last()
            return when (request.method) {
                "GET" -> {
                    val entries = devices.values.filter { it.host == request.url.host }.joinToString(",") {
                        """{"id":"${it.ref}","paused":${it.paused}}"""
                    }
                    response(request, offerStatus, """{"data":{"settings":{"paused":$globalPause},"devices":[$entries]}}""")
                }
                "POST" -> response(request, mintStatus,
                    """{"callbackURL":"$returnedCallback","expiresAt":"${Instant.ofEpochMilli(expiry)}"}""")
                "PUT" -> {
                    beforePut()
                    if (putStatus != 200) return response(request, putStatus)
                    val phoneKey = requireNotNull(body?.pushString("publicKey"))
                    val device = devices.compute(ref) { _, prior ->
                        prior?.takeIf { it.phoneKey == phoneKey } ?: Device(
                            ref, request.url.host, phoneKey, PushCrypto.generate(), prior?.paused == true,
                        )
                    }!!
                    response(request, 200, """{"data":{"publicKey":"${device.serverKey.publicKey}"}}""")
                }
                else -> {
                    if (deleteStatus == 204) devices.remove(ref)
                    response(request, deleteStatus)
                }
            }
        }

        private fun response(request: Request, status: Int, json: String = "") = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .body(json.toResponseBody()).build()

        override fun close() {
            scopes.forEach { it.cancel() }
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    private class MemoryStore : PushStore {
        @Volatile var encoded: String? = null
        override fun load() = encoded?.let { Json.decodeFromString<PushState>(it) } ?: PushState()
        override fun save(state: PushState) { encoded = Json.encodeToString(state) }
        override fun clear() { encoded = null }
    }

    private class Recorded(val method: String, val path: String, val auth: String?, val body: JsonObject?)
    private class Device(
        val ref: String,
        val host: String,
        val phoneKey: String,
        val serverKey: PushCrypto.DeviceKeys,
        @Volatile var paused: Boolean,
    )

    private companion object {
        const val RELAY = "https://relay.example"
        val TOKEN = "fcm:test_" + "X".repeat(145)
        val ROTATED_TOKEN = "fcm:test_" + "Y".repeat(145)
        val PAYLOAD = Json.parseToJsonElement("""{"v":1,"type":"turn","sessionID":"ses_x","body":"Ready ✓"}""") as JsonObject
    }
}
