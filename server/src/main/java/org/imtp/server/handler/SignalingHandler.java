package org.imtp.server.handler;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.Command;
import org.imtp.common.packet.SignalingPacket;
import org.imtp.common.packet.base.Packet;
import org.imtp.server.service.MessageRouterService;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * 统一 WebRTC 信令转发处理器（Command.SIGNALING）：
 * 仅实时路由转发，不落库、不发 MSG_RES 回执
 */
@Slf4j
@Component
public class SignalingHandler implements PacketHandler {

    @Resource
    private MessageRouterService messageRouterService;

    @Resource(name = "imBusinessExecutor")
    private ExecutorService businessExecutor;

    @Override
    public Set<Command> supportedCommands() {
        return Set.of(Command.SIGNALING);
    }

    @Override
    public void handle(ChannelHandlerContext ctx, Packet packet) {
        if (!(packet instanceof SignalingPacket signalingPacket)) {
            return;
        }
        Channel senderChannel = ctx.channel();
        businessExecutor.execute(() -> {
            try {
                messageRouterService.routeAndForward(senderChannel, signalingPacket, false);
            } catch (Exception e) {
                log.error("Handle SignalingPacket error: sender={}, receiver={}, type={}",
                        signalingPacket.getSender(), signalingPacket.getReceiver(),
                        signalingPacket.getSignalingType(), e);
            }
        });
    }
}
