package org.imtp.server.mq;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.Command;
import org.imtp.common.packet.*;
import org.imtp.common.packet.base.Packet;
import org.imtp.common.utils.JsonUtil;

import java.io.Serial;
import java.io.Serializable;
import java.util.List;

/**
 * 集群跨节点转发显式信封 DTO（纯 JSON，无 Jackson @class 类名耦合）
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class ForwardMessage implements Serializable {

    @Serial
    private static final long serialVersionUID = 2L;

    private List<String> channelIds;
    private Command cmd;
    private String payloadJson;

    public ForwardMessage() {
    }

    public ForwardMessage(List<String> channelIds, Command cmd, String payloadJson) {
        this.channelIds = channelIds;
        this.cmd = cmd;
        this.payloadJson = payloadJson;
    }

    public static ForwardMessage of(List<String> channelIds, Packet packet) {
        return new ForwardMessage(channelIds, packet.getCommand(), JsonUtil.toJSONString(packet));
    }

    @JsonIgnore
    public Packet toPacket() {
        if (cmd == null || payloadJson == null) {
            return null;
        }
        return switch (cmd) {
            case CHAT_MESSAGE -> JsonUtil.parseObject(payloadJson, ChatMessagePacket.class);
            case SIGNALING -> JsonUtil.parseObject(payloadJson, SignalingPacket.class);
            case SYSTEM_NOTIFY -> JsonUtil.parseObject(payloadJson, SystemNotifyPacket.class);
            case MSG_RES -> JsonUtil.parseObject(payloadJson, MessageStateResponse.class);
            case AUTHORIZATION_RES -> JsonUtil.parseObject(payloadJson, AuthenticationResponse.class);
            case HEARTBEAT_PING -> new HeartbeatPingMessage();
            case HEARTBEAT_PONG -> new HeartbeatPongMessage();
            default -> null;
        };
    }

    @Override
    public String toString() {
        return "ForwardMessage{channelIds=" + channelIds + ", cmd=" + cmd + '}';
    }
}
