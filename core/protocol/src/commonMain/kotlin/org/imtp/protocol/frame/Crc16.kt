package org.imtp.protocol.frame

/**
 * CRC-16-CCITT (poly = 0x1021, init = 0xFFFF).
 * Empty payload returns 0, matching Java CRC16Util byte-for-byte.
 */
object Crc16 {
    private const val POLY = 0x1021
    private const val INITIAL_VALUE = 0xFFFF

    fun calculate(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Short {
        if (length <= 0) return 0
        require(offset >= 0 && offset + length <= data.size) {
            "Invalid range: offset=$offset, length=$length, size=${data.size}"
        }
        var crc = INITIAL_VALUE
        for (i in offset until offset + length) {
            crc = update(crc, data[i])
        }
        return crc.toShort()
    }

    private fun update(currentCrc: Int, b: Byte): Int {
        var crc = currentCrc xor ((b.toInt() shl 8) and 0xFFFF)
        repeat(8) {
            crc = if ((crc and 0x8000) != 0) {
                (crc shl 1) xor POLY
            } else {
                crc shl 1
            }
            crc = crc and 0xFFFF
        }
        return crc
    }
}
