package org.imtp.engine.jvm

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.imtp.engine.MediaCacheService
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Ultra-thin loopback 127.0.0.1 HTTP Range bridge for JVM media players (e.g. JavaFX MediaPlayer)
 * that cannot inject Bearer headers directly. Serves strictly whitelisted tokens backed by
 * [MediaCacheService.openProgressiveMedia].
 */
class LocalMediaHttpBridge(
    private val mediaService: MediaCacheService,
) : AutoCloseable {

    private val tokenToUrl = ConcurrentHashMap<String, String>()
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "imtp-local-media-bridge").apply { isDaemon = true }
    }
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/media") { exchange -> handleRequest(exchange) }
        executor = this@LocalMediaHttpBridge.executor
        start()
    }

    val port: Int get() = server.address.port

    fun registerUrl(remoteUrl: String): String {
        val token = UUID.randomUUID().toString().replace("-", "")
        tokenToUrl[token] = remoteUrl
        return "http://127.0.0.1:$port/media?token=$token"
    }

    private fun handleRequest(exchange: HttpExchange) {
        try {
            val query = exchange.requestURI.rawQuery.orEmpty()
            val token = query.split('&')
                .mapNotNull { part ->
                    val kv = part.split('=', limit = 2)
                    if (kv.size == 2 && kv[0] == "token") kv[1] else null
                }
                .firstOrNull()
            val remoteUrl = token?.let { tokenToUrl[it] }
            if (remoteUrl == null) {
                exchange.sendResponseHeaders(403, -1)
                return
            }

            val handle = runBlocking { mediaService.openProgressiveMedia(remoteUrl) }
            try {
                val rangeHeader = exchange.requestHeaders.getFirst("Range")
                val chunkSize = 64 * 1024

                // Wait briefly for upstream Content-Length if not yet populated, or probe first chunk
                val initialProbeStart = parseRangeStart(rangeHeader)
                val firstChunk = runBlocking { handle.read(initialProbeStart, chunkSize) }
                val totalLen = handle.totalLength
                val (start, endInclusive) = parseRange(rangeHeader, totalLen)

                if (rangeHeader != null && totalLen > 0) {
                    val contentLen = (endInclusive - start + 1).coerceAtLeast(0L)
                    exchange.responseHeaders.add("Accept-Ranges", "bytes")
                    exchange.responseHeaders.add("Content-Range", "bytes $start-$endInclusive/$totalLen")
                    exchange.sendResponseHeaders(206, contentLen)
                } else {
                    exchange.responseHeaders.add("Accept-Ranges", "bytes")
                    exchange.sendResponseHeaders(200, if (totalLen > 0) totalLen else 0L)
                }

                exchange.responseBody.use { out ->
                    var offset = start
                    if (firstChunk.isNotEmpty() && start == initialProbeStart) {
                        val firstWriteLen = if (totalLen > 0) {
                            minOf(firstChunk.size.toLong(), (endInclusive - offset + 1).coerceAtLeast(0L)).toInt()
                        } else {
                            firstChunk.size
                        }
                        if (firstWriteLen > 0) {
                            out.write(firstChunk, 0, firstWriteLen)
                            offset += firstWriteLen
                        }
                    }
                    while (totalLen <= 0 || offset <= endInclusive) {
                        val toRead = if (totalLen > 0) {
                            minOf(chunkSize.toLong(), endInclusive - offset + 1).toInt()
                        } else {
                            chunkSize
                        }
                        if (toRead <= 0) break
                        val bytes = runBlocking { handle.read(offset, toRead) }
                        if (bytes.isEmpty()) break
                        out.write(bytes)
                        offset += bytes.size
                    }
                    out.flush()
                }
            } finally {
                handle.close()
            }
        } catch (_: Throwable) {
            runCatching { exchange.sendResponseHeaders(500, -1) }
        } finally {
            exchange.close()
        }
    }

    private fun parseRangeStart(rangeHeader: String?): Long {
        if (rangeHeader == null || !rangeHeader.startsWith("bytes=")) return 0L
        val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
        return spec.substringBefore('-').toLongOrNull() ?: 0L
    }

    private fun parseRange(rangeHeader: String?, totalLen: Long): Pair<Long, Long> {
        if (rangeHeader == null || !rangeHeader.startsWith("bytes=")) {
            return 0L to if (totalLen > 0) totalLen - 1 else Long.MAX_VALUE - 1
        }
        val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
        val parts = spec.split('-', limit = 2)
        val start = parts[0].toLongOrNull() ?: 0L
        val end = parts.getOrNull(1)?.toLongOrNull()
            ?: if (totalLen > 0) totalLen - 1 else start + 256 * 1024 - 1
        return start to if (totalLen > 0) end.coerceAtMost(totalLen - 1) else end
    }

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
        tokenToUrl.clear()
    }
}
