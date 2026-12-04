package com.nuvio.app.features.downloads

import co.touchlab.kermit.Logger
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.p2p.DEFAULT_P2P_TRACKERS
import com.nuvio.app.features.p2p.DesktopEngineLibrary
import com.nuvio.app.features.p2p.MinP2pMemoryStorageBytes
import com.nuvio.app.features.p2p.P2pCacheSize
import com.nuvio.app.features.p2p.P2pSettingsRepository
import com.nuvio.app.features.p2p.P2pTorrentProfile
import com.nuvio.app.features.p2p.buildNuvioEngineConfig
import com.nuvio.app.features.p2p.buildP2pMagnetUri
import com.nuvio.app.features.p2p.migrateNestedPayloadDirectory
import com.nuvio.app.features.p2p.normalizeP2pInfoHashOrNull
import com.nuvio.engine.NuvioEngine
import com.nuvio.engine.NuvioEngineRuntime
import com.nuvio.engine.NuvioEventType
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val TORRENT_LOOPBACK_STALL_TIMEOUT_SECONDS = 120L

internal interface DesktopTorrentStreamSession {
    val streamUrl: String
    val fileSize: Long?
    val fileIndex: Int?
    fun consumeError(): String?
    suspend fun close()
}

internal object DesktopTorrentDownloadEngine {
    private data class EngineConfigKey(
        val uploadEnabled: Boolean,
        val torrentProfile: P2pTorrentProfile,
    )

    private val log = Logger.withTag("DesktopTorrentDownload")
    private val stateDirectory: File
        get() = DesktopStorage.rootDir.resolve("nuvio-downloads-engine/state").toFile()
    private val cacheDirectory: File
        get() = DesktopStorage.cacheDir.resolve("nuvio-downloads-engine").toFile()
    private val payloadDirectory: File
        get() = File(cacheDirectory, "payload")

    private val runtime: NuvioEngineRuntime by lazy {
        NuvioEngineRuntime.load(DesktopEngineLibrary.resolve())
    }

    private val lifecycleMutex = Mutex()
    private val hashMutexes = ConcurrentHashMap<String, Mutex>()
    private val activeTorrentCounts = ConcurrentHashMap<String, Int>()
    private val torrentErrors = ConcurrentHashMap<String, String>()
    private val streamErrors = ConcurrentHashMap<String, String>()
    private val eventsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var engine: NuvioEngine? = null
    private var engineConfigKey: EngineConfigKey? = null
    private var eventsJob: Job? = null
    private var activeLeases = 0

