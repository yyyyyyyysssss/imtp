package org.imtp.engine

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import okio.FileSystem
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.security.SecureRandom

private val secureRandom = SecureRandom()

actual fun createPlatformSqlDriverFactory(): SqlDriverFactory = object : SqlDriverFactory {
    override fun createDriver(dbPath: String): SqlDriver {
        ensureWritableSqliteTmpDir()
        val url = if (dbPath == ":memory:") {
            JdbcSqliteDriver.IN_MEMORY
        } else {
            "jdbc:sqlite:$dbPath"
        }
        return JdbcSqliteDriver(url)
    }

    private fun ensureWritableSqliteTmpDir() {
        val existing = System.getProperty("org.sqlite.tmpdir")
        if (!existing.isNullOrBlank()) return
        val tmp = System.getProperty("java.io.tmpdir")
        if (tmp.isNullOrBlank() || tmp.lowercase().startsWith("c:\\windows")) {
            val fallback = File(System.getProperty("user.home", "."), ".imtp/sqlite-tmp")
            fallback.mkdirs()
            System.setProperty("org.sqlite.tmpdir", fallback.absolutePath)
        }
    }
}

actual fun createPlatformHttpClient(engineOverride: HttpClientEngine?): HttpClient {
    return if (engineOverride != null) {
        HttpClient(engineOverride) {
            install(WebSockets)
            install(HttpTimeout) {
                requestTimeoutMillis = 30_000
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 30_000
            }
        }
    } else {
        HttpClient(CIO) {
            install(WebSockets)
            install(HttpTimeout) {
                requestTimeoutMillis = 30_000
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 30_000
            }
        }
    }
}

actual fun platformFileSystem(): FileSystem = FileSystem.SYSTEM

actual fun platformCurrentTimeMillis(): Long = System.currentTimeMillis()

actual fun platformRandomLong(): Long = secureRandom.nextLong()

actual fun platformMd5Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("MD5").digest(bytes)
    return digest.joinToString("") { b ->
        val v = b.toInt() and 0xFF
        val hi = "0123456789abcdef"[v ushr 4]
        val lo = "0123456789abcdef"[v and 0x0F]
        "$hi$lo"
    }
}

/**
 * JVM FileSource backed by RandomAccessFile for zero-copy ranged reads.
 */
class JvmFileSource(
    private val file: File,
    override val mime: String = "application/octet-stream",
) : FileSource {
    override val name: String get() = file.name
    override val size: Long get() = file.length()
    override val sourceRef: String get() = file.absolutePath

    override suspend fun readRange(offset: Long, length: Int): ByteArray {
        if (offset < 0L || length <= 0 || offset >= file.length()) return ByteArray(0)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            val toRead = minOf(length.toLong(), file.length() - offset).toInt()
            val buf = ByteArray(toRead)
            var total = 0
            while (total < toRead) {
                val n = raf.read(buf, total, toRead - total)
                if (n < 0) break
                total += n
            }
            return if (total == toRead) buf else buf.copyOf(total)
        }
    }
}
