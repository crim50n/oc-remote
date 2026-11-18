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

    internal fun withReleaseNotes(release: AvailableUpdate, dto: GitHubReleaseDto): AvailableUpdate {
        require(!dto.draft && !dto.prerelease && dto.tagName == "v${release.versionName}" && dto.htmlUrl == release.releaseUrl)
        return release.copy(releaseNotes = dto.body.orEmpty().take(32 * 1024), publishedAt = dto.publishedAt)
    }
    internal fun shouldCheckAutomatically(now: Long, lastCompleted: Long): Boolean =
        lastCompleted <= 0L || kotlin.math.abs(now - lastCompleted) >= 24 * 60 * 60 * 1000L

    const val RELEASE_URL_PREFIX = "https://$REPOSITORY_HOST/$REPOSITORY_OWNER/$REPOSITORY_NAME/releases/tag/"

    fun manifestToRelease(dto: UpdateManifestDto): AvailableUpdate? {
        val versionName = dto.versionName.takeIf(::isValidVersionName) ?: return null
        if (dto.versionCode <= 0) return null
        // Manifests must supply the complete rich contract, or discovery fields only.
        val supplied = listOf(dto.packageName, dto.apkUrl, dto.sha256)
        if (supplied.any { it != null } && supplied.any { it == null }) return null
        val release = AvailableUpdate(
            versionName = versionName,
            versionCode = dto.versionCode,
            releaseUrl = dto.releaseUrl,
            packageName = dto.packageName,
            apkUrl = dto.apkUrl,
            sha256 = dto.sha256?.lowercase(),
        )
        return release.takeIf(::hasValidReleaseUrl)?.takeIf(::hasValidRichMetadata)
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

    private fun hasValidRichMetadata(release: AvailableUpdate): Boolean {
        val supplied = listOf(release.packageName, release.apkUrl, release.sha256)
        if (supplied.all { it == null }) return true
        // GitHub assets attest the bytes, not the Android package or version code. A code
        // must come from a manifest; an absent package is checked against APPLICATION_ID
        // when inspecting the APK, never inferred into the release metadata.
        return (release.packageName == null || release.packageName == APPLICATION_ID) &&
            (release.versionCode ?: 0) > 0 &&
            release.apkUrl == expectedApkUrl(release.versionName) &&
            release.sha256?.matches(Regex("^[0-9a-fA-F]{64}$")) == true
    }

    internal fun withGitHubApk(release: AvailableUpdate, dto: GitHubReleaseDto): AvailableUpdate {
        val enriched = withReleaseNotes(release, dto) // Exact tag, URL and stable published release only.
        if ((release.versionCode ?: 0) <= 0) return enriched
        val asset = dto.assets.singleOrNull {
            it.name == "oc-remote-${release.versionName}.apk"
        } ?: return enriched
        if (!isValidAsset(asset, "oc-remote-${release.versionName}.apk", expectedApkUrl(release.versionName), MAX_APK_BYTES)) {
            return enriched
        }
        val digest = asset.digest?.takeIf { it.matches(Regex("^sha256:[0-9a-fA-F]{64}$")) }
            ?.removePrefix("sha256:")?.lowercase() ?: return enriched
        return enriched.copy(apkUrl = asset.browserDownloadUrl, sha256 = digest).takeIf(::isInstallable) ?: enriched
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

    private fun expectedApkUrl(versionName: String): String {
        return "https://$REPOSITORY_HOST/$REPOSITORY_OWNER/$REPOSITORY_NAME/releases/download/" +
            "${releaseTag(versionName)}/oc-remote-$versionName.apk"
    }

    private fun isValidVersionName(version: String): Boolean {
        return version.length <= 32 && parseSemVer(version) != null
    }

    private fun parseSemVer(version: String): List<Int>? {
        if (!Regex("^\\d+\\.\\d+\\.\\d+([-.][0-9A-Za-z.-]+)?$").matches(version)) return null
        return version.substringBefore('-').split('.').map { it.toIntOrNull() ?: return null }
    }
}
