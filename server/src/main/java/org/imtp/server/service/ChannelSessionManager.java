package org.imtp.server.service;

import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.server.constant.ProjectConstant;
import org.imtp.server.context.ChannelContextHolder;
import org.imtp.server.context.ChannelSession;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;

/**
 * 统一管理 Channel 会话与用户在线状态的绑定/解绑
 */
@Slf4j
@Component
public class ChannelSessionManager {

    public static final AttributeKey<String> LOGIN_USER_KEY =
            AttributeKey.valueOf(ProjectConstant.CHANNEL_ATTR_LOGIN_USER);

    @Resource
    private UserStatusService userStatusService;

    @Resource(name = "imBusinessExecutor")
    private ExecutorService businessExecutor;

    public void bind(ChannelSession channelSession) {
        Channel channel = channelSession.channel();
        String userId = channelSession.userId();
        ChannelContextHolder.channelContext().addChannel(channelSession.id(), channelSession);
        channel.attr(LOGIN_USER_KEY).set(userId);
        log.info("User [{}] online, channelId={}", userId, channelSession.id());
        userStatusService.userOnline(userId, channelSession.id());
    }

    public void unbind(Channel channel) {
        if (channel == null) {
            return;
        }
        String channelId = channel.id().asLongText();
        String userId = channel.attr(LOGIN_USER_KEY).getAndSet(null);
        ChannelContextHolder.channelContext().removeChannel(channelId);
        if (userId == null || userId.isBlank()) {
            log.debug("Unauthenticated channel disconnected: {}", channelId);
            return;
        }
        log.info("User [{}] offline, channelId={}", userId, channelId);
        businessExecutor.execute(() -> {
            try {
                userStatusService.userOffline(userId, channelId);
            } catch (Exception e) {
                log.error("Failed to mark user [{}] offline in Redis", userId, e);
            }
        });
    }

    public String getLoginUserId(Channel channel) {
        return channel != null ? channel.attr(LOGIN_USER_KEY).get() : null;
    }
}
