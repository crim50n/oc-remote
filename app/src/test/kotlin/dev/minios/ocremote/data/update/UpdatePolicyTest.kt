package dev.minios.ocremote.data.update

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatePolicyTest {
    @Test
    fun `manifest transforms only a valid repository release`() {
        val release = UpdatePolicy.manifestToRelease(
            UpdateManifestDto(
                versionName = "1.7.0",
                versionCode = 23,
                releaseUrl = "https://github.com/crim50n/oc-remote/releases/tag/v1.7.0",
            ),
        )

        assertEquals(AvailableUpdate("1.7.0", 23, "https://github.com/crim50n/oc-remote/releases/tag/v1.7.0"), release)
        assertNull(
            UpdatePolicy.manifestToRelease(
                UpdateManifestDto("1.7.0", 23, "https://github.com/crim50n/oc-remote/releases/tag/v1.6.9"),
            ),
        )
    }

    @Test
    fun `github fallback requires exact tag and release URL`() {
        assertEquals(
            AvailableUpdate("1.7.0", null, "https://github.com/crim50n/oc-remote/releases/tag/v1.7.0"),
            UpdatePolicy.githubToRelease(
                GitHubReleaseDto("v1.7.0", "https://github.com/crim50n/oc-remote/releases/tag/v1.7.0"),
            ),
        )
        assertNull(
            UpdatePolicy.githubToRelease(
                GitHubReleaseDto("v1.7.0", "https://github.com/other/repo/releases/tag/v1.7.0"),
            ),
        )
    }

    @Test
    fun `version code takes precedence and github falls back to semver`() {
        assertTrue(UpdatePolicy.isNewer(AvailableUpdate("1.0.0", 23, "https://github.com/crim50n/oc-remote/releases/tag/v1.0.0"), 22, "9.0.0"))
        assertFalse(UpdatePolicy.isNewer(AvailableUpdate("9.0.0", 22, "https://github.com/crim50n/oc-remote/releases/tag/v9.0.0"), 22, "1.0.0"))
        assertTrue(UpdatePolicy.isNewer(AvailableUpdate("1.7.0", null, "https://github.com/crim50n/oc-remote/releases/tag/v1.7.0"), 22, "1.6.9"))
    }

    @Test
    fun `manifest requires a positive version code`() {
        assertNull(
            UpdatePolicy.manifestToRelease(
                UpdateManifestDto("1.7.0", 0, "https://github.com/crim50n/oc-remote/releases/tag/v1.7.0"),
            ),
        )
    }

    @Test
    fun `rich manifest requires exact package URL and checksum`() {
        val release = UpdatePolicy.manifestToRelease(
            UpdateManifestDto(
                versionName = "1.7.0",
                versionCode = 23,
                releaseUrl = "https://github.com/crim50n/oc-remote/releases/tag/v1.7.0",
                packageName = "dev.minios.ocremote",
                apkUrl = "https://github.com/crim50n/oc-remote/releases/download/v1.7.0/oc-remote-1.7.0.apk",
                sha256 = "A".repeat(64),
            ),
        )

        assertEquals("a".repeat(64), release?.sha256)
        assertTrue(release?.let(UpdatePolicy::isInstallable) == true)
        assertNull(
            UpdatePolicy.manifestToRelease(
                UpdateManifestDto(
                    "1.7.0", 23,
                    "https://github.com/crim50n/oc-remote/releases/tag/v1.7.0",
                    "dev.minios.ocremote",
                    "https://github.com/crim50n/oc-remote/releases/download/v1.7.1/oc-remote-1.7.0.apk",
                    "a".repeat(64),
                ),
            ),
        )
    }

    @Test
    fun `manifest rejects partial or malformed rich metadata but accepts legacy`() {
        val legacy = UpdatePolicy.manifestToRelease(
            UpdateManifestDto("1.7.0", 23, "https://github.com/crim50n/oc-remote/releases/tag/v1.7.0"),
        )
        assertTrue(legacy != null)
        assertFalse(legacy?.let(UpdatePolicy::isInstallable) ?: true)
        assertNull(
            UpdatePolicy.manifestToRelease(
                UpdateManifestDto(
                    "1.7.0", 23, "https://github.com/crim50n/oc-remote/releases/tag/v1.7.0",
                    packageName = "dev.minios.ocremote",
                ),
            ),
        )
        assertNull(
            UpdatePolicy.manifestToRelease(
                UpdateManifestDto(
                    "1.7.0", 23, "https://github.com/crim50n/oc-remote/releases/tag/v1.7.0",
                    "dev.minios.ocremote",
                    "https://github.com/crim50n/oc-remote/releases/download/v1.7.0/oc-remote-1.7.0.apk",
                    "not-a-sha",
                ),
            ),
        )
    }

    @Test
    fun `asset-backed metadata still requires a manifest code and rejects a foreign package`() {
        val assetBacked = AvailableUpdate(
            "1.15.0", 32, "https://github.com/crim50n/oc-remote/releases/tag/v1.15.0",
            apkUrl = "https://github.com/crim50n/oc-remote/releases/download/v1.15.0/oc-remote-1.15.0.apk",
            sha256 = "a".repeat(64),
        )
        assertTrue(UpdatePolicy.isInstallable(assetBacked))
        assertFalse(UpdatePolicy.isInstallable(assetBacked.copy(versionCode = null)))
        assertFalse(UpdatePolicy.isInstallable(assetBacked.copy(versionCode = 0)))
        assertFalse(UpdatePolicy.isInstallable(assetBacked.copy(packageName = "foreign.package")))
        assertFalse(UpdatePolicy.isInstallableOrDiscoveryOnly(assetBacked.copy(versionCode = -1)))
        assertNull(UpdatePolicy.manifestToRelease(UpdateManifestDto(
            assetBacked.versionName, 32, assetBacked.releaseUrl,
            apkUrl = assetBacked.apkUrl, sha256 = assetBacked.sha256,
        )))
    }

    @Test
    fun `ABI manifest follows Android preference order and couples each URL to its own checksum`() {
        val dto = abiManifest()
        val cases = listOf(
            listOf("arm64-v8a", "armeabi-v7a") to "arm64-v8a",
            listOf("armeabi-v7a") to "armeabi-v7a",
            listOf("x86_64", "x86") to "x86_64",
            listOf("x86") to "x86",
            listOf("riscv64", "x86") to "x86",
        )
        for ((supported, expected) in cases) {
            val update = requireNotNull(UpdatePolicy.manifestToRelease(dto, supported))
            val apk = dto.apkByAbi!!.getValue(expected)
            assertTrue(UpdatePolicy.isInstallable(update))
            assertEquals(expected, update.apkAbi)
            assertEquals(apk.apkUrl, update.apkUrl)
            assertEquals(apk.sha256, update.sha256)
        }
        val x86Only = dto.copy(apkByAbi = mapOf("x86" to dto.apkByAbi!!.getValue("x86")))
        val x86 = requireNotNull(UpdatePolicy.manifestToRelease(x86Only, listOf("x86_64", "x86")))
        assertEquals("x86", x86.apkAbi)
        for (supported in listOf(emptyList(), listOf("riscv64"))) {
            val update = requireNotNull(UpdatePolicy.manifestToRelease(dto, supported))
            assertFalse(UpdatePolicy.isInstallable(update))
            assertEquals(dto.releaseUrl, update.releaseUrl)
            assertEquals(dto.versionCode, update.versionCode)
            assertNull(update.apkUrl)
        }
    }

    @Test
    fun `ABI manifest rejects cross ABI URLs foreign assets malformed hashes and mixed contracts`() {
        val dto = abiManifest()
        val arm = dto.apkByAbi!!.getValue("arm64-v8a")
        for (apk in listOf(
            arm.copy(apkUrl = arm.apkUrl.replace("arm64-v8a", "x86_64")),
            arm.copy(apkUrl = arm.apkUrl.replace("crim50n", "another-owner")),
            arm.copy(apkUrl = arm.apkUrl.replace("v2.0.1", "v2.0.2")),
            arm.copy(apkUrl = arm.apkUrl.replace("-arm64-v8a", "")),
            arm.copy(apkUrl = "${arm.apkUrl}?download=1"),
            arm.copy(sha256 = "not-a-sha"),
        )) {
            assertNull(UpdatePolicy.manifestToRelease(dto.copy(apkByAbi = mapOf("arm64-v8a" to apk)), listOf("arm64-v8a")))
        }
        assertNull(UpdatePolicy.manifestToRelease(dto.copy(apkByAbi = emptyMap())))
        assertNull(UpdatePolicy.manifestToRelease(dto.copy(packageName = UpdatePolicy.APPLICATION_ID)))
        assertNull(UpdatePolicy.manifestToRelease(dto.copy(
            apkByAbi = null,
            packageName = UpdatePolicy.APPLICATION_ID,
            apkUrl = arm.apkUrl.replace("-arm64-v8a", ""),
            sha256 = arm.sha256,
        )))
    }

    @Test
    fun `future feed appears as discovery only to the 2 0 0 manifest decoder`() {
        val json = Json { ignoreUnknownKeys = true }
        val dto = abiManifest()
        val legacy = json.decodeFromString<LegacyManifest>(json.encodeToString(UpdateManifestDto.serializer(), dto))
        assertEquals(dto.versionName, legacy.versionName)
        assertTrue(legacy.versionCode > 33)
        assertEquals(dto.releaseUrl, legacy.releaseUrl)
        assertNull(legacy.packageName)
        assertNull(legacy.apkUrl)
        assertNull(legacy.sha256)
        assertFalse(dto.apkByAbi!!.values.any { it.apkUrl.endsWith("/oc-remote-${legacy.versionName}.apk") })
    }

    private fun abiManifest() = UpdateManifestDto(
        "2.0.1", 34, "https://github.com/crim50n/oc-remote/releases/tag/v2.0.1",
        apkByAbi = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64").mapIndexed { index, abi ->
            abi to UpdateApkDto(
                "https://github.com/crim50n/oc-remote/releases/download/v2.0.1/oc-remote-2.0.1-$abi.apk",
                "abcd"[index].toString().repeat(64),
            )
        }.toMap(),
    )

    // Field contract at tag v2.0.0 (the published app ignores unknown JSON keys).
    @Serializable
    private data class LegacyManifest(
        val versionName: String,
        val versionCode: Int,
        val releaseUrl: String,
        val packageName: String? = null,
        val apkUrl: String? = null,
        val sha256: String? = null,
    )
}