    suspend fun openStream(item: DownloadItem): DesktopTorrentStreamSession = withContext(Dispatchers.IO) {
        val canonicalHash = normalizeP2pInfoHashOrNull(item.torrentInfoHash)
            ?: throw IllegalStateException("Torrent download is missing a valid info hash")

        P2pSettingsRepository.ensureLoaded()
        val settings = P2pSettingsRepository.uiState.value
        val desiredConfig = EngineConfigKey(
            uploadEnabled = settings.enableUpload,
            torrentProfile = settings.torrentProfile,
        )

        val hashMutex = hashMutexes.getOrPut(canonicalHash) { Mutex() }
        hashMutex.lock()

        var leasedEngine: NuvioEngine? = null
        var leaseRecorded = false
        var addedTorrentId: String? = null
        var preparedStreamId: String? = null

        try {
            val activeEngine = lifecycleMutex.withLock {
                val resolved = ensureEngineLocked(desiredConfig)
                activeLeases += 1
                activeTorrentCounts[canonicalHash] = (activeTorrentCounts[canonicalHash] ?: 0) + 1
                leaseRecorded = true
                leasedEngine = resolved
                resolved
            }

            ensureActive()
            val trackers = (item.torrentTrackers + DEFAULT_P2P_TRACKERS)
                .filter(String::isNotBlank)
                .distinct()
            val magnetUri = buildP2pMagnetUri(canonicalHash, trackers)
            torrentErrors.remove(canonicalHash)

            val torrentId = activeEngine.addMagnet(magnetUri)
            addedTorrentId = torrentId
            ensureActive()

            val stream = activeEngine.prepareStream(
                torrentId = torrentId,
                fileIndex = item.torrentFileIdx,
                filenameHint = item.torrentFilename,
            )
            preparedStreamId = stream.id
            streamErrors.remove(stream.id)
            ensureActive()

            val closed = AtomicBoolean(false)
            object : DesktopTorrentStreamSession {
                override val streamUrl: String = stream.url
                override val fileSize: Long? = stream.fileSize.takeIf { it > 0L }
                override val fileIndex: Int = stream.fileIndex

                override fun consumeError(): String? =
                    streamErrors.remove(stream.id) ?: torrentErrors.remove(torrentId)

                override suspend fun close() {
                    if (!closed.compareAndSet(false, true)) return
                    withContext(NonCancellable + Dispatchers.IO) {
                        try {
                            releaseSession(
                                canonicalHash = canonicalHash,
                                activeEngine = activeEngine,
                                torrentId = torrentId,
                                streamId = stream.id,
                            )
                        } finally {
                            hashMutex.unlock()
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    if (leaseRecorded && leasedEngine != null) {
                        releaseSession(
                            canonicalHash = canonicalHash,
                            activeEngine = leasedEngine!!,
                            torrentId = addedTorrentId,
                            streamId = preparedStreamId,
                        )
                    }
                } finally {
                    hashMutex.unlock()
                }
            }
            throw error
        }
    }

    suspend fun cleanupTorrentArtifactsIfUnused(
        infoHash: String?,
        allItems: List<DownloadItem>,
    ) {
        val canonicalHash = normalizeP2pInfoHashOrNull(infoHash) ?: return
        val stillNeeded = allItems.any { item ->
            item.status != DownloadStatus.Completed &&
                normalizeP2pInfoHashOrNull(item.torrentInfoHash) == canonicalHash
        }
        if (!stillNeeded) {
            cleanupTorrentArtifacts(canonicalHash)
        }
    }

    suspend fun cleanupTorrentArtifacts(infoHash: String): Unit = withContext(Dispatchers.IO) {
        val canonicalHash = normalizeP2pInfoHashOrNull(infoHash) ?: return@withContext
        lifecycleMutex.withLock {
            if (activeTorrentCounts.containsKey(canonicalHash)) return@withLock
            deleteTorrentCacheAndResume(canonicalHash)
            if (activeLeases == 0 && engine == null && activeTorrentCounts.isEmpty() && !hasSavedResumeStateLocked()) {
                payloadDirectory.deleteRecursively()
            }
        }
    }

    fun shutdown() {
        runBlocking(Dispatchers.IO) {
            lifecycleMutex.withLock {
                shutdownEngineLocked()
            }
        }
    }

    private suspend fun ensureEngineLocked(desiredConfig: EngineConfigKey): NuvioEngine {
        val current = engine
        if (current != null && (activeLeases > 0 || engineConfigKey == desiredConfig)) {
            return current
        }
        if (current != null) {
            shutdownEngineLocked()
        }

        check(stateDirectory.mkdirs() || stateDirectory.isDirectory) {
            "Could not create Nuvio downloads torrent state directory"
        }
        check(cacheDirectory.mkdirs() || cacheDirectory.isDirectory) {
            "Could not create Nuvio downloads torrent cache directory"
        }
        migrateNestedPayloadDirectory(cacheDirectory)
        if (activeTorrentCounts.isEmpty() && !hasSavedResumeStateLocked()) {
            payloadDirectory.deleteRecursively()
        }

        val created = runtime.create(
            buildNuvioEngineConfig(
                stateDirectory = stateDirectory,
                cacheDirectory = cacheDirectory,
                uploadEnabled = desiredConfig.uploadEnabled,
                torrentProfile = desiredConfig.torrentProfile,
                cacheSize = P2pCacheSize.NONE,
                memoryStorageCapacityBytes = MinP2pMemoryStorageBytes,
            ),
        )
        engine = created
        engineConfigKey = desiredConfig
        eventsJob = eventsScope.launch {
            created.events.collect { event ->
                when (event.type) {
                    NuvioEventType.TorrentError -> {
                        val message = event.message?.trim()?.takeIf { it.isNotEmpty() } ?: return@collect
                        event.torrentId?.let { torrentErrors[it] = message }
                    }
                    NuvioEventType.StreamStopped -> {
                        if (event.requestId != 0L) return@collect
                        val message = event.message?.trim()?.takeIf { it.isNotEmpty() } ?: return@collect
                        event.streamId?.let { streamErrors[it] = message }
                        event.torrentId?.let { torrentErrors[it] = message }
                    }
                    else -> Unit
                }
            }
        }
        return created
    }

    private suspend fun releaseSession(
        canonicalHash: String,
        activeEngine: NuvioEngine,
        torrentId: String?,
        streamId: String?,
    ) {
        if (streamId != null) {
            runCatching { activeEngine.stopStream(streamId) }
                .onFailure { log.w(it) { "Error stopping download torrent stream" } }
            streamErrors.remove(streamId)
        }
        if (torrentId != null) {
            runCatching { activeEngine.removeTorrent(torrentId) }
                .onFailure { log.w(it) { "Error removing download torrent" } }
            torrentErrors.remove(torrentId)
        }
        // Keep .resume and piece cache intact across pauses/retries; cleanupTorrentArtifacts
        // removes them when the download completes or is deleted.
        lifecycleMutex.withLock {
            val remainingForHash = (activeTorrentCounts[canonicalHash] ?: 1) - 1
            if (remainingForHash <= 0) {
                activeTorrentCounts.remove(canonicalHash)
            } else {
                activeTorrentCounts[canonicalHash] = remainingForHash
            }
            activeLeases = (activeLeases - 1).coerceAtLeast(0)
            if (activeLeases == 0) {
                shutdownEngineLocked()
            }
        }
    }

    private fun hasSavedResumeStateLocked(): Boolean =
        stateDirectory.listFiles()?.any { it.name.endsWith(".resume") } == true ||
            File(stateDirectory, "resume").listFiles()?.isNotEmpty() == true

    private suspend fun shutdownEngineLocked() {
        val current = engine ?: return
        eventsJob?.cancel()
        eventsJob = null
        engine = null
        engineConfigKey = null
        torrentErrors.clear()
        streamErrors.clear()
        runCatching { current.shutdown() }
            .onFailure { log.w(it) { "Error shutting down Nuvio downloads torrent engine" } }
    }

    private fun deleteTorrentCacheAndResume(canonicalHash: String) {
        runCatching { File(payloadDirectory, canonicalHash).deleteRecursively() }
        runCatching { File(stateDirectory, "$canonicalHash.resume").delete() }
        runCatching { File(stateDirectory, "resume/$canonicalHash.resume").delete() }
    }
}

internal suspend fun transferTorrentToTempFile(
    item: DownloadItem,
    destinationFile: File,
    tempFile: File,
    transferBlock: suspend (sourceUrl: String, sourceHeaders: Map<String, String>, knownTotalBytes: Long?) -> Long?,
): Long? {
    val session = DesktopTorrentDownloadEngine.openStream(item)
    return try {
        val knownSize = session.fileSize?.takeIf { it > 0L }
        if (knownSize != null) {
            if (tempFile.isFile && tempFile.length() > knownSize) {
                tempFile.delete()
            } else if (tempFile.isFile && tempFile.length() == knownSize && !destinationFile.exists()) {
                return knownSize
            }
        }
        transferBlock(session.streamUrl, emptyMap(), knownSize) ?: knownSize
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        val engineError = session.consumeError()?.takeIf { it.isNotBlank() }
        if (engineError != null && error is IOException) {
            throw IOException(engineError, error)
        }
        throw error
    } finally {
        withContext(NonCancellable + Dispatchers.IO) {
            session.close()
        }
    }
}
