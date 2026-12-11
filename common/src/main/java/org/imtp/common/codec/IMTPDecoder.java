package org.imtp.common.codec;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.CorruptedFrameException;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.packet.base.Header;
import org.imtp.common.packet.base.Packet;
import org.imtp.common.utils.CRC16Util;

import java.util.List;

/**
 * IMTP 二进制帧解码器：
 * - 支持半包/粘包拆帧
 * - 校验魔数、版本、指令、帧长上下界及 CRC-16-CCITT
 * - 零拷贝切片直接解码为强类型 Packet
 */
@Slf4j
public class IMTPDecoder extends ByteToMessageDecoder {

    public static final int DEFAULT_MAX_FRAME_LENGTH = 10 * 1024 * 1024;
    private static final int CRC_LENGTH = 2;

    private final int maxFrameLength;

    public IMTPDecoder() {
        this(DEFAULT_MAX_FRAME_LENGTH);
    }

    public IMTPDecoder(int maxFrameLength) {
        if (maxFrameLength <= 0) {
            throw new IllegalArgumentException("maxFrameLength must be positive: " + maxFrameLength);
        }
        this.maxFrameLength = maxFrameLength;
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        if (in.readableBytes() < Header.headLength()) {
            return;
        }
        in.markReaderIndex();

        Header header = new Header(in);
        int bodyLength = header.getLength();
        if (bodyLength < 0 || bodyLength > maxFrameLength) {
            throw new CorruptedFrameException(
                    "Invalid frame body length: " + bodyLength + " (max=" + maxFrameLength + ")");
        }

        // 剩余可读字节不足 body + 2B CRC，等待下次数据到达
        if (in.readableBytes() < bodyLength + CRC_LENGTH) {
            in.resetReaderIndex();
            return;
        }

        int bodyStart = in.readerIndex();
        short expectedCrc = CRC16Util.calculateCRC(in, bodyStart, bodyLength);
        ByteBuf bodySlice = in.readSlice(bodyLength);
        short receivedCrc = in.readShort();

        if (expectedCrc != receivedCrc) {
            log.warn("CRC mismatch: cmd={}, expected={}, received={}",
                    header.getCmd(), expectedCrc, receivedCrc);
            throw new CorruptedFrameException(
                    "CRC mismatch: expected " + expectedCrc + ", received " + receivedCrc);
        }

        Packet packet = PacketCodec.decode(header, bodySlice);
        packet.setVerify(receivedCrc);
        out.add(packet);
    }
}
