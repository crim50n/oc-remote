package dev.minios.ocremote.data.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private const val REPOSITORY_HOST = "github.com"
private const val REPOSITORY_OWNER = "crim50n"
private const val REPOSITORY_NAME = "oc-remote"

@Serializable
data class UpdateManifestDto(
    val versionName: String,
    val versionCode: Int,
    val releaseUrl: String,
    val packageName: String? = null,
    val apkUrl: String? = null,
    val sha256: String? = null,
    val apkByAbi: Map<String, UpdateApkDto>? = null,
)

@Serializable
data class UpdateApkDto(
    val apkUrl: String,
    val sha256: String,
)

@Serializable
data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String,
    @SerialName("html_url") val htmlUrl: String,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val body: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
    val assets: List<GitHubReleaseAssetDto> = emptyList(),
)

@Serializable
data class GitHubReleaseAssetDto(
    val name: String = "",
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
    val digest: String? = null,
    val state: String? = null,
    val size: Long? = null,
)

@Serializable
data class AvailableUpdate(
    val versionName: String,
    val versionCode: Int? = null,
    val releaseUrl: String,
    val packageName: String? = null,
    val apkUrl: String? = null,
    val sha256: String? = null,
    val releaseNotes: String? = null,
    val publishedAt: String? = null,
    val apkAbi: String? = null,
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    open class Available(open val release: AvailableUpdate) : UpdateState
    class Downloading(release: AvailableUpdate, val progressPercent: Int?, val bytes: Long = 0) : Available(release)
    class ReadyToInstall(release: AvailableUpdate, val apkPath: String) : Available(release)
    data class Error(val message: String, val release: AvailableUpdate? = null) : UpdateState
}

object UpdatePolicy {
    internal const val APPLICATION_ID = "dev.minios.ocremote"
    internal const val MAX_APK_BYTES = 250L * 1024 * 1024
    private val knownAbis = setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
    private val sha256Pattern = Regex("^[0-9a-fA-F]{64}$")

    internal fun withReleaseNotes(release: AvailableUpdate, dto: GitHubReleaseDto): AvailableUpdate {
        require(!dto.draft && !dto.prerelease && dto.tagName == "v${release.versionName}" && dto.htmlUrl == release.releaseUrl)
        return release.copy(releaseNotes = dto.body.orEmpty().take(32 * 1024), publishedAt = dto.publishedAt)
    }
    internal fun shouldCheckAutomatically(now: Long, lastCompleted: Long): Boolean =
        lastCompleted <= 0L || kotlin.math.abs(now - lastCompleted) >= 24 * 60 * 60 * 1000L

    const val RELEASE_URL_PREFIX = "https://$REPOSITORY_HOST/$REPOSITORY_OWNER/$REPOSITORY_NAME/releases/tag/"

    fun manifestToRelease(dto: UpdateManifestDto, supportedAbis: List<String> = emptyList()): AvailableUpdate? {
        val versionName = dto.versionName.takeIf(::isValidVersionName) ?: return null
        if (dto.versionCode <= 0) return null
        val supplied = listOf(dto.packageName, dto.apkUrl, dto.sha256)
        val release = AvailableUpdate(versionName, dto.versionCode, dto.releaseUrl)
            .takeIf(::hasValidReleaseUrl) ?: return null
        val apks = dto.apkByAbi
        if (apks != null) {
            // Legacy readers ignore apkByAbi and must see discovery fields only.
            if (supplied.any { it != null } || apks.isEmpty()) return null
            if (apks.any { (abi, apk) ->
                    abi !in knownAbis || apk.apkUrl != expectedApkUrl(versionName, abi) ||
                        !apk.sha256.matches(sha256Pattern)
                }) return null
            val abi = supportedAbis.firstOrNull { it in apks } ?: return release
            val apk = apks.getValue(abi)
            return release.copy(apkUrl = apk.apkUrl, sha256 = apk.sha256.lowercase(), apkAbi = abi)
                .takeIf(::isInstallable)
        }
        if (supplied.any { it != null } && supplied.any { it == null }) return null
        return release.copy(
            packageName = dto.packageName,
            apkUrl = dto.apkUrl,
            sha256 = dto.sha256?.lowercase(),
        ).takeIf(::hasValidRichMetadata)
    }

    fun githubToRelease(dto: GitHubReleaseDto): AvailableUpdate? {
        if (dto.draft || dto.prerelease) return null
        val versionName = dto.tagName.removePrefix("v").takeIf(::isValidVersionName) ?: return null
        return AvailableUpdate(versionName, releaseUrl = dto.htmlUrl,
            releaseNotes = dto.body?.take(32 * 1024), publishedAt = dto.publishedAt).takeIf {
            hasValidReleaseUrl(it) && dto.tagName == "v$versionName"
        }
    }

    fun hasValidReleaseUrl(release: AvailableUpdate): Boolean {
        return isValidVersionName(release.versionName) &&
            release.releaseUrl == "$RELEASE_URL_PREFIX${releaseTag(release.versionName)}"
    }

    fun isInstallable(release: AvailableUpdate): Boolean {
        return hasValidReleaseUrl(release) && hasValidRichMetadata(release) && release.apkUrl != null
    }

