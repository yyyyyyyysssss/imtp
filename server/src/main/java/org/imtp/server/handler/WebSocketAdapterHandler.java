package org.imtp.server.handler;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.Command;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.packet.*;
import org.imtp.common.packet.base.Packet;
import org.imtp.common.utils.JsonUtil;
import org.imtp.server.service.ChannelSessionManager;
import org.springframework.stereotype.Component;

/**
 * WebSocket 文本帧直接适配为内部强类型 Packet（无二进制编码/CRC16 折返）
 */
@Slf4j
@Component
@ChannelHandler.Sharable
public class WebSocketAdapterHandler extends SimpleChannelInboundHandler<WebSocketFrame> {

    @Resource
    private ChannelSessionManager sessionManager;

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, WebSocketFrame msg) {
        if (msg instanceof CloseWebSocketFrame) {
            ctx.close();
            return;
        }
        if (!(msg instanceof TextWebSocketFrame textFrame)) {
            return;
        }
        WebSocketMessage wsMsg = JsonUtil.parseObject(textFrame.text(), WebSocketMessage.class);
        if (wsMsg == null || wsMsg.getCmd() == null) {
            log.warn("Ignore invalid WebSocketMessage without cmd: {}", textFrame.text());
            return;
        }

        Packet packet = toPacket(ctx, wsMsg);
        if (packet != null) {
            ctx.fireChannelRead(packet);
        }
    }

    private Packet toPacket(ChannelHandlerContext ctx, WebSocketMessage wsMsg) {
        Command cmd = wsMsg.getCmd();
        return switch (cmd) {
            case CHAT_MESSAGE -> {
                long sender = resolveSender(ctx, wsMsg);
                long receiver = wsMsg.getReceiver() != null ? wsMsg.getReceiver() : 0L;
                long ackId = wsMsg.getAckId() != null ? wsMsg.getAckId() : 0L;
                boolean isGroup = DeliveryMethod.GROUP.equals(wsMsg.getDeliveryMethod());
                yield new ChatMessagePacket(
                        wsMsg.getMsgType(),
                        wsMsg.getContent(),
                        wsMsg.getContentMetadata(),
                        sender,
                        receiver,
                        ackId,
                        isGroup
                );
            }
            case SIGNALING -> {
                long sender = resolveSender(ctx, wsMsg);
                long receiver = wsMsg.getReceiver() != null ? wsMsg.getReceiver() : 0L;
                boolean isGroup = DeliveryMethod.GROUP.equals(wsMsg.getDeliveryMethod());
                yield new SignalingPacket(
                        wsMsg.getSignalType(),
                        wsMsg.getContent(),
                        sender,
                        receiver,
                        isGroup
                );
            }
            case HEARTBEAT_PING -> new HeartbeatPingMessage();
            case HEARTBEAT_PONG -> new HeartbeatPongMessage();
            default -> {
                log.warn("Unsupported WebSocket command: {}", cmd);
                yield null;
            }
        };
    }

    private long resolveSender(ChannelHandlerContext ctx, WebSocketMessage wsMsg) {
        String loginUserId = sessionManager.getLoginUserId(ctx.channel());
        if (loginUserId != null && !loginUserId.isBlank()) {
            return Long.parseLong(loginUserId);
        }
        return wsMsg.getSender() != null ? wsMsg.getSender() : 0L;
    }
}
