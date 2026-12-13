package org.imtp.common.packet;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.CorruptedFrameException;
import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.Command;
import org.imtp.common.enums.SystemNotifyType;
import org.imtp.common.packet.base.Header;
import org.imtp.common.packet.base.Packet;

import java.nio.charset.StandardCharsets;

/**
 * 统一系统通知帧（Command.SYSTEM_NOTIFY = 0x22）
 * <p>
 * Body 布局：
 * [1B notifyType][4B contentLen][content UTF-8 JSON]
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class SystemNotifyPacket extends Packet {

    private SystemNotifyType notifyType;
    private String content;

    public SystemNotifyPacket() {
        super();
    }

    public SystemNotifyPacket(Header header) {
        super(header);
    }

    public SystemNotifyPacket(SystemNotifyType notifyType, String content, long sender, long receiver) {
        super(sender, receiver, Command.SYSTEM_NOTIFY, false);
        if (notifyType == null) {
            throw new IllegalArgumentException("notifyType must not be null");
        }
        this.notifyType = notifyType;
        this.content = content;
    }

    @Override
    public void encodeBodyAsByteBuf(ByteBuf byteBuf) {
        byteBuf.writeByte(this.notifyType.getByteValue());
        if (this.content == null || this.content.isEmpty()) {
            byteBuf.writeInt(0);
            return;
        }
        byte[] bytes = this.content.getBytes(StandardCharsets.UTF_8);
        byteBuf.writeInt(bytes.length);
        byteBuf.writeBytes(bytes);
    }

    public static SystemNotifyPacket decode(ByteBuf byteBuf, Header header) {
        if (byteBuf.readableBytes() < 5) {
            throw new CorruptedFrameException("SystemNotifyPacket body too short: " + byteBuf.readableBytes());
        }
        SystemNotifyPacket packet = new SystemNotifyPacket(header);
        byte typeCode = byteBuf.readByte();
        packet.notifyType = SystemNotifyType.findByValue((int) typeCode);

        int contentLen = byteBuf.readInt();
        if (contentLen < 0 || contentLen > byteBuf.readableBytes()) {
            throw new CorruptedFrameException("Invalid system notify content length: " + contentLen);
        }
        if (contentLen > 0) {
            byte[] bytes = new byte[contentLen];
            byteBuf.readBytes(bytes);
            packet.content = new String(bytes, StandardCharsets.UTF_8);
        }
        return packet;
    }
}
