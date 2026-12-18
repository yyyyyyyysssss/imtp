package org.imtp.engine

import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import okio.FileSystem

interface SqlDriverFactory {
    fun createDriver(dbPath: String): SqlDriver
}

expect fun createPlatformSqlDriverFactory(): SqlDriverFactory

expect fun createPlatformHttpClient(engineOverride: HttpClientEngine? = null): HttpClient

expect fun platformFileSystem(): FileSystem

expect fun platformCurrentTimeMillis(): Long

expect fun platformRandomLong(): Long

expect fun platformMd5Hex(bytes: ByteArray): String
