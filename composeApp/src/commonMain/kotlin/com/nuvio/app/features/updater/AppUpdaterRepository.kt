package com.nuvio.app.features.updater

import com.nuvio.app.features.addons.httpRequestRaw
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.updates_github_api_error
import org.jetbrains.compose.resources.getString

@Serializable
internal data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String? = null,
    val name: String? = null,
    val body: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    @SerialName("html_url") val htmlUrl: String? = null,
    val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
internal data class GitHubAssetDto(
    val name: String,
    @SerialName("browser_download_url") val browserDownloadUrl: String,
    val size: Long? = null,
    @SerialName("content_type") val contentType: String? = null,
)

internal class NoChannelReleaseException : IllegalStateException()

internal data class AppUpdateAssetCandidate(
    val name: String,
    val downloadUrl: String,
    val size: Long? = null,
    val contentType: String? = null,
)

internal fun selectBestUpdateAsset(
    assets: List<AppUpdateAssetCandidate>,
    selector: AppUpdateAssetSelector,
): AppUpdateAssetCandidate? {
    val updateAssets = assets.filter { asset ->
        selector.fileExtensions.any { extension -> asset.name.endsWith(extension, ignoreCase = true) } ||
            selector.contentTypes.any { it.equals(asset.contentType, ignoreCase = true) }
    }
    if (updateAssets.isEmpty()) return null
    if (updateAssets.size == 1) return updateAssets.first()

    for (fragment in selector.preferredNameFragments) {
        updateAssets.firstOrNull { it.name.contains(fragment, ignoreCase = true) }?.let { return it }
    }
    return updateAssets.firstOrNull { asset ->
        selector.fallbackNameFragments.any { asset.name.contains(it, ignoreCase = true) }
    } ?: updateAssets.first()
}

