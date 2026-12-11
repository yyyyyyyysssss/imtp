package org.imtp.server.handler;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.timeout.IdleStateEvent;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.Command;
import org.imtp.common.packet.HeartbeatPingMessage;
import org.imtp.common.packet.base.Packet;
import org.imtp.server.context.ChannelContextHolder;
import org.imtp.server.context.ChannelSession;
import org.imtp.server.service.ChannelSessionManager;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 固定静态 Pipeline 尾部分发器：
 * - 按 Command 通过 Map 路由到策略处理器（无运行时 pipeline.addLast）
 * - 统一处理心跳空闲事件、断线解绑与异常兜底
 */
@Slf4j
@Component
@ChannelHandler.Sharable
public class PacketDispatchHandler extends SimpleChannelInboundHandler<Packet> {

    private final Map<Command, PacketHandler> handlerMap = new EnumMap<>(Command.class);

    @Resource
    private ChannelSessionManager sessionManager;

    public PacketDispatchHandler(List<PacketHandler> handlers) {
        for (PacketHandler handler : handlers) {
            for (Command cmd : handler.supportedCommands()) {
                PacketHandler existing = handlerMap.put(cmd, handler);
                if (existing != null) {
                    throw new IllegalStateException("Duplicate PacketHandler for command: " + cmd);
                }
            }
        }
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Packet packet) {
        Command cmd = packet.getCommand();
        PacketHandler handler = handlerMap.get(cmd);
        if (handler == null) {
            log.warn("No PacketHandler registered for command: {}", cmd);
            return;
        }
        handler.handle(ctx, packet);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent event) {
            switch (event.state()) {
                case READER_IDLE -> {
                    log.debug("Reader idle timeout, closing channel: {}", ctx.channel().id().asLongText());
                    ctx.close();
                }
                case WRITER_IDLE -> {
                    ChannelSession session = ChannelContextHolder.channelContext().getChannel(ctx.channel());
                    if (session != null && session.isActive()) {
                        session.sendMessage(new HeartbeatPingMessage());
                    }
                }
                default -> {
                }
            }
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        log.debug("Channel inactive: {}", ctx.channel().id().asLongText());
        sessionManager.unbind(ctx.channel());
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.error("Channel exception on {}: {}", ctx.channel().id().asLongText(), cause.getMessage(), cause);
        sessionManager.unbind(ctx.channel());
        ctx.close();
    }
}
