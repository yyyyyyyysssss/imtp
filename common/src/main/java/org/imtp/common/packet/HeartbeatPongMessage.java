package org.imtp.common.packet;

import io.netty.buffer.ByteBuf;
import org.imtp.common.enums.Command;
import org.imtp.common.packet.base.Header;

/**
 * 心跳响应（Command.HEARTBEAT_PONG = -127）
 */
public class HeartbeatPongMessage extends AbstractSystemMessage {

    public HeartbeatPongMessage() {
        super(0, 0, Command.HEARTBEAT_PONG);
    }

    public HeartbeatPongMessage(ByteBuf byteBuf, Header header) {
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
