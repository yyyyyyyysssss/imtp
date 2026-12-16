package org.imtp.common.packet.common;

import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.packet.ChatMessagePacket;
import org.imtp.common.packet.MessageMetadata;
import org.imtp.common.utils.ConversationIdUtil;

/**
 * 内部消息持久化 DTO（server -> api）
 */
@Getter
@Setter
public class MessageDTO {

    private Long id;
    private Long clientMsgId;
    private Long senderUserId;
    private Long receiverUserId;
    private String conversationId;
    private Long seq;
    private Integer type;
    private String content;
    private MessageMetadata contentMetadata;
    private DeliveryMethod deliveryMethod;

    public MessageDTO() {
    }

    public MessageDTO(ChatMessagePacket packet) {
        this.id = packet.getMsgId() > 0 ? packet.getMsgId() : null;
        this.clientMsgId = packet.getAckId() > 0 ? packet.getAckId() : null;
        this.senderUserId = packet.getSender();
        this.receiverUserId = packet.getReceiver();
        this.conversationId = ConversationIdUtil.of(packet.getSender(), packet.getReceiver(), packet.isGroup());
        this.seq = packet.getSeq() > 0 ? packet.getSeq() : null;
        this.type = packet.getMessageType().getValue();
        this.content = packet.getContent();
        this.contentMetadata = packet.getContentMetadata();
        this.deliveryMethod = packet.isGroup() ? DeliveryMethod.GROUP : DeliveryMethod.SINGLE;
    }
}
