package org.imtp.common.packet;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.CorruptedFrameException;
import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.Command;
import org.imtp.common.enums.MessageType;
import org.imtp.common.packet.base.Header;
import org.imtp.common.packet.base.Packet;
import org.imtp.common.utils.ConversationIdUtil;
import org.imtp.common.utils.JsonUtil;

import java.nio.charset.StandardCharsets;

/**
 * 统一聊天消息帧（Command.CHAT_MESSAGE = 0x20）
 *
 * Body 布局：
 * [1B messageType][8B ackId][8B msgId][8B seq][8B timestamp][4B metaLen][metaJson UTF-8][4B contentLen][content UTF-8]
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class ChatMessagePacket extends Packet {

    @JsonIgnore
    public static final int MAX_CONTENT_BYTES = 64 * 1024;
    private static final int MIN_BODY_LENGTH = 1 + 8 + 8 + 8 + 8 + 4 + 4;

    private MessageType messageType;
    private long ackId;
    private long msgId;
    private long seq;
    private long timestamp;
    private MessageMetadata contentMetadata;
    private String content;

    public ChatMessagePacket() {
        super();
    }

    public ChatMessagePacket(Header header) {
        super(header);
    }

    public ChatMessagePacket(
            MessageType messageType,
            String content,
            MessageMetadata contentMetadata,
            long sender,
            long receiver,
            long ackId,
            boolean groupFlag) {
        super(sender, receiver, Command.CHAT_MESSAGE, groupFlag);
        if (messageType == null) {
            throw new IllegalArgumentException("messageType must not be null");
        }
        if (content != null && content.getBytes(StandardCharsets.UTF_8).length > MAX_CONTENT_BYTES) {
            throw new IllegalArgumentException("Message content exceeds max length limit: " + MAX_CONTENT_BYTES);
        }
        this.messageType = messageType;
        this.content = content;
        this.contentMetadata = contentMetadata;
        this.ackId = ackId;
    }

    @Override
    public void encodeBodyAsByteBuf(ByteBuf byteBuf) {
        byteBuf.writeByte(this.messageType.getByteValue());
        byteBuf.writeLong(this.ackId);
        byteBuf.writeLong(this.msgId);
        byteBuf.writeLong(this.seq);
        byteBuf.writeLong(this.timestamp);

        if (this.contentMetadata == null) {
            byteBuf.writeInt(0);
        } else {
            byte[] metaBytes = JsonUtil.toJSONString(this.contentMetadata).getBytes(StandardCharsets.UTF_8);
            byteBuf.writeInt(metaBytes.length);
            byteBuf.writeBytes(metaBytes);
        }

        if (this.content == null || this.content.isEmpty()) {
            byteBuf.writeInt(0);
        } else {
            byte[] contentBytes = this.content.getBytes(StandardCharsets.UTF_8);
            byteBuf.writeInt(contentBytes.length);
            byteBuf.writeBytes(contentBytes);
        }
    }

    public static ChatMessagePacket decode(ByteBuf byteBuf, Header header) {
        if (byteBuf.readableBytes() < MIN_BODY_LENGTH) {
            throw new CorruptedFrameException("ChatMessagePacket body too short: " + byteBuf.readableBytes());
        }
        ChatMessagePacket packet = new ChatMessagePacket(header);
        byte typeCode = byteBuf.readByte();
        packet.messageType = MessageType.findByValue((int) typeCode);
        packet.ackId = byteBuf.readLong();
        packet.msgId = byteBuf.readLong();
        packet.seq = byteBuf.readLong();
        packet.timestamp = byteBuf.readLong();

        int metaLen = byteBuf.readInt();
        if (metaLen < 0 || metaLen > byteBuf.readableBytes()) {
            throw new CorruptedFrameException("Invalid metadata length: " + metaLen);
        }
        if (metaLen > 0) {
            byte[] metaBytes = new byte[metaLen];
            byteBuf.readBytes(metaBytes);
            packet.contentMetadata = JsonUtil.parseObject(metaBytes, MessageMetadata.class);
        }

        if (byteBuf.readableBytes() < 4) {
            throw new CorruptedFrameException("Missing content length field");
        }
        int contentLen = byteBuf.readInt();
        if (contentLen < 0 || contentLen > byteBuf.readableBytes()) {
            throw new CorruptedFrameException("Invalid content length: " + contentLen);
        }
        if (contentLen > 0) {
            byte[] contentBytes = new byte[contentLen];
            byteBuf.readBytes(contentBytes);
            packet.content = new String(contentBytes, StandardCharsets.UTF_8);
        }
        return packet;
    }

    @JsonIgnore
    public ChatMessagePacket withCurrentTimestamp() {
        this.timestamp = System.currentTimeMillis();
        return this;
    }

    @JsonIgnore
    public String conversationId() {
        return ConversationIdUtil.of(getSender(), getReceiver(), isGroup());
    }
}
