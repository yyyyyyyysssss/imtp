package org.imtp.protocol

import org.imtp.protocol.dto.MessageMetadata
import org.imtp.protocol.dto.MessageQuote
import org.imtp.protocol.dto.UserInfo
import org.imtp.protocol.enums.CallStatus
import org.imtp.protocol.enums.CodecType
import org.imtp.protocol.enums.Command
import org.imtp.protocol.enums.DeliveryMethod
import org.imtp.protocol.enums.MessageState
import org.imtp.protocol.enums.MessageType
import org.imtp.protocol.enums.SignalingType
import org.imtp.protocol.enums.SystemNotifyType
import org.imtp.protocol.frame.CorruptedFrameException
import org.imtp.protocol.frame.Crc16
import org.imtp.protocol.frame.ImtpFrameCodec
import org.imtp.protocol.frame.ImtpHeader
import org.imtp.protocol.frame.StreamDecoder
import org.imtp.protocol.packet.AuthenticationRequest
import org.imtp.protocol.packet.AuthenticationResponse
import org.imtp.protocol.packet.ChatMessagePacket
import org.imtp.protocol.packet.HeartbeatPingPacket
import org.imtp.protocol.packet.HeartbeatPongPacket
import org.imtp.protocol.packet.MessageStateResponse
import org.imtp.protocol.packet.SignalingPacket
import org.imtp.protocol.packet.SystemNotifyPacket
import org.imtp.protocol.packet.WebSocketCodec
import org.imtp.protocol.util.ConversationIdUtil
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProtocolCodecTest {

    @Test
    fun crc16MatchesStandardCcittAndEmptyZero() {
        assertEquals(0.toShort(), Crc16.calculate(ByteArray(0)))
        // Standard CCITT-FALSE check value for "123456789" is 0x29B1
        assertEquals(0x29B1.toShort(), Crc16.calculate("123456789".encodeToByteArray()))
    }

    @Test
    fun goldenHeartbeatFramesMatchJavaWireFormat() {
        // Header(24B): magic=DF, ver=01, sender=0, receiver=0, reserved=00, cmd=7F(127), len=0, crc=0000
        val expectedPingHex = "df0100000000000000000000000000000000007f000000000000"
        val pingBytes = ImtpFrameCodec.encode(HeartbeatPingPacket())
        assertEquals(expectedPingHex, pingBytes.toHex())

        val decodedPing = ImtpFrameCodec.decode(pingBytes)
        assertIs<HeartbeatPingPacket>(decodedPing)
        assertEquals(Command.HEARTBEAT_PING, decodedPing.command)
        assertEquals(0.toShort(), decodedPing.verify)

        // Pong cmd = -127 = 0x81
        val expectedPongHex = "df01000000000000000000000000000000000081000000000000"
        val pongBytes = ImtpFrameCodec.encode(HeartbeatPongPacket())
        assertEquals(expectedPongHex, pongBytes.toHex())
        assertIs<HeartbeatPongPacket>(ImtpFrameCodec.decode(pongBytes))
    }

    @Test
    fun goldenHeaderBitfieldAndNegativeCommandCodes() {
        val header = ImtpHeader(
            sender = 1839284719283746511L, // > 2^53 Snowflake ID
            receiver = 9007199254740995L,
            cmd = Command.MSG_RES, // -1 (0xFF)
            groupFlag = true,
            codecType = CodecType.JSON,
            compressed = true,
        )
        // reserved: bit0=1, bit1..2=01(JSON)<<1 = 2, bit3=1<<3 = 8 => 1 + 2 + 8 = 11 (0x0B)
        assertEquals(0x0B.toByte(), header.reserved)

        val ack = MessageStateResponse(
            state = MessageState.FAILED,
            ackId = 72057594037927939L,
            msgId = 1839284719283746599L,
            seq = 1024L,
            text = "db rollback",
            header = header,
        )
        val wire = ImtpFrameCodec.encode(ack)
        assertEquals(0xDF.toByte(), wire[0])
        assertEquals(0x01.toByte(), wire[1])
        assertEquals(0x0B.toByte(), wire[18])
        assertEquals(0xFF.toByte(), wire[19])

        val decoded = ImtpFrameCodec.decode(wire)
        assertIs<MessageStateResponse>(decoded)
        assertEquals(MessageState.FAILED, decoded.state)
        assertEquals(72057594037927939L, decoded.ackId)
        assertEquals(1839284719283746599L, decoded.msgId)
        assertEquals(1024L, decoded.seq)
        assertEquals("db rollback", decoded.text)
        assertEquals(1839284719283746511L, decoded.sender)
        assertEquals(9007199254740995L, decoded.receiver)
        assertTrue(decoded.isGroup)
        assertEquals(CodecType.JSON, decoded.header.codecType)
        assertTrue(decoded.header.compressed)
    }

    @Test
    fun roundTripAllEightPacketTypesWithUtf8AndEmoji() {
        val authReq = AuthenticationRequest(token = "eyJhbGciOiJIUzI1NiJ9.payload.sig")
        val authRes = AuthenticationResponse(
            authenticated = true,
            userInfo = UserInfo(id = 1001L, username = "alice", nickname = "爱丽丝🚀", avatar = "https://cdn/a.png"),
        )
        val chat = ChatMessagePacket(
            messageType = MessageType.IMAGE,
            content = "你好世界🌍🎉 — IMTP KMP Core",
            contentMetadata = MessageMetadata(
                width = 1920.0,
                height = 1080.0,
                mediaType = "image/webp",
                size = 204800L,
                name = "photo.webp",
                callStatus = CallStatus.COMPLETED,
                quoteMessage = MessageQuote(
                    id = 8888888888888888L,
                    seq = 42L,
                    type = MessageType.TEXT,
                    name = "Bob",
                    content = "被引用的消息",
                    self = false,
                ),
            ),
            sender = 1001L,
            receiver = 2002L,
            ackId = 9007199254740999L,
            groupFlag = false,
            msgId = 9007199254741234L,
            seq = 105L,
            timestamp = 1797600000123L,
        )
        val ackDelivered = MessageStateResponse(
            state = MessageState.DELIVERED,
            receiver = 1001L,
            ackId = 9007199254740999L,
            msgId = 9007199254741234L,
            seq = 105L,
        )
        val signaling = SignalingPacket(
            signalingType = SignalingType.OFFER,
            content = """{"sdp":"v=0\r\n"}""",
            sender = 1001L,
            receiver = 2002L,
            groupFlag = false,
        )
        val notify = SystemNotifyPacket(
            notifyType = SystemNotifyType.SESSION_READ,
            content = """{"sessionId":55,"conversationId":"S:1001_2002","readSeq":105}""",
            sender = 0L,
            receiver = 1001L,
        )
        val ping = HeartbeatPingPacket()
        val pong = HeartbeatPongPacket()

        val allPackets = listOf(authReq, authRes, chat, ackDelivered, signaling, notify, ping, pong)
        for (original in allPackets) {
            val encoded = ImtpFrameCodec.encode(original)
            val decoded = ImtpFrameCodec.decode(encoded)
            // Re-encoding decoded must yield identical bytes
            assertContentEquals(encoded, ImtpFrameCodec.encode(decoded))
            assertEquals(original.command, decoded.command)
        }

        val decodedChat = ImtpFrameCodec.decode(ImtpFrameCodec.encode(chat)) as ChatMessagePacket
        assertEquals(MessageType.IMAGE, decodedChat.messageType)
        assertEquals("你好世界🌍🎉 — IMTP KMP Core", decodedChat.content)
        assertEquals(9007199254740999L, decodedChat.ackId)
        assertEquals(9007199254741234L, decodedChat.msgId)
        assertEquals(105L, decodedChat.seq)
        assertEquals("S:1001_2002", decodedChat.conversationId())
        assertEquals("photo.webp", decodedChat.contentMetadata?.name)
        assertEquals(42L, decodedChat.contentMetadata?.quoteMessage?.seq)
    }

    @Test
    fun streamDecoderHandlesByteByByteHalfPacketsAndStickyPackets() {
        val p1 = ChatMessagePacket(
            messageType = MessageType.TEXT,
            content = "第一条消息",
            sender = 10L,
            receiver = 20L,
            ackId = 101L,
            msgId = 5001L,
            seq = 1L,
            timestamp = 1000L,
        )
        val p2 = HeartbeatPingPacket()
        val p3 = MessageStateResponse(MessageState.DELIVERED, receiver = 10L, ackId = 101L, msgId = 5001L, seq = 1L)

        val stream = ImtpFrameCodec.encode(p1) + ImtpFrameCodec.encode(p2) + ImtpFrameCodec.encode(p3)

        // 1. Sticky packet: all 3 frames in one feed
        val stickyDecoder = StreamDecoder()
        val stickyOut = stickyDecoder.feed(stream)
        assertEquals(3, stickyOut.size)
        assertEquals(0, stickyDecoder.bufferedBytes)
        assertIs<ChatMessagePacket>(stickyOut[0])
        assertIs<HeartbeatPingPacket>(stickyOut[1])
        assertIs<MessageStateResponse>(stickyOut[2])

        // 2. Half packet: feed 1 byte at a time
        val trickleDecoder = StreamDecoder()
        val trickleOut = mutableListOf<Any>()
        for (b in stream) {
            trickleOut.addAll(trickleDecoder.feed(byteArrayOf(b)))
        }
        assertEquals(3, trickleOut.size)
        assertEquals(0, trickleDecoder.bufferedBytes)
        assertEquals("第一条消息", (trickleOut[0] as ChatMessagePacket).content)
    }

    @Test
    fun corruptedFramesAreRejectedStrictly() {
        val valid = ImtpFrameCodec.encode(
            ChatMessagePacket(
                messageType = MessageType.TEXT,
                content = "hello",
                sender = 1L,
                receiver = 2L,
                ackId = 1L,
            ),
        )

        // Bad magic
        val badMagic = valid.copyOf().also { it[0] = 0xAA.toByte() }
        assertFailsWith<CorruptedFrameException> { ImtpFrameCodec.decode(badMagic) }

        // Bad version
        val badVer = valid.copyOf().also { it[1] = 0x09 }
        assertFailsWith<CorruptedFrameException> { ImtpFrameCodec.decode(badVer) }

        // Unknown command
        val badCmd = valid.copyOf().also { it[19] = 0x55 }
        assertFailsWith<CorruptedFrameException> { ImtpFrameCodec.decode(badCmd) }

        // Oversized length
        val badLen = valid.copyOf().also {
            it[20] = 0x0F
            it[21] = 0x00
            it[22] = 0x00
            it[23] = 0x00
        }
        assertFailsWith<CorruptedFrameException> { StreamDecoder().feed(badLen) }

        // Flipped CRC bit
        val badCrc = valid.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
        assertFailsWith<CorruptedFrameException> { ImtpFrameCodec.decode(badCrc) }

        // Content > 64 KiB rejected on construction
        val tooBig = "a".repeat(ChatMessagePacket.MAX_CONTENT_BYTES + 1)
        assertFailsWith<IllegalArgumentException> {
            ChatMessagePacket(
                messageType = MessageType.TEXT,
                content = tooBig,
                sender = 1L,
                receiver = 2L,
                ackId = 1L,
            )
        }
    }

    @Test
    fun conversationIdUtilMatchesServerRules() {
        assertEquals("S:10_20", ConversationIdUtil.single(20L, 10L))
        assertEquals("S:10_20", ConversationIdUtil.single(10L, 20L))
        assertEquals("G:999", ConversationIdUtil.group(999L))
        assertEquals("G:999", ConversationIdUtil.of(10L, 999L, DeliveryMethod.GROUP))
        assertEquals("S:10_20", ConversationIdUtil.of(20L, 10L, DeliveryMethod.SINGLE))
        assertTrue(ConversationIdUtil.isGroup("G:999"))
        assertFalse(ConversationIdUtil.isGroup("S:10_20"))
    }

    @Test
    fun webSocketCodecHandlesUplinkAndAsymmetricDownlink() {
        val outbound = ChatMessagePacket(
            messageType = MessageType.TEXT,
            content = "hi ws",
            sender = 100L,
            receiver = 200L,
            ackId = 555L,
            groupFlag = true,
        )
        val uplinkJson = WebSocketCodec.encodeUplink(outbound)
        assertTrue(uplinkJson.contains("\"cmd\":32"))
        assertTrue(uplinkJson.contains("\"msgType\":1"))
        assertTrue(uplinkJson.contains("\"deliveryMethod\":\"GROUP\""))

        // Server downlink Jackson format for MessageStateResponse (with nested header)
        val downlinkAck = """
            {"header":{"sender":0,"receiver":100,"reserved":0,"cmd":-1},"state":"DELIVERED","ackId":555,"msgId":9999,"seq":12}
        """.trimIndent()
        val parsedAck = WebSocketCodec.decodeDownlink(downlinkAck)
        assertIs<MessageStateResponse>(parsedAck)
        assertEquals(MessageState.DELIVERED, parsedAck.state)
        assertEquals(555L, parsedAck.ackId)
        assertEquals(9999L, parsedAck.msgId)
        assertEquals(12L, parsedAck.seq)

        // Server downlink with unknown metadata fields stays backward compatible
        val downlinkChat = """
            {"header":{"sender":200,"receiver":100,"reserved":0,"cmd":32},"messageType":1,"ackId":77,"msgId":88,"seq":13,"timestamp":123456,"content":"hello","contentMetadata":{"width":100.0,"futureField":"ignored"}}
        """.trimIndent()
        val parsedChat = WebSocketCodec.decodeDownlink(downlinkChat)
        assertIs<ChatMessagePacket>(parsedChat)
        assertEquals(13L, parsedChat.seq)
        assertEquals(100.0, parsedChat.contentMetadata?.width)
        assertNull(parsedChat.contentMetadata?.name)
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { b ->
            val v = b.toInt() and 0xFF
            val hi = "0123456789abcdef"[v ushr 4]
            val lo = "0123456789abcdef"[v and 0x0F]
            "$hi$lo"
        }
}
