package org.imtp.engine

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import okio.ByteString.Companion.toByteString
import okio.FileSystem
import org.imtp.engine.storage.db.ImtpDatabase
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970
import kotlin.random.Random

actual fun createPlatformSqlDriverFactory(): SqlDriverFactory = object : SqlDriverFactory {
    override fun createDriver(dbPath: String): SqlDriver {
        return NativeSqliteDriver(ImtpDatabase.Schema, dbPath)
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
        HttpClient(Darwin) {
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

actual fun platformCurrentTimeMillis(): Long =
    (NSDate().timeIntervalSince1970 * 1000.0).toLong()

actual fun platformRandomLong(): Long = Random.Default.nextLong()

actual fun platformMd5Hex(bytes: ByteArray): String = bytes.toByteString().md5().hex()
