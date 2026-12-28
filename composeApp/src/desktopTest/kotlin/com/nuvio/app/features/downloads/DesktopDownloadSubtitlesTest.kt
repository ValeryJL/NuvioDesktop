package com.nuvio.app.features.downloads

import com.nuvio.app.features.player.SubtitleAddonRequest
import com.nuvio.app.features.streams.StreamSubtitle
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopDownloadSubtitlesTest {
    private val srt = "1\n00:00:01,000 --> 00:00:02,000\nHola mundo\n"

    @Test
    fun sendsWildcardAcceptAndRetriesOnHttp429() = runBlocking {
        val attempts = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        server.createContext("/sub.srt") { exchange ->
            val accept = exchange.requestHeaders.getFirst("Accept").orEmpty()
            if (accept.contains("application/json", ignoreCase = true)) {
                exchange.sendResponseHeaders(406, -1)
                exchange.close()
                return@createContext
            }
            if (attempts.incrementAndGet() == 1) {
                exchange.responseHeaders.add("Retry-After", "0")
                exchange.sendResponseHeaders(429, -1)
                exchange.close()
                return@createContext
            }
            val bytes = srt.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val video = createTempVideo("desktop-retry.mkv", sizeBytes = 32)
        try {
            DownloadSubtitles.liveAddonRequestsProvider = { _, _, _ -> emptyList() }
            DownloadSubtitles.openSubtitlesFallbackManifestUrl = ""
            DownloadSubtitles.preferredLanguagesProvider = { listOf("es") }
            val item = testDownloadItem(
                fileName = video.name,
                sourceSubtitles = listOf(StreamSubtitle("$baseUrl/sub.srt", "es", "Spanish")),
            )
            DownloadSubtitles.prepare(item, video.toURI().toString())
            assertEquals(2, attempts.get())
            assertEquals(listOf("es"), DownloadSubtitles.localSubtitles(video.toURI().toString()).map { it.language })
        } finally {
            DownloadSubtitles.resetSeamsForTesting()
            server.stop(0)
            deleteWithSidecar(video)
        }
    }

    @Test
    fun addonFailureLeavesManifestIncompleteThenLocalHashAndManualSearchRecover() = runBlocking {
        val addonOnline = AtomicBoolean(false)
        val paths = Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        server.createContext("/subtitles/") { exchange ->
            paths += exchange.requestURI.rawPath
            if (!addonOnline.get()) {
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
                return@createContext
            }
            val body = """{"subtitles":[{"id":"es-1","url":"$baseUrl/es.srt","lang":"spa"}]}""".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/es.srt") { exchange ->
            val bytes = srt.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        val video = createTempVideo("desktop-hash.mkv", sizeBytes = 131_072)
        val expectedHash = expectedOpenSubtitlesHash(video)
        try {
            val storage = DownloadSubtitleStorage(video.toURI().toString())
            val computed = assertNotNull(storage.computeLocalVideoHash())
            assertEquals(131_072L, computed.fileSize)
            assertEquals(expectedHash, computed.hash)

            DownloadSubtitles.liveAddonRequestsProvider = { _, _, _ -> emptyList() }
            DownloadSubtitles.imdbIdResolver = { tmdbId, _ -> if (tmdbId == 42) "tt0000042" else null }
            DownloadSubtitles.openSubtitlesFallbackManifestUrl = "$baseUrl/manifest.json"
            DownloadSubtitles.preferredLanguagesProvider = { listOf("es") }

            val beforeRev = DownloadSubtitles.revision.value
            val item = testDownloadItem(
                fileName = video.name,
                videoId = "tmdb:42",
                subtitleRequests = emptyList(),
                sourceSubtitles = emptyList(),
            )

            // Initial pass sees 503; manifest must stay incomplete.
            DownloadSubtitles.prepare(item, video.toURI().toString())
            assertEquals(0, DownloadSubtitles.summary(video.toURI().toString()).trackCount)

            // Recover via post-download local hash pass.
            addonOnline.set(true)
            DownloadSubtitles.prepare(item, video.toURI().toString(), allowLocalHashPass = true)
            assertTrue(paths.any { it.contains("tt0000042") && it.contains("videoHash=$expectedHash") && it.contains("videoSize=131072") })
            assertEquals(1, DownloadSubtitles.summary(video.toURI().toString()).trackCount)
            assertTrue(DownloadSubtitles.revision.value > beforeRev)

            // Explicit manual search keeps existing track without duplicating it.
            val searchResult = DownloadSubtitles.searchNow(item, video.toURI().toString())
            assertEquals(0, searchResult.addedCount)
            assertEquals(1, searchResult.totalCount)
            assertTrue(searchResult.attemptedSources >= 1)

            // Deleting the file through Desktop downloader cleans up .subtitles sidecar too.
            val sidecarDir = File(video.path + ".subtitles")
            assertTrue(sidecarDir.isDirectory)
            assertTrue(DownloadsPlatformDownloader.removeFile(video.toURI().toString()))
            assertTrue(!sidecarDir.exists())
        } finally {
            DownloadSubtitles.resetSeamsForTesting()
            server.stop(0)
            deleteWithSidecar(video)
        }
    }

    @Test
    fun manualSearchFallbackFindsSubtitlesForOldDownloadWithZeroTracks() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        server.createContext("/empty.json") { exchange ->
            val body = """{"subtitles":[]}""".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/subtitles/movie/tt1234567") { exchange ->
            val body = """{"subtitles":[{"id":"en-1","url":"$baseUrl/en.srt","lang":"eng"}]}""".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/en.srt") { exchange ->
            val bytes = srt.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()

        val video = createTempVideo("desktop-old.mkv", sizeBytes = 64)
        try {
            DownloadSubtitles.liveAddonRequestsProvider = { _, _, _ -> emptyList() }
            DownloadSubtitles.openSubtitlesFallbackManifestUrl = "$baseUrl/manifest.json"
            DownloadSubtitles.preferredLanguagesProvider = { listOf("en") }

            val item = testDownloadItem(
                fileName = video.name,
                videoId = "tt1234567",
                subtitleRequests = listOf(SubtitleAddonRequest("$baseUrl/empty.json", "empty", "Empty")),
                sourceSubtitles = emptyList(),
            )
            val result = DownloadSubtitles.searchNow(item, video.toURI().toString())
            assertEquals(1, result.addedCount)
            assertEquals(1, result.totalCount)
            assertEquals(listOf("en"), result.languages)
        } finally {
            DownloadSubtitles.resetSeamsForTesting()
            server.stop(0)
            deleteWithSidecar(video)
        }
    }

    private fun createTempVideo(name: String, sizeBytes: Int): File {
        val dir = kotlin.io.path.createTempDirectory("nubio-sub-test-").toFile()
        return File(dir, name).apply {
            writeBytes(ByteArray(sizeBytes) { (it % 251).toByte() })
        }
    }

    private fun deleteWithSidecar(video: File) {
        video.parentFile?.deleteRecursively()
    }

    private fun expectedOpenSubtitlesHash(file: File): String {
        val data = file.readBytes()
        val chunk = 65_536
        fun sumLe(start: Int): Long {
            var sum = 0L
            var offset = start
            while (offset + 8 <= start + chunk) {
                var value = 0L
                for (i in 0 until 8) {
                    value = value or ((data[offset + i].toLong() and 0xFFL) shl (i * 8))
                }
                sum += value
                offset += 8
            }
            return sum
        }
        return "%016x".format(data.size.toLong() + sumLe(0) + sumLe(data.size - chunk))
    }

    private fun testDownloadItem(
        fileName: String,
        videoId: String = "tt1234567",
        subtitleRequests: List<SubtitleAddonRequest> = emptyList(),
        sourceSubtitles: List<StreamSubtitle> = emptyList(),
    ) = DownloadItem(
        id = "dl-1",
        contentType = "movie",
        parentMetaId = videoId,
        parentMetaType = "movie",
        videoId = videoId,
        title = "Test movie",
        streamTitle = "1080p",
        providerName = "Test",
        sourceUrl = "https://example.com/$fileName",
        subtitleRequests = subtitleRequests,
        sourceSubtitles = sourceSubtitles,
        fileName = fileName,
        status = DownloadStatus.Completed,
        createdAtEpochMs = 1L,
        updatedAtEpochMs = 1L,
    )
}