    internal fun forDevice(release: AvailableUpdate, supportedAbis: List<String>): AvailableUpdate =
        if (release.apkAbi == null || release.apkAbi in supportedAbis) release
        else release.copy(packageName = null, apkUrl = null, sha256 = null, apkAbi = null)

    fun isInstallableOrDiscoveryOnly(release: AvailableUpdate): Boolean {
        return hasValidReleaseUrl(release) && (release.versionCode == null || release.versionCode > 0) &&
            hasValidRichMetadata(release)
    }

    fun isNewer(release: AvailableUpdate, installedVersionCode: Int, installedVersionName: String): Boolean {
        val versionCode = release.versionCode
        return if (versionCode != null) {
            versionCode > installedVersionCode
        } else {
            compareSemVer(release.versionName, installedVersionName) > 0
        }
    }

    fun compareSemVer(left: String, right: String): Int {
        val leftParts = parseSemVer(left) ?: return 0
        val rightParts = parseSemVer(right) ?: return 0
        return leftParts.zip(rightParts).firstOrNull { (a, b) -> a != b }
            ?.let { (a, b) -> a.compareTo(b) }
            ?: 0
    }

    private fun releaseTag(versionName: String) = "v$versionName"

    private fun usesLegacyApkName(release: AvailableUpdate): Boolean =
        compareSemVer(release.versionName, "2.0.0") <= 0 && (release.versionCode ?: 0) in 1..33

    private fun hasValidRichMetadata(release: AvailableUpdate): Boolean {
        val supplied = listOf(release.packageName, release.apkUrl, release.sha256, release.apkAbi)
        if (supplied.all { it == null }) return true
        // GitHub assets attest the bytes, not the Android package or version code. A code
        // must come from a manifest; an absent package is checked against APPLICATION_ID
        // when inspecting the APK, never inferred into the release metadata.
        return (release.packageName == null || release.packageName == APPLICATION_ID) &&
            (release.versionCode ?: 0) > 0 &&
            (release.apkAbi?.let { it in knownAbis } ?: usesLegacyApkName(release)) &&
            release.apkUrl == expectedApkUrl(release.versionName, release.apkAbi) &&
            release.sha256?.matches(sha256Pattern) == true
    }

    internal fun withGitHubApk(
        release: AvailableUpdate,
        dto: GitHubReleaseDto,
        supportedAbis: List<String>,
    ): AvailableUpdate {
        val enriched = withReleaseNotes(release, dto) // Exact tag, URL and stable published release only.
        if ((release.versionCode ?: 0) <= 0) return enriched
        val candidates = if (usesLegacyApkName(release)) listOf(null) else supportedAbis.filter { it in knownAbis }
        for (abi in candidates) {
            val name = apkFileName(release.versionName, abi)
            val url = expectedApkUrl(release.versionName, abi)
            val asset = dto.assets.singleOrNull { it.name == name } ?: continue
            if (!isValidAsset(asset, name, url, MAX_APK_BYTES)) continue
            val digest = asset.digest?.takeIf { it.startsWith("sha256:") }
                ?.removePrefix("sha256:")?.takeIf(sha256Pattern::matches)?.lowercase() ?: continue
            val candidate = enriched.copy(apkUrl = url, sha256 = digest, apkAbi = abi)
            if (isInstallable(candidate)) return candidate
        }
        return enriched
    }

    internal fun manifestAssetUrl(release: AvailableUpdate, dto: GitHubReleaseDto): String? {
        withReleaseNotes(release, dto)
        val asset = dto.assets.singleOrNull { it.name == "update.json" } ?: return null
        val url = "https://$REPOSITORY_HOST/$REPOSITORY_OWNER/$REPOSITORY_NAME/releases/download/" +
            "${releaseTag(release.versionName)}/update.json"
        return asset.browserDownloadUrl.takeIf { isValidAsset(asset, "update.json", url, 8 * 1024L) }
    }

    private fun isValidAsset(asset: GitHubReleaseAssetDto, name: String, url: String, maxBytes: Long): Boolean =
        asset.name == name && asset.browserDownloadUrl == url && asset.state == "uploaded" &&
            asset.size?.let { it in 1..maxBytes } == true

    internal fun apkFileName(versionName: String, abi: String?): String =
        "oc-remote-$versionName${abi?.let { "-$it" }.orEmpty()}.apk"

    private fun expectedApkUrl(versionName: String, abi: String?): String {
        return "https://$REPOSITORY_HOST/$REPOSITORY_OWNER/$REPOSITORY_NAME/releases/download/" +
            "${releaseTag(versionName)}/${apkFileName(versionName, abi)}"
    }

    private fun isValidVersionName(version: String): Boolean {
        return version.length <= 32 && parseSemVer(version) != null
    }

    private fun parseSemVer(version: String): List<Int>? {
        if (!Regex("^\\d+\\.\\d+\\.\\d+([-.][0-9A-Za-z.-]+)?$").matches(version)) return null
        return version.substringBefore('-').split('.').map { it.toIntOrNull() ?: return null }
    }
}
