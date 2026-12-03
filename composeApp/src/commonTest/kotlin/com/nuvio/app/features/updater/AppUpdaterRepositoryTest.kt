package com.nuvio.app.features.updater

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AppUpdaterRepositoryTest {
    @Test
    fun channelsUseTheSameReleaseEndpointsAsTv() {
        assertEquals("releases/latest", AppUpdaterRepository.releasePath(UpdateChannel.STABLE))
        assertEquals("releases?per_page=100", AppUpdaterRepository.releasePath(UpdateChannel.BETA))
        assertEquals("releases?per_page=20", AppUpdaterRepository.releasePath(UpdateChannel.ALL_RELEASES))
    }

    @Test
    fun stableAcceptsReleasesFromAnyBranch() {
        listOf("main", "master", "cmp-rewrite", "1234567").forEach { branch ->
            val response = """{
                "tag_name": "v1.1.0", "target_commitish": "$branch",
                "assets": [{"name": "app.apk", "browser_download_url": "https://example.com/app.apk"}]
            }"""
            assertEquals("v1.1.0", select(response, UpdateChannel.STABLE)?.tag)
        }
    }

    @Test
    fun stableRejectsLegacyBetaNamesEvenIfGithubMarksThemStable() {
        val response = """{
            "tag_name": "1.1.0", "name": "Beta 1.1.0 Hotfix",
            "assets": [{"name": "app.apk", "browser_download_url": "https://example.com/app.apk"}]
        }"""
        assertNull(select(response, UpdateChannel.STABLE))
    }

    @Test
    fun betaSkipsReleasesWithoutAnApkAndSortsByVersion() {
        val response = """[
            {"tag_name": "1.1.0-beta.9", "assets": [
                {"name": "app.apk", "browser_download_url": "https://example.com/beta9.apk"}]},
            {"tag_name": "1.2.0", "assets": [
                {"name": "app.ipa", "browser_download_url": "https://example.com/app.ipa"}]},
            {"tag_name": "1.1.0-beta.10", "assets": [
                {"name": "app.apk", "browser_download_url": "https://example.com/beta10.apk"}]}
        ]"""
        assertEquals("1.1.0-beta.10", select(response, UpdateChannel.BETA)?.tag)
    }

    @Test
    fun betaReceivesFinalPromotion() {
        val response = """[
            {"tag_name": "1.1.0-beta.10", "prerelease": true, "assets": [
                {"name": "app.apk", "browser_download_url": "https://example.com/beta.apk"}]},
            {"tag_name": "1.1.0", "assets": [
                {"name": "app.apk", "browser_download_url": "https://example.com/stable.apk"}]}
        ]"""
        assertEquals("1.1.0", select(response, UpdateChannel.BETA)?.tag)
    }

    @Test
    fun desktopSelectsFirstPublishedReleaseInGithubOrderWithoutChannelOrSemverFiltering() {
        val response = """[
            {"tag_name": "desktop-preview", "name": "Desktop Preview", "prerelease": true, "assets": [
                {"name": "Nuvio.dmg", "browser_download_url": "https://example.com/preview.dmg"}]},
            {"tag_name": "2.0.0", "assets": [
                {"name": "Nuvio.dmg", "browser_download_url": "https://example.com/stable.dmg"}]}
        ]"""

        val update = AppUpdaterRepository.selectUpdate(
            responseBody = response,
            channel = UpdateChannel.ALL_RELEASES,
            supportedAbis = emptyList(),
            selector = AppUpdateAssetSelector(fileExtensions = listOf(".dmg")),
        )

        assertEquals("desktop-preview", update?.tag)
        assertEquals("https://example.com/preview.dmg", update?.assetUrl)
    }

    @Test
    fun apkSelectionPreservesDeviceAbiPreference() {
        val response = """{
            "tag_name": "1.1.0", "assets": [
                {"name": "app-universal.apk", "browser_download_url": "https://example.com/universal.apk"},
                {"name": "app-arm64-v8a.apk", "browser_download_url": "https://example.com/arm64.apk"},
                {"name": "app-x86_64.apk", "browser_download_url": "https://example.com/x86.apk"}
            ]
        }"""
        assertEquals("app-arm64-v8a.apk", select(response, UpdateChannel.STABLE)?.assetName)
        assertEquals(
            "app-universal.apk",
            AppUpdaterRepository.selectUpdate(response, UpdateChannel.STABLE, listOf("armeabi-v7a"))?.assetName,
        )
    }

    @Test
    fun parseGitHubReleasesAtomExtractsTagsTitlesNotesAndUrls() {
        val atomXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <id>tag:github.com,2008:Repository/1475109900/v0.1.41-alpha</id>
                <link rel="alternate" type="text/html" href="https://github.com/ValeryJL/NuvioDesktop/releases/tag/v0.1.41-alpha"/>
                <title>Nubio Desktop 0.1.41-alpha</title>
                <content type="html">&lt;p&gt;Automated fork build &amp;amp; fixes.&lt;/p&gt;</content>
              </entry>
            </feed>
        """.trimIndent()

        val parsed = parseGitHubReleasesAtom(atomXml)
        assertEquals(1, parsed.size)
        val release = parsed.single()
        assertEquals("v0.1.41-alpha", release.tagName)
        assertEquals("Nubio Desktop 0.1.41-alpha", release.name)
        assertEquals(
            "https://github.com/ValeryJL/NuvioDesktop/releases/tag/v0.1.41-alpha",
            release.htmlUrl,
        )
        assertEquals("Automated fork build & fixes.", release.body)
        assertEquals(listOf("v0.1.41-alpha"), ReleaseSelector.eligibleReleases(parsed, UpdateChannel.ALL_RELEASES).map { it.tagName })
    }

    @Test
    fun parseGitHubExpandedAssetsHtmlExtractsInstallersAndIgnoresSourceArchives() {
        val html = """
            <ul>
              <li>
                <a href="/ValeryJL/NuvioDesktop/releases/download/v0.1.41-alpha/Nubio-Windows-x64-0.1.41-alpha.msi">
                  <span>Nubio-Windows-x64-0.1.41-alpha.msi</span>
                </a>
                <span>112.0 MB</span>
              </li>
              <li>
                <a href="/ValeryJL/NuvioDesktop/archive/refs/tags/v0.1.41-alpha.zip">Source code (zip)</a>
              </li>
            </ul>
        """.trimIndent()

        val assets = parseGitHubExpandedAssetsHtml(html)
        assertEquals(1, assets.size)
        val msi = assets.single()
        assertEquals("Nubio-Windows-x64-0.1.41-alpha.msi", msi.name)
        assertEquals(
            "https://github.com/ValeryJL/NuvioDesktop/releases/download/v0.1.41-alpha/Nubio-Windows-x64-0.1.41-alpha.msi",
            msi.browserDownloadUrl,
        )
        assertNotNull(msi.size)
        assertEquals((112.0 * 1024.0 * 1024.0).toLong(), msi.size)
    }

    @Test
    fun extractTagFromLatestRedirectLocationHandlesTagsAndBaseReleasesPage() {
        assertEquals(
            "v1.2.0-alpha+build",
            extractTagFromLatestRedirectLocation("https://github.com/ValeryJL/NuvioDesktop/releases/tag/v1.2.0-alpha%2Bbuild?foo=1"),
        )
        assertNull(extractTagFromLatestRedirectLocation("https://github.com/ValeryJL/NuvioDesktop/releases"))
        assertEquals("v0.1.41-alpha", percentEncodePathSegment("v0.1.41-alpha"))
    }

    private fun select(response: String, channel: UpdateChannel): AppUpdate? =
        AppUpdaterRepository.selectUpdate(response, channel, listOf("arm64-v8a"))
}
