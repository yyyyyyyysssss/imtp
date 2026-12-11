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

    private volatile ClientCmdHandlerHandler clientCmdHandlerHandler;

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Packet msg) {
        if (msg instanceof AuthenticationResponse authenticationResponse) {
            if (authenticationResponse.isAuthenticated()) {
                UserInfo userInfo = authenticationResponse.getUserInfo();
                DefaultClientUserChannelContext clientContext =
                        (DefaultClientUserChannelContext) ClientContextHolder.clientContext();
                boolean isReconnect = this.clientCmdHandlerHandler != null;
                if (clientContext != null) {
                    clientContext.setUserInfo(userInfo);
                }
                if (this.clientCmdHandlerHandler == null) {
                    this.clientCmdHandlerHandler = new ClientCmdHandlerHandler();
                }
                ctx.pipeline().addLast(this.clientCmdHandlerHandler).remove(this);
                ctx.pipeline().fireChannelActive();
                if (clientContext != null && clientContext.client() != null) {
                    clientContext.client().notifyAuthenticated(isReconnect);
                }
            } else {
                log.warn("IMTP authentication failed");
            }
            publishMessage(authenticationResponse);
        }
    }

    public void setClientCmdHandlerHandler(ChannelHandler channelHandler) {
        if (channelHandler instanceof ClientCmdHandlerHandler handler) {
            this.clientCmdHandlerHandler = handler;
        }
    }

    public ClientCmdHandlerHandler getClientCmdHandlerHandler() {
        return clientCmdHandlerHandler;
    }
}
