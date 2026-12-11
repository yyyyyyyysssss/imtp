package org.imtp.common.packet.base;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.netty.buffer.ByteBuf;
import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.Command;
import org.imtp.common.utils.CRC16Util;

/**
 * IMTP 协议帧基类：单遍编码 + 零拷贝 CRC16 计算
 */
@Getter
@Setter
public abstract class Packet {

    protected Header header;

    /** 数据校验位（CRC-16-CCITT，2 字节，仅校验 Body） */
    protected short verify;

    public Packet() {
    }

    public Packet(long sender, long receiver, Command command, boolean groupFlag) {
        this(new Header(sender, receiver, command, groupFlag));
    }

    public Packet(long sender, long receiver, Command command) {
        this(new Header(sender, receiver, command, false));
    }

    public Packet(Header header) {
        this.header = header;
    }

    public void encodeAsByteBuf(ByteBuf byteBuf) {
        int headerStart = byteBuf.writerIndex();
        this.header.setLength(0);
        this.header.encodeAsByteBuf(byteBuf);

        int bodyStart = byteBuf.writerIndex();
        encodeBodyAsByteBuf(byteBuf);
        int bodyLength = byteBuf.writerIndex() - bodyStart;

        this.header.setLength(bodyLength);
        byteBuf.setInt(headerStart + Header.LENGTH_FIELD_OFFSET, bodyLength);

        this.verify = CRC16Util.calculateCRC(byteBuf, bodyStart, bodyLength);
        byteBuf.writeShort(this.verify);
    }

    public abstract void encodeBodyAsByteBuf(ByteBuf byteBuf);

    @JsonIgnore
    public boolean isGroup() {
        return this.header != null && this.header.isGroupFlag();
    }

    @JsonIgnore
    public Long getSender() {
        return this.header != null ? this.header.getSender() : null;
    }

    @JsonIgnore
    public Long getReceiver() {
        return this.header != null ? this.header.getReceiver() : null;
    }

    @JsonIgnore
    public Command getCommand() {
        return this.header != null ? this.header.getCmd() : null;
    }

    @JsonIgnore
    public Long realSender() {
        return this.isGroup() ? this.getReceiver() : this.getSender();
    }
}
