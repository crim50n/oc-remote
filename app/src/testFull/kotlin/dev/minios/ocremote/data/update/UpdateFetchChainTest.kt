package dev.minios.ocremote.data.update

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

/** Exercises the production Ktor fetch chain, with in-process HTTP responses and no sockets/APK reads. */
class UpdateFetchChainTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `rich failure and raw discovery recover the published APK digest from the exact tag`() = runBlocking {
        withFixture { fixture ->
            val release = requireNotNull(fixture.repository.fetchUpdate())
            assertTrue(UpdatePolicy.isInstallable(release))
            assertEquals("1.15.0", release.versionName)
            assertEquals(32, release.versionCode)
            assertEquals(APK_URL, release.apkUrl)
            assertEquals(SHA256, release.sha256)
            assertNull("GitHub assets do not supply an Android package name", release.packageName)
            assertEquals("Release notes", release.releaseNotes)
            assertEquals(listOf(RICH_URL, RAW_URL, TAG_URL), fixture.engine.requests)
        }
    }

    @Test
    fun `valid rich manifest needs no recovery requests`() = runBlocking {
        withFixture(respond = { request ->
            assertEquals(RICH_URL, request.url.toString())
            Response(richManifest())
        }) { fixture ->
            val release = requireNotNull(fixture.repository.fetchUpdate())
            assertTrue(UpdatePolicy.isInstallable(release))
            assertEquals("dev.minios.ocremote", release.packageName)
            assertEquals(listOf(RICH_URL), fixture.engine.requests)
        }
    }

    @Test
    fun `published 2 0 0 universal feed still works for the new client`() = runBlocking {
        withFixture(supportedAbis = listOf("x86_64", "x86"), respond = { request ->
            assertEquals(RICH_URL, request.url.toString())
            Response(richManifest(version = "2.0.0", code = 33))
        }) { fixture ->
            val release = requireNotNull(fixture.repository.fetchUpdate())
            assertTrue(UpdatePolicy.isInstallable(release))
            assertNull(release.apkAbi)
            assertEquals("2.0.0", release.versionName)
            assertEquals(listOf(RICH_URL), fixture.engine.requests)
        }
    }

    @Test
    fun `future manifest selects x86 by device order without any other requests`() = runBlocking {
        withFixture(supportedAbis = listOf("x86_64", "x86", "arm64-v8a"), respond = { request ->
            assertEquals(RICH_URL, request.url.toString())
            Response(abiManifest())
        }) { fixture ->
            val release = requireNotNull(fixture.repository.fetchUpdate())
            assertTrue(UpdatePolicy.isInstallable(release))
            assertEquals("x86_64", release.apkAbi)
            assertEquals(abiApkUrl("x86_64"), release.apkUrl)
            assertEquals("b".repeat(64), release.sha256)
            assertEquals(listOf(RICH_URL), fixture.engine.requests)
        }
    }

    @Test
    fun `unsupported device gets discovery rather than a legacy alias or another ABI`() = runBlocking {
        val version = "99.0.0"
        val tagUrl = TAG_URL.replace("1.15.0", version)
        val manifestUrl = TAG_MANIFEST_URL.replace("1.15.0", version)
        withFixture(supportedAbis = listOf("riscv64"), respond = { request ->
            when (request.url.toString()) {
                RICH_URL, manifestUrl -> Response(abiManifest())
                tagUrl -> Response(releaseJson(version = version, assets = listOf(
                    apkAsset(name = "oc-remote-$version-arm64-v8a.apk", url = abiApkUrl("arm64-v8a")),
                    apkAsset(name = "oc-remote-$version.apk", url = APK_URL.replace("1.15.0", version)),
                    manifestAsset(url = manifestUrl),
                ).joinToString(",")))
                else -> throw AssertionError("Unexpected request: ${request.url}")
            }
        }) { fixture ->
            val release = requireNotNull(fixture.repository.fetchUpdate())
            assertFalse(UpdatePolicy.isInstallable(release))
            assertEquals(version, release.versionName)
            assertEquals(Int.MAX_VALUE, release.versionCode)
            assertNull(release.apkUrl)
            assertNull(release.sha256)
            assertEquals("Release notes", release.releaseNotes)
            assertEquals(listOf(RICH_URL, tagUrl, manifestUrl), fixture.engine.requests)
        }
    }

    @Test
    fun `invalid asset digest name URL state or size leaves discovery safe`() = runBlocking {
        val invalidAssets = listOf(
            apkAsset(digest = "null"),
            apkAsset(digest = "\"\""),
            apkAsset(digest = "\"sha512:$SHA256\""),
            apkAsset(digest = "\"sha256:${"a".repeat(63)}\""),
            apkAsset(digest = "\"sha256:${"g".repeat(64)}\""),
            apkAsset(digest = "\"sha256:$SHA256 extra\""),
            apkAsset(name = "app-release.apk"),
            apkAsset(name = "oc-remote-1.14.0.apk"),
            apkAsset(url = "https://evil.example/oc-remote-1.15.0.apk"),
            apkAsset(url = APK_URL.replace("crim50n", "another-owner")),
            apkAsset(url = APK_URL.replace("v1.15.0/", "v1.16.0/")),
            apkAsset(url = "$APK_URL?download=1"),
            apkAsset(state = "new"),
            apkAsset(size = "null"),
            apkAsset(size = "0"),
            apkAsset(size = "${UpdatePolicy.MAX_APK_BYTES + 1}"),
            "", // No assets.
            "${apkAsset()},${apkAsset()}", // Ambiguous APK name.
        )
        for (assets in invalidAssets) {
            withFixture(releaseBody = releaseJson(assets = assets)) { fixture ->
                val release = requireNotNull(fixture.repository.fetchUpdate())
                assertFalse("Must not install asset: $assets", UpdatePolicy.isInstallable(release))
                assertEquals(32, release.versionCode)
                assertNull(release.apkUrl)
                assertNull(release.sha256)
                assertEquals(listOf(RICH_URL, RAW_URL, TAG_URL), fixture.engine.requests)
            }
        }
    }

    @Test
    fun `mismatched draft or prerelease GitHub response cannot enrich raw discovery`() = runBlocking {
        val invalidReleases = listOf(
            releaseJson(version = "1.16.0"),
            releaseJson(tag = "v1.16.0"),
            releaseJson(url = RELEASE_URL.replace("crim50n", "another-owner")),
            releaseJson(draft = true),
            releaseJson(prerelease = true),
            "not JSON",
        )
        for (body in invalidReleases) {
            withFixture(releaseBody = body) { fixture ->
                val release = requireNotNull(fixture.repository.fetchUpdate())
                assertEquals(discovery(), release)
                assertFalse(UpdatePolicy.isInstallable(release))
                assertEquals(listOf(RICH_URL, RAW_URL, TAG_URL), fixture.engine.requests)
            }
        }
    }

    @Test
    fun `missing digest can recover complete metadata from validated tagged manifest asset`() = runBlocking {
        withFixture(
            releaseBody = releaseJson(assets = "${apkAsset(digest = "null")},${manifestAsset()}"),
            manifestBody = richManifest(),
        ) { fixture ->
            val release = requireNotNull(fixture.repository.fetchUpdate())
            assertTrue(UpdatePolicy.isInstallable(release))
            assertEquals(32, release.versionCode)
            assertEquals("dev.minios.ocremote", release.packageName)
            assertEquals(SHA256, release.sha256)
            assertEquals(listOf(RICH_URL, RAW_URL, TAG_URL, TAG_MANIFEST_URL), fixture.engine.requests)
        }
    }

    @Test
    fun `recovery manifest must agree with discovered version code and package`() = runBlocking {
        val invalidManifests = listOf(
            richManifest(version = "1.16.0"),
            richManifest(code = 33),
            richManifest(packageName = "another.package"),
            richManifest().replace(SHA256, "bad-checksum"),
            "not JSON",
        )
        for (body in invalidManifests) {
            withFixture(releaseBody = releaseJson(assets = manifestAsset()), manifestBody = body) { fixture ->
                val release = requireNotNull(fixture.repository.fetchUpdate())
                assertEquals(discovery(), release)
                assertFalse(UpdatePolicy.isInstallable(release))
                assertEquals(listOf(RICH_URL, RAW_URL, TAG_URL, TAG_MANIFEST_URL), fixture.engine.requests)
            }
        }
    }

    @Test
    fun `manifest asset with untrusted URL or name is never requested`() = runBlocking {
        for (asset in listOf(
            manifestAsset(url = "https://evil.example/update.json"),
            manifestAsset(url = TAG_MANIFEST_URL.replace("v1.15.0", "v1.16.0")),
            manifestAsset(name = "other.json"),
            manifestAsset(size = "8193"),
        )) {
            withFixture(releaseBody = releaseJson(assets = asset)) { fixture ->
                assertFalse(UpdatePolicy.isInstallable(requireNotNull(fixture.repository.fetchUpdate())))
                assertEquals(listOf(RICH_URL, RAW_URL, TAG_URL), fixture.engine.requests)
            }
        }
    }

    @Test
    fun `GitHub discovery with digest alone cannot invent version code or package`() = runBlocking {
        withFixture(respond = { request ->
            when (request.url.toString()) {
                RICH_URL, RAW_URL -> Response(status = 503)
                LATEST_URL, TAG_URL -> Response(releaseJson())
                else -> throw AssertionError("Unexpected request: ${request.url}")
            }
        }) { fixture ->
            val release = requireNotNull(fixture.repository.fetchUpdate())
            assertFalse(UpdatePolicy.isInstallable(release))
            assertNull(release.versionCode)
            assertNull(release.packageName)
            assertNull(release.apkUrl)
            assertEquals(listOf(RICH_URL, RAW_URL, LATEST_URL, TAG_URL), fixture.engine.requests)
        }
    }

    @Test
    fun `same-version cached manifest code can be retained during GitHub-only recovery`() = runBlocking {
        withFixture(respond = { request ->
            when (request.url.toString()) {
                RICH_URL, RAW_URL -> Response(status = 503)
                LATEST_URL, TAG_URL -> Response(releaseJson())
                else -> throw AssertionError("Unexpected request: ${request.url}")
            }
        }) { fixture ->
            val release = requireNotNull(fixture.repository.fetchUpdate(discovery()))
            assertTrue(UpdatePolicy.isInstallable(release))
            assertEquals(32, release.versionCode)
            assertNull(release.packageName)
            assertEquals(SHA256, release.sha256)
            assertEquals(listOf(RICH_URL, RAW_URL, LATEST_URL, TAG_URL), fixture.engine.requests)
        }
    }

    @Test
    fun `GitHub-only discovery can obtain a code only from a matching rich manifest`() = runBlocking {
        withFixture(respond = { request ->
            when (request.url.toString()) {
                RICH_URL, RAW_URL -> Response(status = 503)
                LATEST_URL, TAG_URL -> Response(releaseJson(assets = "${apkAsset()},${manifestAsset()}"))
                TAG_MANIFEST_URL -> Response(richManifest())
                else -> throw AssertionError("Unexpected request: ${request.url}")
            }
        }) { fixture ->
            val release = requireNotNull(fixture.repository.fetchUpdate())
            assertTrue(UpdatePolicy.isInstallable(release))
            assertEquals(32, release.versionCode)
            assertEquals("dev.minios.ocremote", release.packageName)
            assertEquals(listOf(RICH_URL, RAW_URL, LATEST_URL, TAG_URL, TAG_MANIFEST_URL), fixture.engine.requests)
        }
    }

    @Test
    fun `API failure leaves successful raw discovery available`() = runBlocking {
        withFixture(respond = { request ->
            when (request.url.toString()) {
                RICH_URL, TAG_URL -> Response(status = 503)
                RAW_URL -> Response(rawManifest())
                else -> throw AssertionError("Unexpected request: ${request.url}")
            }
        }) { fixture ->
            assertEquals(discovery(), fixture.repository.fetchUpdate())
            assertEquals(listOf(RICH_URL, RAW_URL, TAG_URL), fixture.engine.requests)
        }
    }

    @Test
    fun `failed enrichment publishes a safe discovery-only offer`() = runBlocking {
        withFixture(respond = { request ->
            when (request.url.toString()) {
                RICH_URL -> Response(status = 503)
                RAW_URL -> Response(rawManifest("99.0.0", Int.MAX_VALUE))
                TAG_URL.replace("1.15.0", "99.0.0") -> Response(status = 503)
                else -> throw AssertionError("Unexpected request: ${request.url}")
            }
        }) { fixture ->
            fixture.repository.check(manual = true)
            val release = (fixture.repository.state.value as UpdateState.Available).release
            assertEquals("99.0.0", release.versionName)
            assertEquals(Int.MAX_VALUE, release.versionCode)
            assertFalse(UpdatePolicy.isInstallable(release))
            assertTrue(UpdatePolicy.isInstallableOrDiscoveryOnly(release))
            assertNull(release.apkUrl)
            assertNull(release.sha256)
            assertEquals(release, json.decodeFromString<AvailableUpdate>(fixture.store.data.value[CACHE_KEY]!!))
        }
    }

    @Test
    fun `same-version cached installable metadata survives raw-only refresh failure`() = runBlocking {
        withFixture { fixture ->
            val cached = requireNotNull(UpdatePolicy.manifestToRelease(json.decodeFromString<UpdateManifestDto>(richManifest())))
            assertEquals(cached, fixture.repository.fetchUpdate(cached))
            assertEquals(listOf(RICH_URL, RAW_URL), fixture.engine.requests)
        }
    }

    @Test
    fun `older raw response cannot downgrade newer cached update in repository state or storage`() = runBlocking {
        withFixture(supportedAbis = listOf("arm64-v8a")) { fixture ->
            // Deliberately above this checkout's BuildConfig, to exercise Available publication.
            val cached = requireNotNull(UpdatePolicy.manifestToRelease(json.decodeFromString<UpdateManifestDto>(
                abiManifest(),
            ), listOf("arm64-v8a")))
            fixture.store.edit { it[CACHE_KEY] = json.encodeToString(AvailableUpdate.serializer(), cached) }
            fixture.repository.restore()
            fixture.repository.check(manual = true)
            assertEquals(cached, (fixture.repository.state.value as UpdateState.Available).release)
            assertEquals(cached, json.decodeFromString<AvailableUpdate>(fixture.store.data.value[CACHE_KEY]!!))
            assertEquals(listOf(RICH_URL, RAW_URL), fixture.engine.requests)
        }
    }

    @Test
    fun `newer cached discovery is enriched by its own tag without inheriting an older raw code`() = runBlocking {
        val version = "99.0.0"
        val tagUrl = TAG_URL.replace("1.15.0", version)
        val cached = AvailableUpdate(version, releaseUrl = RELEASE_URL.replace("1.15.0", version))
        withFixture(respond = { request ->
            if (request.url.toString() == tagUrl) Response(releaseJson(version = version,
                assets = apkAsset(name = "oc-remote-$version.apk", url = APK_URL.replace("1.15.0", version))))
            else defaultResponse(request)
        }) { fixture ->
            val release = requireNotNull(fixture.repository.fetchUpdate(cached))
            assertEquals(version, release.versionName)
            assertNull(release.versionCode)
            assertNull(release.apkUrl)
            assertFalse(UpdatePolicy.isInstallable(release))
            assertEquals(listOf(RICH_URL, RAW_URL, tagUrl), fixture.engine.requests)
        }
    }

    @Test
    fun `recovered asset remains installable through state publication and cache restore`() = runBlocking {
        val version = "99.0.0"
        val tagUrl = TAG_URL.replace("1.15.0", version)
        withFixture(supportedAbis = listOf("x86", "arm64-v8a"), respond = { request ->
            when (request.url.toString()) {
                RICH_URL -> Response(status = 503)
                RAW_URL -> Response(rawManifest(version, Int.MAX_VALUE))
                tagUrl -> Response(releaseJson(version = version, assets = listOf(
                    apkAsset(name = "oc-remote-$version-arm64-v8a.apk", url = abiApkUrl("arm64-v8a")),
                    apkAsset(name = "oc-remote-$version-x86.apk", url = abiApkUrl("x86")),
                ).joinToString(",")))
                else -> throw AssertionError("Unexpected request: ${request.url}")
            }
        }) { fixture ->
            fixture.repository.check(manual = true)
            val release = (fixture.repository.state.value as UpdateState.Available).release
            assertTrue(UpdatePolicy.isInstallable(release))
            assertNull(release.packageName)
            assertEquals("x86", release.apkAbi)
            assertEquals(abiApkUrl("x86"), release.apkUrl)
            assertEquals(Int.MAX_VALUE, release.versionCode)
            assertEquals(SHA256, release.sha256)
            assertTrue(requireNotNull(fixture.store.data.value[LAST_ATTEMPT_KEY]) > 0L)
            assertEquals(release, json.decodeFromString<AvailableUpdate>(fixture.store.data.value[CACHE_KEY]!!))
            fixture.repository.restore()
            assertEquals(release, (fixture.repository.state.value as UpdateState.Available).release)
            assertEquals(listOf(RICH_URL, RAW_URL, tagUrl), fixture.engine.requests)
        }
    }

    @Test
    fun `cached APK for another ABI is not restored or downloaded`() = runBlocking {
        val arm = requireNotNull(UpdatePolicy.manifestToRelease(
            json.decodeFromString<UpdateManifestDto>(abiManifest()), listOf("arm64-v8a"),
        ))
        withFixture(supportedAbis = listOf("x86_64")) { fixture ->
            fixture.store.edit { it[CACHE_KEY] = json.encodeToString(AvailableUpdate.serializer(), arm) }
            fixture.repository.restore()
            val release = (fixture.repository.state.value as UpdateState.Available).release
            assertEquals(arm.versionName, release.versionName)
            assertNull(release.apkAbi)
            assertNull(release.apkUrl)
            fixture.repository.prepareInstall(arm)
            assertTrue(fixture.repository.state.value is UpdateState.Error)
            assertTrue(fixture.engine.requests.isEmpty())
        }
    }

    @Test
    fun `new discovery never inherits cached checksum or code from a different version`() = runBlocking {
        withFixture { fixture ->
            val cached = AvailableUpdate("1.14.0", 31, RELEASE_URL.replace("1.15.0", "1.14.0"),
                "dev.minios.ocremote", APK_URL.replace("1.15.0", "1.14.0"), "a".repeat(64))
            val release = requireNotNull(fixture.repository.fetchUpdate(cached))
            assertEquals("1.15.0", release.versionName)
            assertEquals(32, release.versionCode)
            assertEquals(SHA256, release.sha256)
            assertNull(release.packageName)
            assertEquals(listOf(RICH_URL, RAW_URL, TAG_URL), fixture.engine.requests)
        }
    }

    @Test
    fun `same-version conflicting manifest code does not reuse cached metadata`() = runBlocking {
        withFixture(releaseBody = releaseJson(assets = "")) { fixture ->
            val cached = AvailableUpdate("1.15.0", 31, RELEASE_URL, "dev.minios.ocremote", APK_URL, "a".repeat(64))
            val release = requireNotNull(fixture.repository.fetchUpdate(cached))
            assertEquals(32, release.versionCode)
            assertNull(release.sha256)
            assertFalse(UpdatePolicy.isInstallable(release))
        }
    }

    @Test
    fun `cancellation at every fetch stage propagates without trying another source`() = runBlocking {
        val chain = listOf(RICH_URL, RAW_URL, TAG_URL, TAG_MANIFEST_URL)
        for (cancelUrl in chain) {
            withFixture(respond = { request ->
                if (request.url.toString() == cancelUrl) throw CancellationException("fixture cancellation")
                defaultResponse(request, releaseJson(assets = manifestAsset()), richManifest())
            }) { fixture ->
                try {
                    fixture.repository.fetchUpdate()
                    fail("Cancellation must propagate")
                } catch (expected: CancellationException) {
                    assertEquals(chain.take(chain.indexOf(cancelUrl) + 1), fixture.engine.requests)
                }
            }
        }
        withFixture(respond = { request ->
            when (request.url.toString()) {
                RICH_URL, RAW_URL -> Response(status = 503)
                LATEST_URL -> throw CancellationException("fixture cancellation")
                else -> throw AssertionError("Unexpected request: ${request.url}")
            }
        }) { fixture ->
            try {
                fixture.repository.fetchUpdate()
                fail("Cancellation must propagate")
            } catch (expected: CancellationException) {
                assertEquals(listOf(RICH_URL, RAW_URL, LATEST_URL), fixture.engine.requests)
            }
        }
    }

    @Test
    fun `cancelling recovery body restores state and does not consume check interval or cache`() = runBlocking {
        coroutineScope {
            val body = ByteChannel(autoFlush = true)
            body.writeFully(byteArrayOf('{'.code.toByte()))
            val cached = AvailableUpdate("99.0.0", Int.MAX_VALUE,
                RELEASE_URL.replace("1.15.0", "99.0.0"))
            val cachedTagUrl = TAG_URL.replace("1.15.0", cached.versionName)
            withFixture(respond = { request ->
                if (request.url.toString() == cachedTagUrl) {
                    Response(channel = body)
                } else defaultResponse(request)
            }) { fixture ->
                val cachedJson = json.encodeToString(AvailableUpdate.serializer(), cached)
                fixture.store.edit {
                    it[LAST_ATTEMPT_KEY] = 123L
                    it[CACHE_KEY] = cachedJson
                }
                fixture.repository.restore()
                val previous = fixture.repository.state.value
                val pending = async { fixture.repository.check(manual = true) }
                withTimeout(5_000) {
                    // Wait for a real body read, rather than racing the engine's response hand-off.
                    while (body.availableForRead > 0) yield()
                    pending.cancelAndJoin()
                }
                assertSame(previous, fixture.repository.state.value)
                assertEquals(123L, fixture.store.data.value[LAST_ATTEMPT_KEY])
                assertEquals(cachedJson, fixture.store.data.value[CACHE_KEY])
                assertTrue(body.isClosedForRead)
                assertFalse(fixture.engine.responseJobs.last().isActive)
                assertEquals(listOf(RICH_URL, RAW_URL, cachedTagUrl), fixture.engine.requests)
            }
        }
    }

    @Test
    fun `oversized streaming metadata is rejected before EOF and leaves discovery safe`() = runBlocking {
        assertStreamingLimit(TAG_URL, 64 * 1024)
    }

    @Test
    fun `oversized streaming manifest is rejected before EOF and continues discovery`() = runBlocking {
        assertStreamingLimit(RICH_URL, 8 * 1024)
    }

    private suspend fun assertStreamingLimit(sourceUrl: String, limitBytes: Int) = coroutineScope {
        // Cover both Ktor's concrete-channel fast path and its generic stream-copy path.
        for (genericSource in listOf(false, true)) {
            val body = ByteChannel(autoFlush = true)
            val source = if (genericSource) object : ByteReadChannel by body {} else body
            withFixture(respond = { request ->
                when (request.url.toString()) {
                    sourceUrl -> Response(channel = source)
                    TAG_URL -> Response(status = 503)
                    else -> defaultResponse(request)
                }
            }) { fixture ->
                val writer = launch {
                    try {
                        repeat(limitBytes / 1024 + 16) { body.writeFully(ByteArray(1024) { 'x'.code.toByte() }) }
                        // Intentionally no EOF: size rejection and cleanup must not wait for it.
                    } catch (_: Exception) {
                        // Cancellation of the consumed response can terminate its producer.
                    }
                }
                val release = try {
                    withTimeout(5_000) {
                        fixture.repository.fetchUpdate().also { writer.join() }
                    }
                } finally {
                    writer.cancelAndJoin()
                }
                assertEquals(discovery(), release)
                assertTrue("The stream must be read through its byte limit", body.totalBytesRead > limitBytes)
                assertTrue(body.isClosedForRead)
                assertTrue(fixture.engine.responseJobs.all { !it.isActive })
                assertEquals(listOf(RICH_URL, RAW_URL, TAG_URL), fixture.engine.requests)
            }
        }
    }

    private data class Fixture(val repository: UpdateRepository, val store: MemoryStore, val engine: UpdateEngine)

    private suspend fun withFixture(
        releaseBody: String = releaseJson(),
        manifestBody: String = richManifest(),
        supportedAbis: List<String> = emptyList(),
        respond: suspend (HttpRequestData) -> Response = { defaultResponse(it, releaseBody, manifestBody) },
        block: suspend (Fixture) -> Unit,
    ) {
        val engine = UpdateEngine(respond)
        HttpClient(engine) { install(HttpTimeout) }.use { client ->
            val store = MemoryStore()
            val repository = UpdateRepository(ContextWrapper(null), client, json, store, supportedAbis)
            block(Fixture(repository, store, engine))
        }
    }

    private fun defaultResponse(
        request: HttpRequestData,
        releaseBody: String = releaseJson(),
        manifestBody: String = richManifest(),
    ): Response = when (request.url.toString()) {
        RICH_URL -> Response(status = 503)
        RAW_URL -> Response(rawManifest())
        TAG_URL -> Response(releaseBody)
        TAG_MANIFEST_URL -> Response(manifestBody)
        else -> throw AssertionError("Unexpected request (including any APK read): ${request.url}")
    }

    private fun discovery() = AvailableUpdate("1.15.0", 32, RELEASE_URL)

    private fun rawManifest(version: String = "1.15.0", code: Int = 32) = """
        {"versionName":"$version","versionCode":$code,
         "releaseUrl":"https://github.com/crim50n/oc-remote/releases/tag/v$version"}
    """.trimIndent()

    private fun richManifest(version: String = "1.15.0", code: Int = 32, packageName: String = "dev.minios.ocremote") = """
        {"versionName":"$version","versionCode":$code,
         "releaseUrl":"https://github.com/crim50n/oc-remote/releases/tag/v$version",
         "packageName":"$packageName",
         "apkUrl":"https://github.com/crim50n/oc-remote/releases/download/v$version/oc-remote-$version.apk",
         "sha256":"$SHA256"}
    """.trimIndent()

    private fun abiApkUrl(abi: String) =
        "https://github.com/crim50n/oc-remote/releases/download/v99.0.0/oc-remote-99.0.0-$abi.apk"

    private fun abiManifest() = """
        {"versionName":"99.0.0","versionCode":${Int.MAX_VALUE},
         "releaseUrl":"https://github.com/crim50n/oc-remote/releases/tag/v99.0.0",
         "apkByAbi":{
             "arm64-v8a":{"apkUrl":"${abiApkUrl("arm64-v8a")}","sha256":"$SHA256"},
             "x86_64":{"apkUrl":"${abiApkUrl("x86_64")}","sha256":"${"b".repeat(64)}"}
         }}
    """.trimIndent()

    private fun releaseJson(
        version: String = "1.15.0",
        tag: String = "v$version",
        url: String = "https://github.com/crim50n/oc-remote/releases/tag/v$version",
        assets: String = apkAsset(),
        draft: Boolean = false,
        prerelease: Boolean = false,
    ) = """
        {"id":123456,"tag_name":"$tag","html_url":"$url","draft":$draft,"prerelease":$prerelease,
         "body":"Release notes","published_at":"2026-11-01T12:00:00Z","assets":[$assets]}
    """.trimIndent()

    private fun apkAsset(
        name: String = "oc-remote-1.15.0.apk",
        url: String = APK_URL,
        digest: String = "\"sha256:$SHA256\"",
        state: String = "uploaded",
        size: String = "12345678",
    ) = """{"id":123,"name":"$name","browser_download_url":"$url","digest":$digest,"state":"$state","size":$size}"""

    private fun manifestAsset(name: String = "update.json", url: String = TAG_MANIFEST_URL, size: String = "450") =
        """{"name":"$name","browser_download_url":"$url","state":"uploaded","size":$size}"""

    private class MemoryStore : DataStore<Preferences> {
        private val mutex = Mutex()
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            mutex.withLock { transform(data.value).also { data.value = it } }
    }

    private data class Response(val text: String = "", val status: Int = 200, val channel: ByteReadChannel? = null)

    @OptIn(io.ktor.util.InternalAPI::class)
    private class UpdateEngine(private val respond: suspend (HttpRequestData) -> Response) : HttpClientEngineBase("update-fixture") {
        override val config = HttpClientEngineConfig()
        override val supportedCapabilities = setOf(HttpTimeout)
        val requests = mutableListOf<String>()
        val responseJobs = mutableListOf<Job>()

        override suspend fun execute(data: HttpRequestData): HttpResponseData {
            requests += data.url.toString()
            val response = respond(data)
            val context = callContext()
            responseJobs += requireNotNull(context[Job])
            return HttpResponseData(
                HttpStatusCode.fromValue(response.status), GMTDate(),
                headersOf(HttpHeaders.ContentType, "application/json"), HttpProtocolVersion.HTTP_1_1,
                response.channel ?: ByteReadChannel(response.text), context,
            )
        }
    }

    private companion object {
        const val RICH_URL = "https://github.com/crim50n/oc-remote/releases/latest/download/update.json"
        const val RAW_URL = "https://raw.githubusercontent.com/crim50n/oc-remote/master/update.json"
        const val LATEST_URL = "https://api.github.com/repos/crim50n/oc-remote/releases/latest"
        const val TAG_URL = "https://api.github.com/repos/crim50n/oc-remote/releases/tags/v1.15.0"
        const val RELEASE_URL = "https://github.com/crim50n/oc-remote/releases/tag/v1.15.0"
        const val APK_URL = "https://github.com/crim50n/oc-remote/releases/download/v1.15.0/oc-remote-1.15.0.apk"
        const val TAG_MANIFEST_URL = "https://github.com/crim50n/oc-remote/releases/download/v1.15.0/update.json"
        const val SHA256 = "4b824129773a5d298381f1d44d883e692b34ca75c5a3c9c9bda08984f9f1ffad"
        val CACHE_KEY = stringPreferencesKey("update_cached_release")
        val LAST_ATTEMPT_KEY = longPreferencesKey("update_last_attempt")
    }
}
