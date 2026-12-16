package org.imtp.server.service;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.netty.channel.Channel;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.MessageState;
import org.imtp.common.packet.ChatMessagePacket;
import org.imtp.common.packet.MessageStateResponse;
import org.imtp.common.packet.base.Packet;
import org.imtp.common.packet.common.MessageDTO;
import org.imtp.common.packet.common.MessageSaveResult;
import org.imtp.common.response.Result;
import org.imtp.server.config.RedisWrapper;
import org.imtp.server.context.ChannelContextHolder;
import org.imtp.server.context.ChannelSession;
import org.imtp.server.mq.ForwardMessage;
import org.imtp.server.restclient.ChatApi;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 统一消息路由、多端同步、集群转发与持久化服务
 * （由虚拟线程池异步调用，严禁在 Netty EventLoop 中同步阻塞执行）
 */
@Slf4j
@Service
public class MessageRouterService {

    private static final long GROUP_MEMBERS_CACHE_TTL_MS = 30_000L;
    private final Map<String, CachedGroupMembers> groupMembersCache = new ConcurrentHashMap<>();

    private record CachedGroupMembers(List<String> userIds, long expireAt) {
    }

    @Resource
    private UserStatusService userStatusService;

    @Resource
    private ChatApi chatApi;

    @Resource
    private RedisWrapper redisWrapper;

    /**
     * 路由并转发消息：本机直推 + 非本机通过 Redis Pub/Sub 集群转发
     *
     * @param senderChannel          发送方 Channel（不会回推给该连接本身）
     * @param packet                 待转发协议帧
     * @param syncSenderOtherDevices 单聊时是否同步给发送者的其他在线设备
     */
    public void routeAndForward(Channel senderChannel, Packet packet, boolean syncSenderOtherDevices) {
        log.debug("Forward packet from [{}] to [{}] cmd [{}]",
                packet.getSender(), packet.getReceiver(), packet.getCommand());

        List<String> targetUserIds = resolveReceiverUserIds(packet, syncSenderOtherDevices);
        if (targetUserIds.isEmpty()) {
            return;
        }

        String senderChannelId = senderChannel.id().asLongText();
        List<String> remoteChannelIds = new ArrayList<>();
        Map<String, Set<String>> activeMap = userStatusService.fetchActiveChannelIdByUserIds(targetUserIds);

        for (Set<String> channelIds : activeMap.values()) {
            if (channelIds == null || channelIds.isEmpty()) {
                continue;
            }
            for (String channelId : channelIds) {
                if (channelId.equals(senderChannelId)) {
                    continue;
                }
                ChannelSession session = ChannelContextHolder.channelContext().getChannel(channelId);
                if (session != null && session.isActive()) {
                    session.sendMessage(packet);
                } else {
                    remoteChannelIds.add(channelId);
                }
            }
        }

        if (!remoteChannelIds.isEmpty()) {
            redisWrapper.publishMsg(ForwardMessage.of(remoteChannelIds, packet));
        }
    }

    public void sendAck(Channel senderChannel, Long receiver, Long ackId, Long msgId, Long seq) {
        sendAck(senderChannel, MessageState.DELIVERED, receiver, ackId, msgId, seq);
    }

    public void sendAck(Channel senderChannel, MessageState state, Long receiver, Long ackId, Long msgId, Long seq) {
        ChannelSession session = ChannelContextHolder.channelContext().getChannel(senderChannel);
        if (session != null && session.isActive()) {
            session.sendMessage(new MessageStateResponse(state, receiver, ackId, msgId, seq));
        }
    }

    @CircuitBreaker(name = "commonBreaker", fallbackMethod = "saveChatMessageFallback")
    public MessageSaveResult saveChatMessage(ChatMessagePacket packet) {
        MessageDTO dto = new MessageDTO(packet);
        Result<MessageSaveResult> result = chatApi.message(dto);
        if (result != null && result.isSucceed() && result.getData() != null) {
            log.debug("Save message succeed: id={}, seq={}, duplicate={}",
                    result.getData().getMsgId(), result.getData().getSeq(), result.getData().isDuplicate());
            return result.getData();
        }
        log.error("Save message failed: {}", result != null ? result.getMessage() : "null response");
        return null;
    }

    @SuppressWarnings("unused")
    private MessageSaveResult saveChatMessageFallback(ChatMessagePacket packet, Throwable throwable) {
        log.error("Save message circuit breaker fallback: ackId={}, err={}",
                packet.getAckId(), throwable.getMessage());
        return null;
    }

    @CircuitBreaker(name = "commonBreaker", fallbackMethod = "fetchGroupUserIdsFallback")
    public List<String> fetchGroupUserIds(String groupId) {
        long now = System.currentTimeMillis();
        CachedGroupMembers cached = groupMembersCache.get(groupId);
        if (cached != null && cached.expireAt() > now) {
            return cached.userIds();
        }
        Result<List<String>> result = chatApi.userIds(groupId);
        if (result != null && result.isSucceed() && result.getData() != null) {
            List<String> members = List.copyOf(result.getData());
            groupMembersCache.put(groupId, new CachedGroupMembers(members, now + GROUP_MEMBERS_CACHE_TTL_MS));
            return members;
        }
        return List.of();
    }

    @SuppressWarnings("unused")
    private List<String> fetchGroupUserIdsFallback(String groupId, Throwable throwable) {
        log.error("Fetch group userIds fallback: groupId={}, err={}", groupId, throwable.getMessage());
        return List.of();
    }

    private List<String> resolveReceiverUserIds(Packet packet, boolean syncSenderOtherDevices) {
        if (packet.isGroup()) {
            return fetchGroupUserIds(packet.getReceiver().toString());
        }
        String receiverId = packet.getReceiver().toString();
        if (syncSenderOtherDevices && packet.getSender() != null && !packet.getSender().equals(packet.getReceiver())) {
            return List.of(receiverId, packet.getSender().toString());
        }
        return List.of(receiverId);
    }
}
