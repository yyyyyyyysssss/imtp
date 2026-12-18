package org.imtp.engine.util

import org.imtp.engine.platformCurrentTimeMillis
import org.imtp.engine.platformRandomLong
import kotlin.concurrent.Volatile

/**
 * Generates positive 63-bit monotonic-ish unique IDs for ackId (client_msg_id) and localId.
 * Layout: 41-bit timestamp delta + 22-bit random/sequence bits, always strictly > 0.
 */
object IdGenerator {
    private const val EPOCH_MS = 1704067200000L // 2024-01-01T00:00:00Z

    @Volatile
    private var lastId: Long = 0L

    fun nextId(): Long {
        val ts = (platformCurrentTimeMillis() - EPOCH_MS).coerceAtLeast(1L)
        val rand = platformRandomLong() and 0x3FFFFFL
        var candidate = ((ts shl 22) or rand) and Long.MAX_VALUE
        if (candidate <= 0L) candidate = 1L
        val prev = lastId
        if (candidate <= prev) {
            candidate = (prev + 1L) and Long.MAX_VALUE
            if (candidate <= 0L) candidate = 1L
        }
        lastId = candidate
        return candidate
    }
}
