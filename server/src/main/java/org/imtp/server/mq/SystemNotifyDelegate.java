package org.imtp.server.mq;

import lombok.extern.slf4j.Slf4j;
import org.imtp.common.packet.SystemNotifyPacket;
import org.imtp.common.packet.common.SystemNotifyEvent;
import org.imtp.common.utils.JsonUtil;
import org.imtp.server.context.ChannelContextHolder;
import org.imtp.server.context.ChannelSession;
import org.imtp.server.service.UserStatusService;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 接收来自 api 服务的系统通知广播（如 SESSION_READ / SESSION_DELETE），
 * 推送给本节点上该用户的所有在线连接（Desktop TCP + Web WebSocket）。
 */
@Slf4j
public class SystemNotifyDelegate {

    private final UserStatusService userStatusService;

    public SystemNotifyDelegate(UserStatusService userStatusService) {
        this.userStatusService = userStatusService;
    }

    public void handleNotify(String message) {
        if (message == null || message.isBlank()) {
            return;
        }
        try {
            SystemNotifyEvent event = JsonUtil.parseObject(message, SystemNotifyEvent.class);
            if (event == null || event.getTargetUserId() == null || event.getNotifyType() == null) {
                return;
            }
            Long uid = event.getTargetUserId();
            Map<String, Set<String>> activeMap = userStatusService.fetchActiveChannelIdByUserIds(List.of(uid.toString()));
            Set<String> channelIds = activeMap != null ? activeMap.get(uid.toString()) : null;
            if (channelIds == null || channelIds.isEmpty()) {
                return;
            }
            SystemNotifyPacket packet = new SystemNotifyPacket(event.getNotifyType(), event.getContent(), uid, uid);
            for (String channelId : channelIds) {
                ChannelSession session = ChannelContextHolder.channelContext().getChannel(channelId);
                if (session != null && session.isActive()) {
                    session.sendMessage(packet);
                }
            }
        } catch (Exception e) {
            log.error("Failed to handle SystemNotifyEvent: {}", message, e);
        }
    }
}
