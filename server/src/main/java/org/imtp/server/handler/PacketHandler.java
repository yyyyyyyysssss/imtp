package org.imtp.server.handler;

import io.netty.channel.ChannelHandlerContext;
import org.imtp.common.enums.Command;
import org.imtp.common.packet.base.Packet;

import java.util.Set;

/**
 * 协议指令策略处理器接口
 */
public interface PacketHandler {

    Set<Command> supportedCommands();

    void handle(ChannelHandlerContext ctx, Packet packet);
}