internal object AppUpdaterRepository {
    private const val MAX_WEB_CANDIDATES_TO_INSPECT = 5

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun getLatestChannelUpdate(channel: UpdateChannel): Result<AppUpdate> = runCatching {
        val source = AppUpdaterPlatform.releaseSource
        val supportedAbis = AppUpdaterPlatform.getSupportedAbis()
        val selector = AppUpdaterPlatform.assetSelector
        val webUpdate = try {
            fetchLatestFromGitHubWeb(
                source = source,
                channel = channel,
                selector = selector,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: NoChannelReleaseException) {
            throw error
        } catch (_: Throwable) {
            null
        }
        webUpdate ?: fetchLatestFromGitHubApi(
            source = source,
            channel = channel,
            supportedAbis = supportedAbis,
            selector = selector,
        )
    }

    private suspend fun fetchLatestFromGitHubWeb(
        source: AppUpdateReleaseSource,
        channel: UpdateChannel,
        selector: AppUpdateAssetSelector,
    ): AppUpdate {
        return when (channel) {
            UpdateChannel.STABLE -> fetchStableFromGitHubWeb(source = source, selector = selector)
            UpdateChannel.BETA, UpdateChannel.ALL_RELEASES -> fetchFeedFromGitHubWeb(
                source = source,
                channel = channel,
                selector = selector,
            )
        }
    }

    private suspend fun fetchStableFromGitHubWeb(
        source: AppUpdateReleaseSource,
        selector: AppUpdateAssetSelector,
    ): AppUpdate {
        val redirectResponse = httpRequestRaw(
            method = "GET",
            url = "https://github.com/${source.owner}/${source.repo}/releases/latest",
            headers = mapOf("User-Agent" to source.userAgent),
            body = "",
            followRedirects = false,
        )
        currentCoroutineContext().ensureActive()
        if (redirectResponse.status == 404) throw NoChannelReleaseException()
        if (redirectResponse.status !in 300..399) {
            error("GitHub web latest redirect HTTP ${redirectResponse.status}")
        }
        val location = redirectResponse.headers.entries
            .firstOrNull { (name, _) -> name.equals("location", ignoreCase = true) }
            ?.value
        val tag = extractTagFromLatestRedirectLocation(location) ?: throw NoChannelReleaseException()
        val encodedTag = percentEncodePathSegment(tag)

        val assetsResponse = httpRequestRaw(
            method = "GET",
            url = "https://github.com/${source.owner}/${source.repo}/releases/expanded_assets/$encodedTag",
            headers = mapOf("User-Agent" to source.userAgent),
            body = "",
        )
        currentCoroutineContext().ensureActive()
        if (assetsResponse.status == 404) throw NoChannelReleaseException()
        if (assetsResponse.status !in 200..299) {
            error("GitHub web expanded assets HTTP ${assetsResponse.status}")
        }
        val assets = parseGitHubExpandedAssetsHtml(assetsResponse.body)
        val asset = selectBestAssetCandidate(assets = assets, selector = selector)
            ?: throw NoChannelReleaseException()

        val atomEntry = runCatching { fetchGitHubAtomReleases(source) }
            .getOrNull()
            ?.firstOrNull { entry -> entry.tagName.equals(tag, ignoreCase = true) }
        val candidateDto = GitHubReleaseDto(
            tagName = tag,
            name = atomEntry?.name ?: tag,
            body = atomEntry?.body.orEmpty(),
            draft = false,
            prerelease = false,
            htmlUrl = atomEntry?.htmlUrl ?: "https://github.com/${source.owner}/${source.repo}/releases/tag/$encodedTag",
            assets = assets,
        )
        val eligible = ReleaseSelector.eligibleReleases(listOf(candidateDto), UpdateChannel.STABLE)
            .firstOrNull()
            ?: throw NoChannelReleaseException()

        return buildAppUpdate(release = eligible, channel = UpdateChannel.STABLE, asset = asset)
            ?: throw NoChannelReleaseException()
    }

    private suspend fun fetchFeedFromGitHubWeb(
        source: AppUpdateReleaseSource,
        channel: UpdateChannel,
        selector: AppUpdateAssetSelector,
    ): AppUpdate {
        val atomReleases = fetchGitHubAtomReleases(source)
        val eligibleReleases = ReleaseSelector.eligibleReleases(atomReleases, channel)
        val releasesToCheck = if (channel == UpdateChannel.ALL_RELEASES) {
            eligibleReleases.take(1)
        } else {
            eligibleReleases.take(MAX_WEB_CANDIDATES_TO_INSPECT)
        }
        if (releasesToCheck.isEmpty()) throw NoChannelReleaseException()

        var assetFetchFailureStatus: Int? = null
        for (release in releasesToCheck) {
            val tag = release.tagName?.takeIf(String::isNotBlank) ?: continue
            val encodedTag = percentEncodePathSegment(tag)
            val assetsResponse = httpRequestRaw(
                method = "GET",
                url = "https://github.com/${source.owner}/${source.repo}/releases/expanded_assets/$encodedTag",
                headers = mapOf("User-Agent" to source.userAgent),
                body = "",
            )
            currentCoroutineContext().ensureActive()
            if (assetsResponse.status !in 200..299) {
                assetFetchFailureStatus = assetsResponse.status
                continue
            }
            val assets = parseGitHubExpandedAssetsHtml(assetsResponse.body)
            val asset = selectBestAssetCandidate(assets = assets, selector = selector) ?: continue
            val enrichedRelease = release.copy(
                htmlUrl = release.htmlUrl ?: "https://github.com/${source.owner}/${source.repo}/releases/tag/$encodedTag",
                assets = assets,
            )
            return buildAppUpdate(release = enrichedRelease, channel = channel, asset = asset)
                ?: continue
        }

        if (assetFetchFailureStatus != null) {
            error("GitHub web expanded assets HTTP $assetFetchFailureStatus")
        }
        throw NoChannelReleaseException()
    }

    private suspend fun fetchGitHubAtomReleases(source: AppUpdateReleaseSource): List<GitHubReleaseDto> {
        val atomResponse = httpRequestRaw(
            method = "GET",
            url = "https://github.com/${source.owner}/${source.repo}/releases.atom",
            headers = mapOf(
                "Accept" to "application/atom+xml, application/xml, text/xml",
                "User-Agent" to source.userAgent,
            ),
            body = "",
        )
        currentCoroutineContext().ensureActive()
        if (atomResponse.status == 404) throw NoChannelReleaseException()
        if (atomResponse.status !in 200..299) {
            error("GitHub web releases feed HTTP ${atomResponse.status}")
        }
        if ("<feed" !in atomResponse.body.lowercase()) {
            error("Unexpected GitHub releases feed response")
        }
        return parseGitHubReleasesAtom(atomResponse.body)
    }

    private suspend fun fetchLatestFromGitHubApi(
        source: AppUpdateReleaseSource,
        channel: UpdateChannel,
        supportedAbis: List<String>,
        selector: AppUpdateAssetSelector,
    ): AppUpdate {
        val response = httpRequestRaw(
            method = "GET",
            url = "https://api.github.com/repos/${source.owner}/${source.repo}/${releasePath(channel)}",
            headers = mapOf(
                "Accept" to "application/vnd.github+json",
                "User-Agent" to source.userAgent,
            ),
            body = "",
        )
        currentCoroutineContext().ensureActive()
        if (response.status == 404) throw NoChannelReleaseException()
        if (response.status !in 200..299) {
            error(getString(Res.string.updates_github_api_error, response.status))
        }
        return selectUpdate(
            responseBody = response.body,
            channel = channel,
            supportedAbis = supportedAbis,
            selector = selector,
        )
            ?: throw NoChannelReleaseException()
    }

    private fun selectBestAssetCandidate(
        assets: List<GitHubAssetDto>,
        selector: AppUpdateAssetSelector,
    ): AppUpdateAssetCandidate? = selectBestUpdateAsset(
        assets = assets.map { candidate ->
            AppUpdateAssetCandidate(
                name = candidate.name,
                downloadUrl = candidate.browserDownloadUrl,
                size = candidate.size,
                contentType = candidate.contentType,
            )
        },
        selector = selector,
    )

    private fun buildAppUpdate(
        release: GitHubReleaseDto,
        channel: UpdateChannel,
        asset: AppUpdateAssetCandidate,
    ): AppUpdate? {
        val tag = if (channel == UpdateChannel.ALL_RELEASES) {
            release.tagName?.takeIf(String::isNotBlank)
                ?: release.name?.takeIf(String::isNotBlank)
                ?: return null
        } else {
            release.tagName?.takeIf { VersionUtils.parse(it) != null }
                ?: release.name.orEmpty()
        }
        return AppUpdate(
            tag = tag,
            title = release.name?.takeIf { it.isNotBlank() } ?: tag,
            notes = release.body.orEmpty(),
            releaseUrl = release.htmlUrl,
            assetName = asset.name,
            assetUrl = asset.downloadUrl,
            assetSizeBytes = asset.size,
        )
    }

    internal fun releasePath(channel: UpdateChannel): String = when (channel) {
        UpdateChannel.STABLE -> "releases/latest"
        UpdateChannel.BETA -> "releases?per_page=100"
        UpdateChannel.ALL_RELEASES -> "releases?per_page=20"
    }

    internal fun selectUpdate(
        responseBody: String,
        channel: UpdateChannel,
        supportedAbis: List<String>,
        selector: AppUpdateAssetSelector = AppUpdateAssetSelector(
            fileExtensions = listOf(".apk"),
            contentTypes = listOf("application/vnd.android.package-archive"),
            preferredNameFragments = supportedAbis,
            fallbackNameFragments = listOf("universal", "all"),
        ),
    ): AppUpdate? {
        val releases = when (channel) {
            UpdateChannel.STABLE -> listOf(json.decodeFromString<GitHubReleaseDto>(responseBody))
            UpdateChannel.BETA, UpdateChannel.ALL_RELEASES ->
                json.decodeFromString<List<GitHubReleaseDto>>(responseBody)
        }
        val eligibleReleases = ReleaseSelector.eligibleReleases(releases, channel)
        val releasesToCheck = if (channel == UpdateChannel.ALL_RELEASES) {
            eligibleReleases.take(1)
        } else {
            eligibleReleases
        }
        return releasesToCheck.firstNotNullOfOrNull { release ->
            val asset = selectBestUpdateAsset(
                assets = release.assets.map { candidate ->
                    AppUpdateAssetCandidate(
                        name = candidate.name,
                        downloadUrl = candidate.browserDownloadUrl,
                        size = candidate.size,
                        contentType = candidate.contentType,
                    )
                },
                selector = selector,
            ) ?: return@firstNotNullOfOrNull null
            val tag = if (channel == UpdateChannel.ALL_RELEASES) {
                release.tagName?.takeIf(String::isNotBlank)
                    ?: release.name?.takeIf(String::isNotBlank)
                    ?: return@firstNotNullOfOrNull null
            } else {
                release.tagName?.takeIf { VersionUtils.parse(it) != null }
                    ?: release.name.orEmpty()
            }
            AppUpdate(
                tag = tag,
                title = release.name?.takeIf { it.isNotBlank() } ?: tag,
                notes = release.body.orEmpty(),
                releaseUrl = release.htmlUrl,
                assetName = asset.name,
                assetUrl = asset.downloadUrl,
                assetSizeBytes = asset.size,
            )
        }
    }
}
