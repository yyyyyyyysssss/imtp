package org.imtp.server.mq;

import org.imtp.common.enums.Command;
import org.imtp.common.enums.MessageType;
import org.imtp.common.enums.SignalingType;
import org.imtp.common.packet.ChatMessagePacket;
import org.imtp.common.packet.SignalingPacket;
import org.imtp.common.packet.base.Packet;
import org.imtp.common.utils.JsonUtil;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RedisMQTest {

    @Test
    void testForwardMessageJsonRoundTripWithoutClassTypeMetadata() {
        ChatMessagePacket packet = new ChatMessagePacket(
                MessageType.TEXT, "hello cluster", null, 100L, 200L, 12345678L, false
        ).withCurrentTimestamp();

        ForwardMessage forward = ForwardMessage.of(List.of("ch-1", "ch-2"), packet);
        String json = JsonUtil.toJSONString(forward);

        // 确认不包含 Jackson @class 耦合字段
        assertFalse(json.contains("@class"));

        ForwardMessage parsed = JsonUtil.parseObject(json, ForwardMessage.class);
        assertEquals(List.of("ch-1", "ch-2"), parsed.getChannelIds());
        assertEquals(Command.CHAT_MESSAGE, parsed.getCmd());

        Packet reconstructed = parsed.toPacket();
        assertInstanceOf(ChatMessagePacket.class, reconstructed);
        ChatMessagePacket chat = (ChatMessagePacket) reconstructed;
        assertEquals(MessageType.TEXT, chat.getMessageType());
        assertEquals("hello cluster", chat.getContent());
        assertEquals(100L, chat.getSender());
        assertEquals(200L, chat.getReceiver());
        assertEquals(12345678L, chat.getAckId());
    }

    @Test
    void testForwardSignalingRoundTrip() {
        SignalingPacket sig = new SignalingPacket(SignalingType.CANDIDATE, "{\"candidate\":\"x\"}", 1L, 2L, false);
        ForwardMessage forward = ForwardMessage.of(List.of("ch-9"), sig);
        ForwardMessage parsed = JsonUtil.parseObject(JsonUtil.toJSONString(forward), ForwardMessage.class);

        Packet reconstructed = parsed.toPacket();
        assertInstanceOf(SignalingPacket.class, reconstructed);
        SignalingPacket out = (SignalingPacket) reconstructed;
        assertEquals(SignalingType.CANDIDATE, out.getSignalingType());
        assertEquals("{\"candidate\":\"x\"}", out.getContent());
    }
}
