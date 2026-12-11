package org.imtp.common.codec;

import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.CorruptedFrameException;
import org.imtp.common.enums.Command;
import org.imtp.common.packet.*;
import org.imtp.common.packet.base.Header;
import org.imtp.common.packet.base.Packet;

/**
 * 协议帧体统一解码工厂：按 Header.cmd 将 Body 解码为强类型 Packet
 */
public final class PacketCodec {

    private PacketCodec() {
    }

    public static Packet decode(Header header, ByteBuf body) {
        Command cmd = header.getCmd();
        if (cmd == null) {
            throw new CorruptedFrameException("Header command is null");
        }
        return switch (cmd) {
            case AUTHORIZATION_REQ -> new AuthenticationRequest(body, header);
            case AUTHORIZATION_RES -> new AuthenticationResponse(body, header);
            case CHAT_MESSAGE -> ChatMessagePacket.decode(body, header);
            case SIGNALING -> SignalingPacket.decode(body, header);
            case MSG_RES -> new MessageStateResponse(body, header);
            case HEARTBEAT_PING -> new HeartbeatPingMessage(body, header);
            case HEARTBEAT_PONG -> new HeartbeatPongMessage(body, header);
            case SYSTEM_NOTIFY -> throw new CorruptedFrameException("SYSTEM_NOTIFY decoder not yet implemented");
        };
    }
}
