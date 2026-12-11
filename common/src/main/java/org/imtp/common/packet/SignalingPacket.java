package org.imtp.common.packet;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.CorruptedFrameException;
import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.Command;
import org.imtp.common.enums.SignalingType;
import org.imtp.common.packet.base.Header;
import org.imtp.common.packet.base.Packet;

import java.nio.charset.StandardCharsets;

/**
 * 统一 WebRTC 信令帧（Command.SIGNALING = 0x21）
 *
 * Body 布局：
 * [1B signalingType][4B contentLen][content UTF-8]
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class SignalingPacket extends Packet {

    private SignalingType signalingType;
    private String content;

    public SignalingPacket() {
        super();
    }

    public SignalingPacket(Header header) {
        super(header);
    }

    public SignalingPacket(SignalingType signalingType, String content, long sender, long receiver, boolean groupFlag) {
        super(sender, receiver, Command.SIGNALING, groupFlag);
        if (signalingType == null) {
            throw new IllegalArgumentException("signalingType must not be null");
        }
        this.signalingType = signalingType;
        this.content = content;
    }

    @Override
    public void encodeBodyAsByteBuf(ByteBuf byteBuf) {
        byteBuf.writeByte(this.signalingType.getByteValue());
        if (this.content == null || this.content.isEmpty()) {
            byteBuf.writeInt(0);
            return;
        }
        byte[] bytes = this.content.getBytes(StandardCharsets.UTF_8);
        byteBuf.writeInt(bytes.length);
        byteBuf.writeBytes(bytes);
    }

    public static SignalingPacket decode(ByteBuf byteBuf, Header header) {
        if (byteBuf.readableBytes() < 5) {
            throw new CorruptedFrameException("SignalingPacket body too short: " + byteBuf.readableBytes());
        }
        SignalingPacket packet = new SignalingPacket(header);
        byte typeCode = byteBuf.readByte();
        packet.signalingType = SignalingType.findByValue((int) typeCode);

        int contentLen = byteBuf.readInt();
        if (contentLen < 0 || contentLen > byteBuf.readableBytes()) {
            throw new CorruptedFrameException("Invalid signaling content length: " + contentLen);
        }
        if (contentLen > 0) {
            byte[] bytes = new byte[contentLen];
            byteBuf.readBytes(bytes);
            packet.content = new String(bytes, StandardCharsets.UTF_8);
        }
        return packet;
    }
}
