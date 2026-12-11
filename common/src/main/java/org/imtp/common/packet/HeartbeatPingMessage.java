package org.imtp.common.packet;

import io.netty.buffer.ByteBuf;
import org.imtp.common.enums.Command;
import org.imtp.common.packet.base.Header;

/**
 * 心跳请求（Command.HEARTBEAT_PING = 127）
 */
public class HeartbeatPingMessage extends AbstractSystemMessage {

    public HeartbeatPingMessage() {
        super(0, 0, Command.HEARTBEAT_PING);
    }

    public HeartbeatPingMessage(ByteBuf byteBuf, Header header) {
        super(byteBuf, header);
    }

    @Override
    protected void encodeTail(ByteBuf byteBuf) {
    }

    @Override
    protected int getTailLength() {
        return 0;
    }
}
