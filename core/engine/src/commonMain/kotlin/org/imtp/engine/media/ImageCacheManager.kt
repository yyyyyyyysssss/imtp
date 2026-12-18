package org.imtp.engine.media

import io.ktor.client.statement.readRawBytes
import io.ktor.http.contentType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.Path
import okio.Path.Companion.toPath
import org.imtp.engine.ImageBucket
import org.imtp.engine.ImtpLogger
import org.imtp.engine.NoopImtpLogger
import org.imtp.engine.ResolvedImage
import org.imtp.engine.http.ImtpApiClient
import org.imtp.engine.platformCurrentTimeMillis
import org.imtp.engine.platformFileSystem
import org.imtp.engine.platformMd5Hex
import org.imtp.engine.storage.ChatRepository
import org.imtp.engine.storage.MediaCacheRecord

/**
 * 3-tier Image & Avatar Cache Manager:
 * 1. In-memory LRU byte cache per (url, bucket) (128px avatar / 320px thumbnail / original)
 * 2. Negative cache for failed/404 URLs (TTL 5 min)
 * 3. Disk original file cache with magic-byte extension detection (.jpg/.png/.webp/.gif/.bmp),
 *    atomic write, and in-flight concurrent request deduplication
 */
class ImageCacheManager(
    private val cacheRootDirProvider: () -> String,
    private val repository: ChatRepository,
    private val apiClient: ImtpApiClient,
    private val maxMemoryBytes: Long = 32L * 1024L * 1024L,
    private val negativeTtlMs: Long = 5L * 60_000L,
    private val clockMs: () -> Long = { platformCurrentTimeMillis() },
    private val logger: ImtpLogger = NoopImtpLogger,
) {
    private val mutex = Mutex()
    private val memoryCache = LinkedHashMap<String, ByteArray>()
    private var currentMemoryBytes: Long = 0L
    private val negativeCache = mutableMapOf<String, Long>()
    private val inflight = mutableMapOf<String, CompletableDeferred<ResolvedImage>>()

    suspend fun resolveImage(url: String, bucket: ImageBucket = ImageBucket.THUMBNAIL_320): ResolvedImage {
        val baseKey = cacheKeyFor(url)
        val memKey = "$baseKey:${bucket.name}"
        val now = clockMs()

        // 1. Check negative cache & memory cache
        mutex.withLock {
            val failedUntil = negativeCache[baseKey]
            if (failedUntil != null && now < failedUntil) {
                throw IllegalStateException("Image URL temporarily in negative cache")
            }
            if (failedUntil != null) negativeCache.remove(baseKey)

            val memHit = memoryCache.remove(memKey)
            if (memHit != null) {
                memoryCache[memKey] = memHit
                val diskRecord = repository.getMediaCache(baseKey)
                if (diskRecord != null) {
                    val fullPath = resolveCachePath(diskRecord.localRelPath)
                    if (platformFileSystem().exists(fullPath)) {
                        return ResolvedImage(
                            cacheKey = baseKey,
                            localPath = fullPath.toString(),
                            mime = diskRecord.mime,
                            sizeBytes = diskRecord.sizeBytes,
                            fromMemory = true,
                        )
                    }
                }
            }
        }

        // 2. Check disk original cache (shared across thumbnail & original preview -> 0 duplicate download)
        val existingDisk = repository.getMediaCache(baseKey)
        if (existingDisk != null) {
            val fullPath = resolveCachePath(existingDisk.localRelPath)
            val fs = platformFileSystem()
            if (fs.exists(fullPath)) {
                repository.touchMediaCache(baseKey)
                val bytes = fs.read(fullPath) { readByteArray() }
                putMemory(memKey, bytes)
                return ResolvedImage(
                    cacheKey = baseKey,
                    localPath = fullPath.toString(),
                    mime = existingDisk.mime,
                    sizeBytes = existingDisk.sizeBytes,
                    fromMemory = false,
                )
            }
        }

        // 3. In-flight deduplication
        var isOwner = false
        val deferred = mutex.withLock {
            inflight[baseKey] ?: CompletableDeferred<ResolvedImage>().also {
                inflight[baseKey] = it
                isOwner = true
            }
        }
        if (!isOwner) {
            return deferred.await()
        }

        return try {
            val resp = apiClient.downloadBytes(url)
            if (resp.status.value !in 200..299) {
                throw IllegalStateException("Image download HTTP ${resp.status.value}")
            }
            val bytes = resp.readRawBytes()
            if (bytes.isEmpty()) {
                throw IllegalStateException("Image download returned empty payload")
            }
            val detected = detectImageType(bytes, resp.contentType()?.toString())
            val relPath = "images/$baseKey.${detected.extension}"
            val fullPath = resolveCachePath(relPath)
            val fs = platformFileSystem()
            fullPath.parent?.let { fs.createDirectories(it) }

            val tmpPath = "${fullPath}.tmp".toPath()
            fs.write(tmpPath) { write(bytes) }
            atomicReplace(tmpPath, fullPath)

            val ts = clockMs()
            repository.upsertMediaCache(
                MediaCacheRecord(
                    cacheKey = baseKey,
                    remoteUrl = url,
                    mediaKind = "IMAGE",
                    localRelPath = relPath,
                    sizeBytes = bytes.size.toLong(),
                    mime = detected.mime,
                    lastAccessedAt = ts,
                    createdAt = ts,
                ),
            )
            putMemory(memKey, bytes)

            val resolved = ResolvedImage(
                cacheKey = baseKey,
                localPath = fullPath.toString(),
                mime = detected.mime,
                sizeBytes = bytes.size.toLong(),
                fromMemory = false,
            )
            deferred.complete(resolved)
            resolved
        } catch (e: Throwable) {
            mutex.withLock {
                negativeCache[baseKey] = clockMs() + negativeTtlMs
            }
            logger.warn("ImageCache", "Failed to download image cacheKey=$baseKey", e)
            deferred.completeExceptionally(e)
            throw e
        } finally {
            mutex.withLock { inflight.remove(baseKey) }
        }
    }

    suspend fun getCachedFile(url: String): String? {
        val baseKey = cacheKeyFor(url)
        val rec = repository.getMediaCache(baseKey) ?: return null
        val fullPath = resolveCachePath(rec.localRelPath)
        return if (platformFileSystem().exists(fullPath)) fullPath.toString() else null
    }

    suspend fun clearMemoryCache() = mutex.withLock {
        memoryCache.clear()
        negativeCache.clear()
        currentMemoryBytes = 0L
    }

    private suspend fun putMemory(key: String, bytes: ByteArray) = mutex.withLock {
        if (bytes.size.toLong() > maxMemoryBytes / 2) return@withLock
        memoryCache.remove(key)?.let { currentMemoryBytes -= it.size }
        memoryCache[key] = bytes
        currentMemoryBytes += bytes.size
        val iterator = memoryCache.entries.iterator()
        while (currentMemoryBytes > maxMemoryBytes && iterator.hasNext()) {
            val eldest = iterator.next()
            currentMemoryBytes -= eldest.value.size
            iterator.remove()
        }
    }

    private fun resolveCachePath(relPath: String): Path =
        "${cacheRootDirProvider().trimEnd('/', '\\')}/$relPath".toPath()

    private fun cacheKeyFor(url: String): String =
        platformMd5Hex(url.encodeToByteArray())

    private fun atomicReplace(src: Path, dst: Path) {
        val fs = platformFileSystem()
        try {
            fs.atomicMove(src, dst)
        } catch (_: Throwable) {
            runCatching { fs.delete(dst) }
            fs.copy(src, dst)
            runCatching { fs.delete(src) }
        }
    }

    data class DetectedImage(val extension: String, val mime: String)

    companion object {
        fun detectImageType(bytes: ByteArray, headerMime: String? = null): DetectedImage {
            if (bytes.size >= 3 &&
                bytes[0] == 0xFF.toByte() &&
                bytes[1] == 0xD8.toByte() &&
                bytes[2] == 0xFF.toByte()
            ) {
                return DetectedImage("jpg", "image/jpeg")
            }
            if (bytes.size >= 8 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte()
            ) {
                return DetectedImage("png", "image/png")
            }
            if (bytes.size >= 12 &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte() &&
                bytes[8] == 'W'.code.toByte() &&
                bytes[9] == 'E'.code.toByte() &&
                bytes[10] == 'B'.code.toByte() &&
                bytes[11] == 'P'.code.toByte()
            ) {
                return DetectedImage("webp", "image/webp")
            }
            if (bytes.size >= 6 &&
                bytes[0] == 'G'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == '8'.code.toByte()
            ) {
                return DetectedImage("gif", "image/gif")
            }
            if (bytes.size >= 2 &&
                bytes[0] == 'B'.code.toByte() &&
                bytes[1] == 'M'.code.toByte()
            ) {
                return DetectedImage("bmp", "image/bmp")
            }
            return DetectedImage("bin", headerMime ?: "application/octet-stream")
        }
    }
}
