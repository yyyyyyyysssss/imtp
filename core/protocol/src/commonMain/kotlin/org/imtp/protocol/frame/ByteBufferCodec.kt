package org.imtp.protocol.frame

/**
 * Exception thrown when binary frame header, length, CRC, or payload violates the IMTP protocol.
 */
class CorruptedFrameException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Pure-Kotlin Big-Endian binary writer for KMP commonMain.
 */
class ByteWriter(initialCapacity: Int = 64) {
    private var buf = ByteArray(initialCapacity.coerceAtLeast(16))
    var size: Int = 0
        private set

    private fun ensureCapacity(additional: Int) {
        val needed = size + additional
        if (needed <= buf.size) return
        var newCap = buf.size * 2
        while (newCap < needed) newCap *= 2
        buf = buf.copyOf(newCap)
    }

    fun writeByte(value: Byte) {
        ensureCapacity(1)
        buf[size++] = value
    }

    fun writeShort(value: Short) {
        ensureCapacity(2)
        val v = value.toInt()
        buf[size++] = (v ushr 8).toByte()
        buf[size++] = v.toByte()
    }

    fun writeInt(value: Int) {
        ensureCapacity(4)
        buf[size++] = (value ushr 24).toByte()
        buf[size++] = (value ushr 16).toByte()
        buf[size++] = (value ushr 8).toByte()
        buf[size++] = value.toByte()
    }

    fun setIntAt(index: Int, value: Int) {
        require(index >= 0 && index + 4 <= size) { "Index out of bounds: $index" }
        buf[index] = (value ushr 24).toByte()
        buf[index + 1] = (value ushr 16).toByte()
        buf[index + 2] = (value ushr 8).toByte()
        buf[index + 3] = value.toByte()
    }

    fun writeLong(value: Long) {
        ensureCapacity(8)
        buf[size++] = (value ushr 56).toByte()
        buf[size++] = (value ushr 48).toByte()
        buf[size++] = (value ushr 40).toByte()
        buf[size++] = (value ushr 32).toByte()
        buf[size++] = (value ushr 24).toByte()
        buf[size++] = (value ushr 16).toByte()
        buf[size++] = (value ushr 8).toByte()
        buf[size++] = value.toByte()
    }

    fun writeBytes(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        if (length <= 0) return
        ensureCapacity(length)
        bytes.copyInto(buf, destinationOffset = size, startIndex = offset, endIndex = offset + length)
        size += length
    }

    fun toByteArray(): ByteArray = buf.copyOf(size)

    internal fun rawBuffer(): ByteArray = buf
}

/**
 * Pure-Kotlin Big-Endian binary reader with bounds validation.
 */
class ByteReader(
    private val data: ByteArray,
    startOffset: Int = 0,
    private val endOffset: Int = data.size,
) {
    var position: Int = startOffset
        private set

    val remaining: Int get() = endOffset - position

    fun readByte(): Byte {
        checkRemaining(1)
        return data[position++]
    }

    fun readShort(): Short {
        checkRemaining(2)
        val b0 = data[position++].toInt() and 0xFF
        val b1 = data[position++].toInt() and 0xFF
        return ((b0 shl 8) or b1).toShort()
    }

    fun readInt(): Int {
        checkRemaining(4)
        val b0 = data[position++].toInt() and 0xFF
        val b1 = data[position++].toInt() and 0xFF
        val b2 = data[position++].toInt() and 0xFF
        val b3 = data[position++].toInt() and 0xFF
        return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    fun readLong(): Long {
        checkRemaining(8)
        var result = 0L
        repeat(8) {
            result = (result shl 8) or (data[position++].toLong() and 0xFFL)
        }
        return result
    }

    fun readBytes(length: Int): ByteArray {
        if (length < 0 || length > remaining) {
            throw CorruptedFrameException("Invalid byte length $length, remaining=$remaining")
        }
        if (length == 0) return ByteArray(0)
        val out = data.copyOfRange(position, position + length)
        position += length
        return out
    }

    fun readUtf8(length: Int): String {
        if (length == 0) return ""
        return readBytes(length).decodeToString()
    }

    private fun checkRemaining(needed: Int) {
        if (remaining < needed) {
            throw CorruptedFrameException("Unexpected EOF: needed $needed bytes, remaining=$remaining")
        }
    }
}
