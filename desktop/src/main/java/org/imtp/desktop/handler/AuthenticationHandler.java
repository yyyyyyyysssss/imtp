package org.imtp.desktop.handler;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.packet.AuthenticationResponse;
import org.imtp.common.packet.base.Packet;
import org.imtp.common.packet.body.UserInfo;
import org.imtp.desktop.context.ClientContextHolder;
import org.imtp.desktop.context.DefaultClientUserChannelContext;

@Slf4j
@ChannelHandler.Sharable
public class AuthenticationHandler extends AbstractMessageModelHandler<Packet> {

    private ClientCmdHandlerHandler clientCmdHandlerHandler;

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Packet msg) {
        if (msg instanceof AuthenticationResponse authenticationResponse) {
            if (authenticationResponse.isAuthenticated()) {
                UserInfo userInfo = authenticationResponse.getUserInfo();
                DefaultClientUserChannelContext clientContext =
                        (DefaultClientUserChannelContext) ClientContextHolder.clientContext();
                clientContext.setUserInfo(userInfo);
                if (clientCmdHandlerHandler == null) {
                    this.clientCmdHandlerHandler = new ClientCmdHandlerHandler();
                }
                ctx.pipeline().addLast(clientCmdHandlerHandler).remove(this);
                ctx.pipeline().fireChannelActive();
            } else {
                log.warn("Login failed");
            }
            publishMessage(authenticationResponse);
        }
    }

    public void setClientCmdHandlerHandler(ChannelHandler channelHandler) {
        this.clientCmdHandlerHandler = (ClientCmdHandlerHandler) channelHandler;
    }

    public ClientCmdHandlerHandler getClientCmdHandlerHandler() {
        return clientCmdHandlerHandler;
    }
}
