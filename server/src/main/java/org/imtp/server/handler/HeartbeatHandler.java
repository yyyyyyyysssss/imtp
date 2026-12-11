package org.imtp.server.handler;

import io.netty.channel.ChannelHandlerContext;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.Command;
import org.imtp.common.packet.HeartbeatPongMessage;
import org.imtp.common.packet.base.Packet;
import org.imtp.server.context.ChannelContextHolder;
import org.imtp.server.context.ChannelSession;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 心跳处理器（纯内存操作，直接在 EventLoop 执行）
 */
@Slf4j
@Component
public class HeartbeatHandler implements PacketHandler {

    @Override
    public Set<Command> supportedCommands() {
        return Set.of(Command.HEARTBEAT_PING, Command.HEARTBEAT_PONG);
    }

    @Override
    public void handle(ChannelHandlerContext ctx, Packet packet) {
        if (packet.getCommand() == Command.HEARTBEAT_PING) {
            ChannelSession session = ChannelContextHolder.channelContext().getChannel(ctx.channel());
            if (session != null && session.isActive()) {
                session.sendMessage(new HeartbeatPongMessage());
                log.debug("Heartbeat ping replied on channelId={}", session.id());
            }
        } else {
            log.debug("Heartbeat pong received on channelId={}", ctx.channel().id().asLongText());
        }
    }
}
