package org.imtp.protocol.frame

import org.imtp.protocol.enums.CodecType
import org.imtp.protocol.enums.Command
import org.imtp.protocol.enums.ProtocolVersion

/**
 * 24-byte fixed binary protocol header:
 * magic(1B=0xDF) | ver(1B) | sender(8B) | receiver(8B) | reserved(1B) | cmd(1B) | length(4B)
 */
data class ImtpHeader(
    val magic: Byte = MAGIC,
    val ver: ProtocolVersion = ProtocolVersion.VER1,
    val sender: Long = 0L,
    val receiver: Long = 0L,
    val cmd: Command,
    val length: Int = 0,
    val groupFlag: Boolean = false,
    val codecType: CodecType = CodecType.BINARY,
    val compressed: Boolean = false,
) {
    val reserved: Byte
        get() {
            var v = 0
            if (groupFlag) v = v or 0x01
            v = v or ((codecType.code.toInt() and 0x03) shl 1)
            if (compressed) v = v or 0x08
            return v.toByte()
        }

    fun encodeTo(writer: ByteWriter) {
        if (magic != MAGIC) {
            throw IllegalStateException("Invalid magic number: 0x${(magic.toInt() and 0xFF).toString(16)}")
        }
        writer.writeByte(magic)
        writer.writeByte(ver.ver)
        writer.writeLong(sender)
        writer.writeLong(receiver)
        writer.writeByte(reserved)
        writer.writeByte(cmd.cmdCode)
        writer.writeInt(length)
    }

    companion object {
        const val MAGIC: Byte = 0xDF.toByte()
        const val HEAD_LENGTH: Int = 24
        const val LENGTH_FIELD_OFFSET: Int = 20

        fun decodeFrom(reader: ByteReader): ImtpHeader {
            if (reader.remaining < HEAD_LENGTH) {
                throw CorruptedFrameException("Header too short: ${reader.remaining} < $HEAD_LENGTH")
            }
            val magic = reader.readByte()
            if (magic != MAGIC) {
                throw CorruptedFrameException("Invalid magic number: 0x${(magic.toInt() and 0xFF).toString(16)}")
            }
            val verByte = reader.readByte()
            val ver = ProtocolVersion.find(verByte)
                ?: throw CorruptedFrameException("Unknown protocol version: $verByte")

            val sender = reader.readLong()
            val receiver = reader.readLong()
            val reserved = reader.readByte().toInt() and 0xFF
            val cmdByte = reader.readByte()
            val cmd = Command.find(cmdByte)
                ?: throw CorruptedFrameException("Unsupported protocol command: $cmdByte")
            val length = reader.readInt()

            val groupFlag = (reserved and 0x01) == 1
            val codecType = CodecType.find((reserved ushr 1) and 0x03)
            val compressed = ((reserved ushr 3) and 0x01) == 1

            return ImtpHeader(
                magic = magic,
                ver = ver,
                sender = sender,
                receiver = receiver,
                cmd = cmd,
                length = length,
                groupFlag = groupFlag,
                codecType = codecType,
                compressed = compressed,
            )
        }
    }
}
