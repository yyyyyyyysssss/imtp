package org.imtp.server.handler;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.Command;
import org.imtp.common.packet.AuthenticationRequest;
import org.imtp.common.packet.AuthenticationResponse;
import org.imtp.common.packet.base.Packet;
import org.imtp.common.packet.body.UserInfo;
import org.imtp.common.response.Result;
import org.imtp.common.utils.JsonUtil;
import org.imtp.server.context.ChannelSession;
import org.imtp.server.context.IMChannelSession;
import org.imtp.server.context.WebSocketChannelSession;
import org.imtp.server.restclient.ChatApi;
import org.imtp.server.service.ChannelSessionManager;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;

/**
 * 首帧鉴权处理器：
 * - 位于静态 Pipeline 中 IdleStateHandler 之后
 * - 鉴权 HTTP 调用在虚拟线程池异步执行，不阻塞 Netty EventLoop
 * - 鉴权成功后仅移除自身（不再动态 addLast 业务 Handler）
 * - 鉴权失败、非法首帧或未认证读超时立即关闭连接
 */
@Slf4j
@Component
@ChannelHandler.Sharable
public class AuthenticationHandler extends SimpleChannelInboundHandler<Object> {

    public static final AuthenticationResponse DENY = new AuthenticationResponse(false);

    @Resource
    private ChatApi chatApi;

    @Resource
    private ChannelSessionManager sessionManager;

    @Resource(name = "imBusinessExecutor")
    private ExecutorService businessExecutor;

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof TextWebSocketFrame frame) {
            String token = frame.text();
            if (token == null || token.isBlank()) {
                rejectAndClose(ctx, true);
                return;
            }
            authenticateAsync(ctx, token, true);
            return;
        }

        if (msg instanceof Packet packet) {
            if (packet.getCommand() != Command.AUTHORIZATION_REQ || !(packet instanceof AuthenticationRequest authReq)) {
                log.warn("Reject non-auth first frame before authentication: cmd={}, channel={}",
                        packet.getCommand(), ctx.channel().id().asLongText());
                rejectAndClose(ctx, false);
                return;
            }
            String token = authReq.getToken();
            if (token == null || token.isBlank()) {
                rejectAndClose(ctx, false);
                return;
            }
            authenticateAsync(ctx, token, false);
            return;
        }

        log.warn("Reject unknown message type before authentication: {}", msg.getClass().getSimpleName());
        ctx.close();
    }

    private void authenticateAsync(ChannelHandlerContext ctx, String token, boolean isWebSocket) {
        businessExecutor.execute(() -> {
            try {
                Result<UserInfo> result = chatApi.tokenValid(token);
                if (!ctx.channel().isActive()) {
                    return;
                }
                if (result != null && result.isSucceed() && result.getData() != null) {
                    UserInfo userInfo = result.getData();
                    ChannelSession session = isWebSocket
                            ? new WebSocketChannelSession(ctx.channel(), userInfo.getId().toString())
                            : new IMChannelSession(ctx.channel(), userInfo.getId().toString());
                    sessionManager.bind(session);

                    AuthenticationResponse response = new AuthenticationResponse(true, userInfo);
                    ctx.channel().eventLoop().execute(() -> {
                        if (!ctx.channel().isActive()) {
                            return;
                        }
                        if (ctx.pipeline().get(AuthenticationHandler.class) != null) {
                            ctx.pipeline().remove(this);
                        }
                        if (isWebSocket) {
                            ctx.channel().writeAndFlush(new TextWebSocketFrame(JsonUtil.toJSONString(response)));
                        } else {
                            ctx.channel().writeAndFlush(response);
                        }
                    });
                } else {
                    rejectAndClose(ctx, isWebSocket);
                }
            } catch (Exception e) {
                log.error("Authentication error on channel {}", ctx.channel().id().asLongText(), e);
                rejectAndClose(ctx, isWebSocket);
            }
        });
    }

    private void rejectAndClose(ChannelHandlerContext ctx, boolean isWebSocket) {
        if (!ctx.channel().isActive()) {
            return;
        }
        Object denyMsg = isWebSocket
                ? new TextWebSocketFrame(JsonUtil.toJSONString(DENY))
                : DENY;
        ctx.channel().writeAndFlush(denyMsg).addListener(ChannelFutureListener.CLOSE);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent event && event.state() == IdleState.READER_IDLE) {
            log.warn("Closing unauthenticated idle channel: {}", ctx.channel().id().asLongText());
            ctx.close();
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.error("AuthenticationHandler exception on channel {}", ctx.channel().id().asLongText(), cause);
        sessionManager.unbind(ctx.channel());
        ctx.close();
    }
}
