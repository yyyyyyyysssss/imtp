package org.imtp.server.mq;

import lombok.extern.slf4j.Slf4j;
import org.imtp.common.packet.base.Packet;
import org.imtp.common.utils.JsonUtil;
import org.imtp.server.context.ChannelContextHolder;
import org.imtp.server.context.ChannelSession;

@Slf4j
public class ChatMessageDelegate implements MessageDelegate {

    @Override
    public void handleMessage(String message) {
        if (message == null || message.isBlank()) {
            return;
        }
        try {
            ForwardMessage forwardMessage = JsonUtil.parseObject(message, ForwardMessage.class);
            handleMessage(forwardMessage);
        } catch (Exception e) {
            log.error("Failed to parse cluster ForwardMessage: {}", message, e);
        }
    }

    @Override
    public void handleMessage(ForwardMessage forwardMessage) {
        if (forwardMessage == null || forwardMessage.getChannelIds() == null || forwardMessage.getChannelIds().isEmpty()) {
            return;
        }
        Packet packet = forwardMessage.toPacket();
        if (packet == null) {
            log.warn("Unable to reconstruct Packet from ForwardMessage: cmd={}", forwardMessage.getCmd());
            return;
        }
        for (String channelId : forwardMessage.getChannelIds()) {
            ChannelSession channel = ChannelContextHolder.channelContext().getChannel(channelId);
            if (channel != null && channel.isActive()) {
                channel.sendMessage(packet);
            }
        }
    }
}
