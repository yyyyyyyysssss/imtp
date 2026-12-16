package org.imtp.common.packet.body;

import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.packet.MessageMetadata;

@Getter
@Setter
public class MessageInfo {

    private Long id;
    private Long clientMsgId;
    private Long senderUserId;
    private Long receiverUserId;
    private String conversationId;
    private Long seq;
    private Integer type;
    private String content;
    private MessageMetadata contentMetadata;
    private Long sendTime;
    private DeliveryMethod deliveryMethod;
    private String name;
    private String avatar;
}
