package org.imtp.engine.media

import okio.Path.Companion.toPath
import org.imtp.engine.ImtpLogger
import org.imtp.engine.NoopImtpLogger
import org.imtp.engine.platformFileSystem
import org.imtp.engine.storage.ChatRepository

/**
 * Manages disk cache usage accounting, full clear, and LRU pruning to 85% watermark.
 */
class DiskCacheLruPruner(
    private val cacheRootDirProvider: () -> String,
    private val maxCacheSizeMbProvider: () -> Long,
    private val repository: ChatRepository,
    private val logger: ImtpLogger = NoopImtpLogger,
) {
    suspend fun calculateDiskCacheBytes(): Long = repository.getTotalMediaCacheBytes()

    suspend fun clearDiskCache() {
        val entries = repository.getAllMediaCacheLru()
        val fs = platformFileSystem()
        val root = cacheRootDirProvider().trimEnd('/', '\\')
        for (entry in entries) {
            runCatching { fs.delete("$root/${entry.localRelPath}".toPath()) }
        }
        repository.clearMediaCacheIndex()
    }

    /**
     * Prunes least-recently-used entries down to 85% of maxCacheSizeMb when usage exceeds limit.
     * Returns total bytes reclaimed.
     */
    suspend fun pruneIfNeeded(): Long {
        val limitBytes = (maxCacheSizeMbProvider().coerceAtLeast(1L)) * 1024L * 1024L
        val currentBytes = repository.getTotalMediaCacheBytes()
        if (currentBytes <= limitBytes) return 0L

        val targetBytes = (limitBytes * 85L) / 100L
        var remaining = currentBytes
        var reclaimed = 0L
        val root = cacheRootDirProvider().trimEnd('/', '\\')
        val fs = platformFileSystem()

        for (entry in repository.getAllMediaCacheLru()) {
            if (remaining <= targetBytes) break
            runCatching { fs.delete("$root/${entry.localRelPath}".toPath()) }
            repository.deleteMediaCache(entry.cacheKey)
            remaining -= entry.sizeBytes
            reclaimed += entry.sizeBytes
        }
        logger.info("DiskCache", "LRU pruned $reclaimed bytes (remaining=$remaining, limit=$limitBytes)")
        return reclaimed
    }
}
