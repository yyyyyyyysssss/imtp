package org.imtp.common.packet;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.Command;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.enums.MessageType;
import org.imtp.common.enums.SignalingType;

/**
 * WebSocket 上行 JSON 帧模型（两层解耦：cmd 指定大类指令，msgType/signalType 指定子类型）
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class WebSocketMessage {

    private Command cmd;
    private Long ackId;
    private MessageType msgType;
    private SignalingType signalType;
    private Long sender;
    private Long receiver;
    private DeliveryMethod deliveryMethod;
    private String content;
    private MessageMetadata contentMetadata;

    @Override
    public String toString() {
        return "WebSocketMessage{" +
                "cmd=" + cmd +
                ", ackId=" + ackId +
                ", msgType=" + msgType +
                ", signalType=" + signalType +
                ", sender=" + sender +
                ", receiver=" + receiver +
                ", deliveryMethod=" + deliveryMethod +
                ", content='" + content + '\'' +
                ", contentMetadata=" + contentMetadata +
                '}';
    }
}
