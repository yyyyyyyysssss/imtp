package org.imtp.server.codec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.DecoderException;
import org.imtp.common.codec.IMTPDecoder;
import org.imtp.common.codec.IMTPEncoder;
import org.imtp.common.enums.*;
import org.imtp.common.packet.*;
import org.imtp.common.packet.base.Header;
import org.imtp.common.packet.base.Packet;
import org.imtp.common.packet.body.UserInfo;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class IMTPCodecTest {

    private EmbeddedChannel newChannel() {
        return new EmbeddedChannel(new IMTPDecoder(), new IMTPEncoder());
    }

    @Test
    void testChatMessageRoundTripWithMetadataAndGroupFlag() {
        EmbeddedChannel ch = newChannel();
        MessageMetadata meta = new MessageMetadata();
        meta.setName("demo.png");
        meta.setWidth(800.0);
        meta.setHeight(600.0);
        meta.setSize(102400L);

        ChatMessagePacket out = new ChatMessagePacket(
                MessageType.IMAGE, "https://cdn.example/demo.png", meta, 1001L, 2002L, 99999L, true
        ).withCurrentTimestamp();
        out.setMsgId(888888L);
        out.setSeq(42L);
        out.getHeader().setCodecType(CodecType.BINARY);
        out.getHeader().setCompressed(false);

        assertTrue(ch.writeOutbound(out));
        ByteBuf encoded = ch.readOutbound();
        assertNotNull(encoded);
        assertTrue(ch.writeInbound(encoded));

        Packet decoded = ch.readInbound();
        assertInstanceOf(ChatMessagePacket.class, decoded);
        ChatMessagePacket in = (ChatMessagePacket) decoded;
        assertEquals(Command.CHAT_MESSAGE, in.getCommand());
        assertEquals(MessageType.IMAGE, in.getMessageType());
        assertEquals(1001L, in.getSender());
        assertEquals(2002L, in.getReceiver());
        assertTrue(in.isGroup());
        assertEquals(99999L, in.getAckId());
        assertEquals(888888L, in.getMsgId());
        assertEquals(42L, in.getSeq());
        assertEquals(out.getTimestamp(), in.getTimestamp());
        assertEquals("https://cdn.example/demo.png", in.getContent());
        assertNotNull(in.getContentMetadata());
        assertEquals("demo.png", in.getContentMetadata().getName());
        assertEquals(800.0, in.getContentMetadata().getWidth());
        ch.finishAndReleaseAll();
    }

    @Test
    void testChatMessageWithNullContentAndNullMetadata() {
        EmbeddedChannel ch = newChannel();
        ChatMessagePacket out = new ChatMessagePacket(
                MessageType.VOICE_CALL, null, null, 1L, 2L, 88L, false
        );

        assertTrue(ch.writeOutbound(out));
        ByteBuf encoded = ch.readOutbound();
        assertTrue(ch.writeInbound(encoded));

        ChatMessagePacket in = ch.readInbound();
        assertEquals(MessageType.VOICE_CALL, in.getMessageType());
        assertNull(in.getContent());
        assertNull(in.getContentMetadata());
        ch.finishAndReleaseAll();
    }

    @Test
    void testSignalingAndSystemPacketsRoundTrip() {
        EmbeddedChannel ch = newChannel();

        SignalingPacket sig = new SignalingPacket(SignalingType.OFFER, "v=0\r\no=-", 10L, 20L, false);
        SignalingPacket sigEmpty = new SignalingPacket(SignalingType.BUSY, null, 20L, 10L, false);
        AuthenticationRequest authReq = new AuthenticationRequest("jwt-token-xyz");
        UserInfo user = new UserInfo();
        user.setId(10L);
        user.setUsername("alice");
        AuthenticationResponse authRes = new AuthenticationResponse(true, user);
        MessageStateResponse ack = new MessageStateResponse(MessageState.DELIVERED, 20L, 12345L, 990011L, 7L);
        HeartbeatPingMessage ping = new HeartbeatPingMessage();
        HeartbeatPongMessage pong = new HeartbeatPongMessage();
        SystemNotifyPacket notify = new SystemNotifyPacket(
                SystemNotifyType.SESSION_READ,
                "{\"sessionId\":1001,\"conversationId\":\"S:10_20\",\"readSeq\":42}",
                10L,
                10L
        );

        Packet[] packets = {sig, sigEmpty, authReq, authRes, ack, ping, pong, notify};
        ByteBuf combined = Unpooled.buffer();
        for (Packet p : packets) {
            assertTrue(ch.writeOutbound(p));
            ByteBuf buf = ch.readOutbound();
            combined.writeBytes(buf);
            buf.release();
        }

        // 粘包一次性写入
        assertTrue(ch.writeInbound(combined));

        SignalingPacket inSig = ch.readInbound();
        assertEquals(SignalingType.OFFER, inSig.getSignalingType());
        assertEquals("v=0\r\no=-", inSig.getContent());

        SignalingPacket inSigEmpty = ch.readInbound();
        assertEquals(SignalingType.BUSY, inSigEmpty.getSignalingType());
        assertNull(inSigEmpty.getContent());

        AuthenticationRequest inReq = ch.readInbound();
        assertEquals("jwt-token-xyz", inReq.getToken());

        AuthenticationResponse inRes = ch.readInbound();
        assertTrue(inRes.isAuthenticated());
        assertEquals(10L, inRes.getUserInfo().getId());

        MessageStateResponse inAck = ch.readInbound();
        assertEquals(MessageState.DELIVERED, inAck.getState());
        assertEquals(12345L, inAck.getAckId());
        assertEquals(990011L, inAck.getMsgId());
        assertEquals(7L, inAck.getSeq());

        assertInstanceOf(HeartbeatPingMessage.class, ch.readInbound());
        assertInstanceOf(HeartbeatPongMessage.class, ch.readInbound());
        SystemNotifyPacket inNotify = ch.readInbound();
        assertEquals(Command.SYSTEM_NOTIFY, inNotify.getCommand());
        assertEquals(SystemNotifyType.SESSION_READ, inNotify.getNotifyType());
        assertTrue(inNotify.getContent().contains("\"readSeq\":42"));
        assertNull(ch.readInbound());
        ch.finishAndReleaseAll();
    }

    @Test
    void testFragmentedByteByByteDecode() {
        EmbeddedChannel ch = newChannel();
        ChatMessagePacket out = new ChatMessagePacket(
                MessageType.TEXT, "半包测试 Hello IMTP!", null, 1L, 2L, 777L, false
        );
        assertTrue(ch.writeOutbound(out));
        ByteBuf encoded = ch.readOutbound();

        byte[] all = new byte[encoded.readableBytes()];
        encoded.readBytes(all);
        encoded.release();

        for (int i = 0; i < all.length - 1; i++) {
            assertFalse(ch.writeInbound(Unpooled.wrappedBuffer(new byte[]{all[i]})));
        }
        assertTrue(ch.writeInbound(Unpooled.wrappedBuffer(new byte[]{all[all.length - 1]})));

        ChatMessagePacket in = ch.readInbound();
        assertNotNull(in);
        assertEquals("半包测试 Hello IMTP!", in.getContent());
        assertEquals(777L, in.getAckId());
        ch.finishAndReleaseAll();
    }

    @Test
    void testCrcMismatchThrowsCorruptedFrameException() {
        EmbeddedChannel ch = newChannel();
        ChatMessagePacket out = new ChatMessagePacket(MessageType.TEXT, "tamper-test", null, 1L, 2L, 1L, false);
        assertTrue(ch.writeOutbound(out));
        ByteBuf encoded = ch.readOutbound();

        // 篡改 body 中一个字节
        int bodyByteIndex = Header.HEAD_LENGTH + 5;
        encoded.setByte(bodyByteIndex, encoded.getByte(bodyByteIndex) ^ 0xFF);

        assertThrows(CorruptedFrameException.class, () -> ch.writeInbound(encoded));
        ch.finishAndReleaseAll();
    }

    @Test
    void testOversizedFrameRejected() {
        EmbeddedChannel ch = new EmbeddedChannel(new IMTPDecoder(64));
        ByteBuf malicious = Unpooled.buffer();
        Header header = new Header(ProtocolVersion.VER1, 1L, 2L, Command.CHAT_MESSAGE, 1024, false);
        header.encodeAsByteBuf(malicious);

        assertThrows(CorruptedFrameException.class, () -> ch.writeInbound(malicious));
        ch.finishAndReleaseAll();
    }

    @Test
    void testReservedBitfieldsRoundTrip() {
        Header h = new Header(ProtocolVersion.VER1, 1L, 2L, Command.CHAT_MESSAGE, 0, true);
        h.setCodecType(CodecType.JSON);
        h.setCompressed(true);

        ByteBuf buf = Unpooled.buffer();
        h.encodeAsByteBuf(buf);

        Header decoded = new Header(buf);
        assertTrue(decoded.isGroupFlag());
        assertEquals(CodecType.JSON, decoded.getCodecType());
        assertTrue(decoded.isCompressed());
        buf.release();
    }
}
