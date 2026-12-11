package org.imtp.common.packet;

import io.netty.buffer.ByteBuf;
import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.Command;
import org.imtp.common.enums.MessageState;
import org.imtp.common.packet.base.Header;

/**
 * 消息状态回执（Command.MSG_RES = -1）
 *
 * Tail 布局：[1B state][8B ackId][8B msgId][8B seq]
 */
@Getter
@Setter
public class MessageStateResponse extends AbstractSystemMessage {

    private MessageState state;
    private Long ackId;
    private Long msgId;
    private Long seq;

    public MessageStateResponse() {
        super();
    }

    public MessageStateResponse(MessageState state, ChatMessagePacket message) {
        this(state, message.getReceiver(), message.getAckId(), message.getMsgId(), message.getSeq());
    }

    public MessageStateResponse(ByteBuf byteBuf, Header header) {
        super(byteBuf, header);
        byte res = byteBuf.readByte();
        this.state = MessageState.find(res);
        this.ackId = byteBuf.readLong();
        this.msgId = byteBuf.readLong();
        this.seq = byteBuf.readLong();
    }

    public MessageStateResponse(MessageState state, long receiver, long ackId) {
        this(state, receiver, ackId, 0L, 0L);
    }

    public MessageStateResponse(MessageState state, long receiver, long ackId, long msgId, long seq) {
        super(0, receiver, Command.MSG_RES);
        this.state = state;
        this.ackId = ackId;
        this.msgId = msgId;
        this.seq = seq;
    }

    @Override
    protected void encodeTail(ByteBuf byteBuf) {
        byteBuf.writeByte((byte) state.ordinal());
        byteBuf.writeLong(ackId != null ? ackId : 0L);
        byteBuf.writeLong(msgId != null ? msgId : 0L);
        byteBuf.writeLong(seq != null ? seq : 0L);
    }

    @Override
    protected int getTailLength() {
        return 25;
    }
}
