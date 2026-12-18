package org.imtp.engine.media

import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.readRawBytes
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.Path
import okio.Path.Companion.toPath
import org.imtp.engine.ImtpLogger
import org.imtp.engine.NoopImtpLogger
import org.imtp.engine.ProgressiveMediaHandle
import org.imtp.engine.http.ImtpApiClient
import org.imtp.engine.platformCurrentTimeMillis
import org.imtp.engine.platformFileSystem
import org.imtp.engine.platformMd5Hex
import org.imtp.engine.storage.ChatRepository
import org.imtp.engine.storage.MediaCacheRecord
import kotlin.concurrent.Volatile

/**
 * Single-Stream Progressive Media Cache Engine (Audio / Video):
 * - Instant local hit when already committed on disk (<= 150 MiB)
 * - Single upstream sequential GET into .part file shared across concurrent readers (zero double bandwidth)
 * - Automatic upstream Range passthrough when reader seeks > 64 KiB ahead of current download frontier
 *   (e.g., MP4 moov atom at tail or user timeline scrub) without stalling primary download
 * - Windows-safe lock-free commit: atomic move when activeReaders == 0, else copy-temp-rename fallback
 *   so next open hits local disk immediately while active readers keep reading safely until close
 */
class ProgressiveMediaCache(
    private val scope: CoroutineScope,
    private val cacheRootDirProvider: () -> String,
    private val repository: ChatRepository,
    private val apiClient: ImtpApiClient,
    private val maxCacheableFileBytes: Long = 150L * 1024L * 1024L,
    private val seekPassthroughThresholdBytes: Long = 64L * 1024L,
    private val clockMs: () -> Long = { platformCurrentTimeMillis() },
    private val logger: ImtpLogger = NoopImtpLogger,
) {
    private val sessionsMutex = Mutex()
    private val activeSessions = mutableMapOf<String, DownloadSession>()

    suspend fun open(url: String, mediaKind: String = "VIDEO"): ProgressiveMediaHandle {
        val key = platformMd5Hex(url.encodeToByteArray())
        val fs = platformFileSystem()

        // 1. Instant local disk hit
        val cached = repository.getMediaCache(key)
        if (cached != null) {
            val path = resolveCachePath(cached.localRelPath)
            if (fs.exists(path)) {
                repository.touchMediaCache(key)
                return LocalFileMediaHandle(
                    cacheKey = key,
                    remoteUrl = url,
                    path = path,
                    totalLength = cached.sizeBytes,
                )
            }
        }

        // 2. Join or start single shared progressive download session
        val session = sessionsMutex.withLock {
            activeSessions[key] ?: DownloadSession(
                cacheKey = key,
                remoteUrl = url,
                mediaKind = mediaKind,
            ).also {
                activeSessions[key] = it
                it.start()
            }
        }
        return session.attachReader()
    }

    suspend fun getCachedFile(url: String): String? {
        val key = platformMd5Hex(url.encodeToByteArray())
        val rec = repository.getMediaCache(key) ?: return null
        val path = resolveCachePath(rec.localRelPath)
        return if (platformFileSystem().exists(path)) path.toString() else null
    }

    suspend fun shutdown() {
        val all = sessionsMutex.withLock {
            val list = activeSessions.values.toList()
            activeSessions.clear()
            list
        }
        all.forEach { it.cancel() }
    }

    private fun resolveCachePath(relPath: String): Path =
        "${cacheRootDirProvider().trimEnd('/', '\\')}/$relPath".toPath()

    private inner class DownloadSession(
        val cacheKey: String,
        val remoteUrl: String,
        val mediaKind: String,
    ) {
        private val lock = Mutex()
        private val relDir = "media"
        private val partPath: Path = resolveCachePath("$relDir/$cacheKey.part")
        private var finalRelPath: String = "$relDir/$cacheKey.bin"
        private var finalPath: Path = resolveCachePath(finalRelPath)
        private var downloadJob: Job? = null

        @Volatile
        var totalLength: Long = -1L
            private set

        @Volatile
        var downloadedBytes: Long = 0L
            private set

        @Volatile
        var isComplete: Boolean = false
            private set

        @Volatile
        var committedPath: Path? = null
            private set

        @Volatile
        var failure: Throwable? = null
            private set

        private var activeReaders: Int = 0
        private var detectedMime: String? = null

        fun start() {
            downloadJob = scope.launch {
                val fs = platformFileSystem()
                partPath.parent?.let { fs.createDirectories(it) }
                try {
                    val resp = apiClient.downloadBytes(remoteUrl)
                    if (resp.status.value !in 200..299) {
                        throw IllegalStateException("Media GET HTTP ${resp.status.value}")
                    }
                    totalLength = resp.contentLength() ?: -1L
                    detectedMime = resp.contentType()?.toString()
                    val ext = guessExtension(remoteUrl, detectedMime)
                    finalRelPath = "$relDir/$cacheKey.$ext"
                    finalPath = resolveCachePath(finalRelPath)

                    val channel = resp.bodyAsChannel()
                    val handle = fs.openReadWrite(partPath, mustCreate = false, mustExist = false)
                    try {
                        handle.resize(0L)
                        val buf = ByteArray(32 * 1024)
                        var offset = 0L
                        while (true) {
                            val n = channel.readAvailable(buf, 0, buf.size)
                            if (n < 0) break
                            if (n == 0) continue
                            handle.write(offset, buf, 0, n)
                            offset += n
                            downloadedBytes = offset
                        }
                        handle.flush()
                    } finally {
                        handle.close()
                    }
                    if (totalLength < 0L) {
                        totalLength = downloadedBytes
                    }
                    isComplete = true
                    commitCacheFile()
                } catch (e: Throwable) {
                    failure = e
                    logger.warn("ProgressiveMedia", "Download failed for key=$cacheKey", e)
                }
            }
        }

        suspend fun attachReader(): ProgressiveMediaHandle {
            lock.withLock { activeReaders++ }
            return SessionReaderHandle(this)
        }

        suspend fun detachReader() {
            var shouldCleanPart = false
            var shouldRemoveSession = false
            lock.withLock {
                activeReaders = (activeReaders - 1).coerceAtLeast(0)
                if (activeReaders == 0 && (isComplete || failure != null)) {
                    shouldCleanPart = true
                    shouldRemoveSession = true
                }
            }
            if (shouldCleanPart) {
                runCatching { platformFileSystem().delete(partPath) }
            }
            if (shouldRemoveSession) {
                sessionsMutex.withLock {
                    if (activeSessions[cacheKey] === this) {
                        activeSessions.remove(cacheKey)
                    }
                }
            }
        }

        suspend fun read(offset: Long, length: Int): ByteArray {
            if (offset < 0L || length <= 0) return ByteArray(0)

            // If already committed to final file, read directly from final disk file
            committedPath?.let { path ->
                return readFromFile(path, offset, length)
            }

            // If requested offset is > 64 KiB ahead of current download frontier, bypass via upstream Range GET
            if (!isComplete && offset > downloadedBytes + seekPassthroughThresholdBytes) {
                val endInclusive = offset + length - 1
                val resp = apiClient.downloadBytes(remoteUrl, rangeHeader = "bytes=$offset-$endInclusive")
                if (resp.status.value in 200..299) {
                    val bytes = resp.readRawBytes()
                    // If server returned 200 full body instead of 206, slice safely
                    return if (resp.status.value == 206) {
                        bytes
                    } else if (offset < bytes.size) {
                        val end = (offset + length).coerceAtMost(bytes.size.toLong()).toInt()
                        bytes.copyOfRange(offset.toInt(), end)
                    } else {
                        ByteArray(0)
                    }
                }
            }

            // Wait for download frontier to reach at least offset + 1 (or completion/failure)
            val targetNeed = offset + length
            var waitedMs = 0L
            while (!isComplete && failure == null && downloadedBytes < targetNeed && waitedMs < 30_000L) {
                if (downloadedBytes > offset) {
                    // Partial data available right now -> return immediately for smooth playback
                    break
                }
                delay(20L)
                waitedMs += 20L
            }

            failure?.let { err ->
                if (downloadedBytes <= offset) throw err
            }

            val sourcePath = committedPath ?: partPath
            return readFromFile(sourcePath, offset, length)
        }

        private suspend fun commitCacheFile() {
            if (downloadedBytes <= 0L || downloadedBytes > maxCacheableFileBytes) return
            val fs = platformFileSystem()
            val readers = lock.withLock { activeReaders }
            if (readers == 0) {
                try {
                    fs.atomicMove(partPath, finalPath)
                } catch (_: Throwable) {
                    copyCommitFallback(fs)
                    runCatching { fs.delete(partPath) }
                }
            } else {
                // Active readers still hold handles (Windows lock-safe): copy to temp & atomic rename
                copyCommitFallback(fs)
            }
            committedPath = finalPath

            val now = clockMs()
            repository.upsertMediaCache(
                MediaCacheRecord(
                    cacheKey = cacheKey,
                    remoteUrl = remoteUrl,
                    mediaKind = mediaKind,
                    localRelPath = finalRelPath,
                    sizeBytes = downloadedBytes,
                    mime = detectedMime,
                    lastAccessedAt = now,
                    createdAt = now,
                ),
            )

            val shouldRemove = lock.withLock { activeReaders == 0 }
            if (shouldRemove) {
                sessionsMutex.withLock {
                    if (activeSessions[cacheKey] === this) {
                        activeSessions.remove(cacheKey)
                    }
                }
            }
        }

        private fun copyCommitFallback(fs: okio.FileSystem) {
            val tmp = "${finalPath}.commit.tmp".toPath()
            fs.copy(partPath, tmp)
            try {
                fs.atomicMove(tmp, finalPath)
            } catch (_: Throwable) {
                runCatching { fs.delete(finalPath) }
                fs.copy(tmp, finalPath)
                runCatching { fs.delete(tmp) }
            }
        }

        fun cancel() {
            downloadJob?.cancel()
        }

        private inner class SessionReaderHandle(
            private val owner: DownloadSession,
        ) : ProgressiveMediaHandle {
            private var closed = false
            override val cacheKey: String get() = owner.cacheKey
            override val remoteUrl: String get() = owner.remoteUrl
            override val totalLength: Long get() = owner.totalLength
            override val downloadedBytes: Long get() = owner.downloadedBytes
            override val progress: Float
                get() {
                    if (owner.isComplete) return 1f
                    val total = owner.totalLength
                    return if (total > 0L) (owner.downloadedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                }
            override val isComplete: Boolean get() = owner.isComplete
            override val localFilePath: String? get() = owner.committedPath?.toString()

            override suspend fun read(offset: Long, length: Int): ByteArray {
                check(!closed) { "ProgressiveMediaHandle is closed" }
                return owner.read(offset, length)
            }

            override fun close() {
                if (closed) return
                closed = true
                scope.launch { owner.detachReader() }
            }
        }
    }

    private class LocalFileMediaHandle(
        override val cacheKey: String,
        override val remoteUrl: String,
        private val path: Path,
        override val totalLength: Long,
    ) : ProgressiveMediaHandle {
        override val downloadedBytes: Long get() = totalLength
        override val progress: Float get() = 1f
        override val isComplete: Boolean get() = true
        override val localFilePath: String get() = path.toString()

        override suspend fun read(offset: Long, length: Int): ByteArray = readFromFile(path, offset, length)
        override fun close() = Unit
    }

    companion object {
        private fun readFromFile(path: Path, offset: Long, length: Int): ByteArray {
            val fs = platformFileSystem()
            if (!fs.exists(path) || offset < 0L || length <= 0) return ByteArray(0)
            val handle = fs.openReadOnly(path)
            return try {
                val fileSize = handle.size()
                if (offset >= fileSize) return ByteArray(0)
                val toRead = minOf(length.toLong(), fileSize - offset).toInt()
                val buf = ByteArray(toRead)
                val n = handle.read(offset, buf, 0, toRead)
                if (n <= 0) ByteArray(0) else if (n == toRead) buf else buf.copyOf(n)
            } finally {
                handle.close()
            }
        }

        private fun guessExtension(url: String, mime: String?): String {
            val cleanUrl = url.substringBefore('?').lowercase()
            return when {
                mime?.contains("mp4") == true || cleanUrl.endsWith(".mp4") -> "mp4"
                mime?.contains("webm") == true || cleanUrl.endsWith(".webm") -> "webm"
                mime?.contains("mpeg") == true || cleanUrl.endsWith(".mp3") -> "mp3"
                mime?.contains("ogg") == true || cleanUrl.endsWith(".ogg") -> "ogg"
                mime?.contains("wav") == true || cleanUrl.endsWith(".wav") -> "wav"
                mime?.contains("aac") == true || cleanUrl.endsWith(".m4a") -> "m4a"
                else -> "bin"
            }
        }
    }
}
