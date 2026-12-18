package org.imtp.protocol.frame

import org.imtp.protocol.enums.Command
import org.imtp.protocol.packet.AuthenticationRequest
import org.imtp.protocol.packet.AuthenticationResponse
import org.imtp.protocol.packet.ChatMessagePacket
import org.imtp.protocol.packet.HeartbeatPingPacket
import org.imtp.protocol.packet.HeartbeatPongPacket
import org.imtp.protocol.packet.ImtpPacket
import org.imtp.protocol.packet.MessageStateResponse
import org.imtp.protocol.packet.SignalingPacket
import org.imtp.protocol.packet.SystemNotifyPacket

/**
 * Single-frame binary encoder/decoder aligned byte-for-byte with Java IMTPDecoder/IMTPEncoder.
 */
object ImtpFrameCodec {
    const val DEFAULT_MAX_FRAME_LENGTH: Int = 10 * 1024 * 1024
    const val CRC_LENGTH: Int = 2

    fun encode(packet: ImtpPacket): ByteArray {
        val writer = ByteWriter(64)
        val headerStart = writer.size
        packet.header.copy(length = 0).encodeTo(writer)

        val bodyStart = writer.size
        packet.encodeBody(writer)
        val bodyLength = writer.size - bodyStart
        if (bodyLength > DEFAULT_MAX_FRAME_LENGTH) {
            throw CorruptedFrameException("Encoded frame body too large: $bodyLength")
        }

        writer.setIntAt(headerStart + ImtpHeader.LENGTH_FIELD_OFFSET, bodyLength)
        val crc = Crc16.calculate(writer.rawBuffer(), bodyStart, bodyLength)
        writer.writeShort(crc)
        return writer.toByteArray()
    }

    fun decode(frameBytes: ByteArray, maxFrameLength: Int = DEFAULT_MAX_FRAME_LENGTH): ImtpPacket {
        val reader = ByteReader(frameBytes)
        val header = ImtpHeader.decodeFrom(reader)
        val bodyLength = header.length
        if (bodyLength < 0 || bodyLength > maxFrameLength) {
            throw CorruptedFrameException("Invalid frame body length: $bodyLength (max=$maxFrameLength)")
        }
        val expectedRemaining = bodyLength + CRC_LENGTH
        if (reader.remaining < expectedRemaining) {
            throw CorruptedFrameException(
                "Incomplete frame: needed $expectedRemaining bytes for body+CRC, got ${reader.remaining}",
            )
        }
        val bodyStart = reader.position
        val expectedCrc = Crc16.calculate(frameBytes, bodyStart, bodyLength)
        val bodyReader = ByteReader(frameBytes, bodyStart, bodyStart + bodyLength)
        val crcReader = ByteReader(frameBytes, bodyStart + bodyLength, bodyStart + bodyLength + CRC_LENGTH)
        val receivedCrc = crcReader.readShort()
        if (expectedCrc != receivedCrc) {
            throw CorruptedFrameException("CRC mismatch: expected $expectedCrc, received $receivedCrc")
        }
        return decodeBody(header, bodyReader, receivedCrc)
    }

    fun decodeBody(header: ImtpHeader, bodyReader: ByteReader, verify: Short): ImtpPacket {
        return when (header.cmd) {
            Command.AUTHORIZATION_REQ -> AuthenticationRequest.decode(bodyReader, header, verify)
            Command.AUTHORIZATION_RES -> AuthenticationResponse.decode(bodyReader, header, verify)
            Command.CHAT_MESSAGE -> ChatMessagePacket.decode(bodyReader, header, verify)
            Command.SIGNALING -> SignalingPacket.decode(bodyReader, header, verify)
            Command.MSG_RES -> MessageStateResponse.decode(bodyReader, header, verify)
            Command.HEARTBEAT_PING -> HeartbeatPingPacket.decode(bodyReader, header, verify)
            Command.HEARTBEAT_PONG -> HeartbeatPongPacket.decode(bodyReader, header, verify)
            Command.SYSTEM_NOTIFY -> SystemNotifyPacket.decode(bodyReader, header, verify)
        }
    }
}

/**
 * Stateful streaming frame decoder handling arbitrary TCP fragmentation (half-packets & sticky-packets).
 */
class StreamDecoder(
    private val maxFrameLength: Int = ImtpFrameCodec.DEFAULT_MAX_FRAME_LENGTH,
) {
    init {
        require(maxFrameLength > 0) { "maxFrameLength must be positive: $maxFrameLength" }
    }

    private var buffer = ByteArray(4096)
    private var readIndex = 0
    private var writeIndex = 0

    val bufferedBytes: Int get() = writeIndex - readIndex

    fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): List<ImtpPacket> {
        if (length > 0) {
            append(chunk, offset, length)
        }
        val packets = ArrayList<ImtpPacket>()
        while (bufferedBytes >= ImtpHeader.HEAD_LENGTH) {
            val headerReader = ByteReader(buffer, readIndex, writeIndex)
            val header = ImtpHeader.decodeFrom(headerReader)
            val bodyLength = header.length
            if (bodyLength < 0 || bodyLength > maxFrameLength) {
                clear()
                throw CorruptedFrameException("Invalid frame body length: $bodyLength (max=$maxFrameLength)")
            }
            val totalFrameLength = ImtpHeader.HEAD_LENGTH + bodyLength + ImtpFrameCodec.CRC_LENGTH
            if (bufferedBytes < totalFrameLength) {
                break
            }
            val bodyStart = readIndex + ImtpHeader.HEAD_LENGTH
            val expectedCrc = Crc16.calculate(buffer, bodyStart, bodyLength)
            val crcOffset = bodyStart + bodyLength
            val receivedCrc = (((buffer[crcOffset].toInt() and 0xFF) shl 8) or
                (buffer[crcOffset + 1].toInt() and 0xFF)).toShort()

            if (expectedCrc != receivedCrc) {
                clear()
                throw CorruptedFrameException(
                    "CRC mismatch for cmd=${header.cmd}: expected $expectedCrc, received $receivedCrc",
                )
            }
            val bodyReader = ByteReader(buffer, bodyStart, bodyStart + bodyLength)
            val packet = try {
                ImtpFrameCodec.decodeBody(header, bodyReader, receivedCrc)
            } catch (e: CorruptedFrameException) {
                clear()
                throw e
            }
            readIndex += totalFrameLength
            packets.add(packet)
        }
        compactIfNeeded()
        return packets
    }

    fun clear() {
        readIndex = 0
        writeIndex = 0
    }

    private fun append(chunk: ByteArray, offset: Int, length: Int) {
        val currentSize = bufferedBytes
        if (writeIndex + length > buffer.size) {
            if (currentSize + length <= buffer.size) {
                buffer.copyInto(buffer, 0, readIndex, writeIndex)
                readIndex = 0
                writeIndex = currentSize
            } else {
                var newCap = buffer.size.coerceAtLeast(4096)
                while (newCap < currentSize + length) newCap *= 2
                val next = ByteArray(newCap)
                buffer.copyInto(next, 0, readIndex, writeIndex)
                buffer = next
                readIndex = 0
                writeIndex = currentSize
            }
        }
        chunk.copyInto(buffer, writeIndex, offset, offset + length)
        writeIndex += length
    }

    private fun compactIfNeeded() {
        if (readIndex == writeIndex) {
            readIndex = 0
            writeIndex = 0
        } else if (readIndex > 4096 && readIndex > buffer.size / 2) {
            val remaining = bufferedBytes
            buffer.copyInto(buffer, 0, readIndex, writeIndex)
            readIndex = 0
            writeIndex = remaining
        }
    }
}
