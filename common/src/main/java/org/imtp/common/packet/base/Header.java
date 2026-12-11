package org.imtp.common.packet.base;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.CorruptedFrameException;
import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.CodecType;
import org.imtp.common.enums.Command;
import org.imtp.common.enums.ProtocolVersion;

/**
 * 24字节定长协议头：
 * magic(1B=0xDF) | ver(1B) | sender(8B) | receiver(8B) | reserved(1B) | cmd(1B) | length(4B)
 *
 * reserved 位定义：
 * - bit 0: groupFlag (0=单聊, 1=群聊)
 * - bit 1..2: codecType (00=BINARY, 01=JSON, 10=PROTOBUF)
 * - bit 3: compressed (0=否, 1=是)
 * - bit 4..7: 保留
 */
@Getter
@Setter
public class Header {

    public static final byte MAGIC = (byte) 0xdf;
    public static final int HEAD_LENGTH = 24;
    public static final int LENGTH_FIELD_OFFSET = 20;

    private byte magic = MAGIC;
    private ProtocolVersion ver = ProtocolVersion.VER1;
    private long sender;
    private long receiver;
    private byte reserved;
    private Command cmd;
    private int length;

    @JsonIgnore
    private boolean groupFlag;

    @JsonIgnore
    private CodecType codecType = CodecType.BINARY;

    @JsonIgnore
    private boolean compressed;

    public Header() {
    }

    public Header(long sender, long receiver, Command cmd, boolean groupFlag) {
        this(ProtocolVersion.VER1, sender, receiver, cmd, 0, groupFlag);
    }

    public Header(ProtocolVersion ver, long sender, long receiver, Command cmd, int length) {
        this(ver, sender, receiver, cmd, length, false);
    }

    public Header(ProtocolVersion ver, long sender, long receiver, Command cmd, int length, boolean groupFlag) {
        this.ver = ver;
        this.sender = sender;
        this.receiver = receiver;
        this.cmd = cmd;
        this.length = length;
        this.groupFlag = groupFlag;
        this.codecType = CodecType.BINARY;
        this.compressed = false;
        syncReservedByte();
    }

    public Header(ByteBuf byteBuf) {
        this.magic = byteBuf.readByte();
        if (this.magic != MAGIC) {
            throw new CorruptedFrameException("Invalid magic number: 0x" + Integer.toHexString(this.magic & 0xFF));
        }

        byte v = byteBuf.readByte();
        this.ver = ProtocolVersion.find(v);
        if (this.ver == null) {
            throw new CorruptedFrameException("Unknown protocol version: " + v);
        }

        this.sender = byteBuf.readLong();
        this.receiver = byteBuf.readLong();
        this.reserved = byteBuf.readByte();

        byte c = byteBuf.readByte();
        this.cmd = Command.find(c);
        if (this.cmd == null) {
            throw new CorruptedFrameException("Unsupported protocol command: " + c);
        }

        this.length = byteBuf.readInt();
        parseReservedByte();
    }

    public void setReserved(byte reserved) {
        this.reserved = reserved;
        parseReservedByte();
    }

    public void setGroupFlag(boolean groupFlag) {
        this.groupFlag = groupFlag;
        syncReservedByte();
    }

    public void setCodecType(CodecType codecType) {
        this.codecType = codecType == null ? CodecType.BINARY : codecType;
        syncReservedByte();
    }

    public void setCompressed(boolean compressed) {
        this.compressed = compressed;
        syncReservedByte();
    }

    private void parseReservedByte() {
        this.groupFlag = (this.reserved & 0x01) == 1;
        this.codecType = CodecType.find((this.reserved >>> 1) & 0x03);
        this.compressed = ((this.reserved >>> 3) & 0x01) == 1;
    }

    private void syncReservedByte() {
        int val = 0;
        if (this.groupFlag) {
            val |= 0x01;
        }
        CodecType ct = this.codecType == null ? CodecType.BINARY : this.codecType;
        val |= (ct.getCode() & 0x03) << 1;
        if (this.compressed) {
            val |= 0x08;
        }
        this.reserved = (byte) val;
    }

    public void encodeAsByteBuf(ByteBuf byteBuf) {
        if (this.magic != MAGIC) {
            throw new IllegalStateException("Invalid magic number: 0x" + Integer.toHexString(this.magic & 0xFF));
        }
        syncReservedByte();
        byteBuf.writeByte(this.magic);
        byteBuf.writeByte(this.ver.getVer());
        byteBuf.writeLong(this.sender);
        byteBuf.writeLong(this.receiver);
        byteBuf.writeByte(this.reserved);
        byteBuf.writeByte(this.cmd.getCmdCode());
        byteBuf.writeInt(this.length);
    }

    public static int headLength() {
        return HEAD_LENGTH;
    }
}
