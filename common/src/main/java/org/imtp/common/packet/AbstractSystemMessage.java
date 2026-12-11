package org.imtp.common.packet;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.CorruptedFrameException;
import org.imtp.common.enums.Command;
import org.imtp.common.packet.base.Header;
import org.imtp.common.packet.base.Packet;

import java.nio.charset.StandardCharsets;

/**
 * 系统控制消息抽象类
 */
public abstract class AbstractSystemMessage extends Packet {

    protected String text;

    public AbstractSystemMessage() {
        super();
    }

    public AbstractSystemMessage(long sender, long receiver, Command command) {
        super(sender, receiver, command);
    }

    public AbstractSystemMessage(ByteBuf byteBuf, Header header) {
        super(header);
        int tailLength = getTailLength();
        int remaining = byteBuf.readableBytes();
        if (remaining < tailLength) {
            throw new CorruptedFrameException("System message body shorter than tail: " + remaining + " < " + tailLength);
        }
        int textLength = remaining - tailLength;
        if (textLength > 0) {
            byte[] bytes = new byte[textLength];
            byteBuf.readBytes(bytes);
            this.text = new String(bytes, StandardCharsets.UTF_8);
        }
    }

    @Override
    public void encodeBodyAsByteBuf(ByteBuf byteBuf) {
        if (this.text != null && !this.text.isEmpty()) {
            byteBuf.writeBytes(this.text.getBytes(StandardCharsets.UTF_8));
        }
        encodeTail(byteBuf);
    }

    protected abstract void encodeTail(ByteBuf byteBuf);

    @JsonIgnore
    protected abstract int getTailLength();
}
