package org.imtp.server.handler;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.Command;
import org.imtp.common.enums.MessageState;
import org.imtp.common.packet.ChatMessagePacket;
import org.imtp.common.packet.base.Packet;
import org.imtp.common.packet.common.MessageSaveResult;
import org.imtp.server.service.ChannelSessionManager;
import org.imtp.server.service.MessageRouterService;
import org.imtp.server.service.MessageSequenceService;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * 统一聊天消息处理器（Command.CHAT_MESSAGE）：
 * - 强制以当前连接认证身份覆盖 sender，防止 TCP 伪造发送者
 * - 单次 Redis Lua 原子完成 ackId 热路径去重 + msgId/seq 分配
 * - 先同步落库确认（依赖 DB uk_sender_client_msg 保障最终幂等），落库成功后再回执 ACK 并转发；
 * 落库失败则清理未提交去重键并返回 FAILED，彻底杜绝 ACK 成功但消息丢失或幽灵推送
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

                // 命中 Redis 幂等去重：原消息已确认落库，直接补发 DELIVERED ACK，不重复落库与转发
                if (meta.duplicate()) {
                    messageRouterService.sendAck(
                            senderChannel,
                            chatMessage.getReceiver(),
                            chatMessage.getAckId(),
                            meta.msgId(),
                            meta.seq());
                    return;
                }

                // 1. 先同步落库确认（虚拟线程执行，不阻塞 Netty EventLoop；事务提交前不写入 Redis 去重键）
                MessageSaveResult saved = messageRouterService.saveChatMessage(chatMessage);
                if (saved == null || saved.getMsgId() == null) {
                    // 落库失败：由于未提前写入 Redis 去重键，不会污染后续重发；直接返回 FAILED，不转发给接收方
                    messageRouterService.sendAck(
                            senderChannel,
                            MessageState.FAILED,
                            chatMessage.getReceiver(),
                            chatMessage.getAckId(),
                            0L,
                            0L);
                    log.warn("Message persistence failed, sent FAILED ack: sender={}, receiver={}, ackId={}",
                            chatMessage.getSender(), chatMessage.getReceiver(), chatMessage.getAckId());
                    return;
                }

                long finalMsgId = saved.getMsgId();
                long finalSeq = saved.getSeq() != null ? saved.getSeq() : meta.seq();
                chatMessage.setMsgId(finalMsgId);
                chatMessage.setSeq(finalSeq);

                // 2. 数据库事务提交成功后，才写入/回填 Redis 24h 去重缓存（彻底杜绝未提交前误返假 ACK）
                messageSequenceService.cacheDedup(
                        chatMessage.getSender() != null ? chatMessage.getSender() : 0L,
                        chatMessage.getAckId(),
                        finalMsgId,
                        finalSeq);

                // 命中数据库 uk_sender_client_msg 最终幂等（并发重发或超过 Redis TTL）：补发原消息 ACK，不重复转发
                if (saved.isDuplicate()) {
                    messageRouterService.sendAck(
                            senderChannel,
                            chatMessage.getReceiver(),
                            chatMessage.getAckId(),
                            finalMsgId,
                            finalSeq);
                    return;
                }

                // 3. 确认持久化成功后，立即回执已送达 ACK（携带真实 msgId 与会话 seq）
                messageRouterService.sendAck(
                        senderChannel,
                        chatMessage.getReceiver(),
                        chatMessage.getAckId(),
                        finalMsgId,
                        finalSeq);
                // 4. 转发给接收方及发送方的其他在线设备
                messageRouterService.routeAndForward(senderChannel, chatMessage, true);
            } catch (Exception e) {
                log.error("Handle ChatMessagePacket error: sender={}, receiver={}, type={}, ackId={}",
                        chatMessage.getSender(), chatMessage.getReceiver(),
                        chatMessage.getMessageType(), chatMessage.getAckId(), e);
            }
        });
    }
}
