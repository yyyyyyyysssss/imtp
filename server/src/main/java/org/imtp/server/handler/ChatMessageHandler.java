package org.imtp.server.handler;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.Command;
import org.imtp.common.packet.ChatMessagePacket;
import org.imtp.common.packet.base.Packet;
import org.imtp.server.service.ChannelSessionManager;
import org.imtp.server.service.MessageRouterService;
import org.imtp.server.service.MessageSequenceService;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * 统一聊天消息处理器（Command.CHAT_MESSAGE）：
 * - 强制以当前连接认证身份覆盖 sender，防止 TCP 伪造发送者
 * - 单次 Redis Lua 原子完成 ackId 去重 + msgId/seq 分配
 * - 优先实时 ACK 与转发投递，落库异步并行执行，避免远端 DB 阻塞实时投递
 */
@Slf4j
@Component
public class ChatMessageHandler implements PacketHandler {

    @Resource
    private MessageRouterService messageRouterService;

    @Resource
    private MessageSequenceService messageSequenceService;

    @Resource
    private ChannelSessionManager sessionManager;

    @Resource(name = "imBusinessExecutor")
    private ExecutorService businessExecutor;

    @Override
    public Set<Command> supportedCommands() {
        return Set.of(Command.CHAT_MESSAGE);
    }

    @Override
    public void handle(ChannelHandlerContext ctx, Packet packet) {
        if (!(packet instanceof ChatMessagePacket chatMessage)) {
            return;
        }
        Channel senderChannel = ctx.channel();
        String loginUserId = sessionManager.getLoginUserId(senderChannel);
        if (loginUserId != null && !loginUserId.isBlank()) {
            chatMessage.getHeader().setSender(Long.parseLong(loginUserId));
        }
        chatMessage.withCurrentTimestamp();

        businessExecutor.execute(() -> {
            try {
                MessageSequenceService.AssignedMeta meta = messageSequenceService.assignOrReuse(chatMessage);
                chatMessage.setMsgId(meta.msgId());
                chatMessage.setSeq(meta.seq());

                // 1. 立即回执已送达（携带真实 msgId 与会话 seq）
                messageRouterService.sendAck(
                        senderChannel,
                        chatMessage.getReceiver(),
                        chatMessage.getAckId(),
                        meta.msgId(),
                        meta.seq()
                );

                // 重复重试包仅补发 ACK，不重复转发与落库
                if (meta.duplicate()) {
                    return;
                }

                // 2. 异步并行落库（不阻塞实时推送）
                businessExecutor.execute(() -> {
                    try {
                        messageRouterService.saveChatMessage(chatMessage);
                    } catch (Exception e) {
                        log.error("Async saveChatMessage failed: msgId={}, seq={}",
                                chatMessage.getMsgId(), chatMessage.getSeq(), e);
                    }
                });

                // 3. 立即转发给接收方及发送方的其他在线设备
                messageRouterService.routeAndForward(senderChannel, chatMessage, true);
            } catch (Exception e) {
                log.error("Handle ChatMessagePacket error: sender={}, receiver={}, type={}, ackId={}",
                        chatMessage.getSender(), chatMessage.getReceiver(),
                        chatMessage.getMessageType(), chatMessage.getAckId(), e);
            }
        });
    }
}
