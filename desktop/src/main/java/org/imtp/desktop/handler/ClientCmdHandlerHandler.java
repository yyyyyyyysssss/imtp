package org.imtp.desktop.handler;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.packet.HeartbeatPongMessage;
import org.imtp.common.packet.base.Packet;

@Slf4j
@ChannelHandler.Sharable
public class ClientCmdHandlerHandler extends AbstractMessageModelHandler<Packet> {

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Packet packet) {
        switch (packet.getCommand()) {
            case CHAT_MESSAGE, MSG_RES, SIGNALING, SYSTEM_NOTIFY -> publishMessage(packet);
            case HEARTBEAT_PING -> ctx.channel().writeAndFlush(new HeartbeatPongMessage());
            case HEARTBEAT_PONG -> log.debug("Heartbeat pong received");
            default -> log.warn("Unsupported command: {}", packet.getCommand());
        }
    }
}
