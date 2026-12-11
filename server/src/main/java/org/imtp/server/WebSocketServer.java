package org.imtp.server;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.codec.http.websocketx.extensions.compression.WebSocketServerCompressionHandler;
import io.netty.handler.timeout.IdleStateHandler;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.server.handler.AuthenticationHandler;
import org.imtp.server.handler.PacketDispatchHandler;
import org.imtp.server.handler.WebSocketAdapterHandler;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * WebSocket 接入服务（/im）
 */
@Component
@Slf4j
public class WebSocketServer implements SmartLifecycle {

    private EventLoopGroup bossEventLoopGroup;
    private EventLoopGroup workEventLoopGroup;
    private ChannelFuture channelFuture;

    @Resource
    private ServerProperties serverProperties;

    @Resource
    private AuthenticationHandler authenticationHandler;

    @Resource
    private WebSocketAdapterHandler webSocketAdapterHandler;

    @Resource
    private PacketDispatchHandler packetDispatchHandler;

    private volatile boolean isRunning = false;

    @Override
    public void start() {
        bossEventLoopGroup = new NioEventLoopGroup(2);
        workEventLoopGroup = new NioEventLoopGroup(8);
        try {
            ServerBootstrap serverBootstrap = new ServerBootstrap();
            serverBootstrap.group(bossEventLoopGroup, workEventLoopGroup)
                    .channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_BACKLOG, 1024)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ChannelPipeline pipeline = ch.pipeline();
                            pipeline.addLast("httpCodec", new HttpServerCodec());
                            pipeline.addLast("httpAggregator", new HttpObjectAggregator(65536));
                            pipeline.addLast("wsCompression", new WebSocketServerCompressionHandler());
                            pipeline.addLast("wsProtocol", new WebSocketServerProtocolHandler("/im", null, true));
                            pipeline.addLast("idle", new IdleStateHandler(120, 60, 0));
                            pipeline.addLast("auth", authenticationHandler);
                            pipeline.addLast("wsAdapter", webSocketAdapterHandler);
                            pipeline.addLast("dispatch", packetDispatchHandler);
                        }
                    });
            channelFuture = serverBootstrap.bind(
                    serverProperties.getWebsocket().getHost(),
                    serverProperties.getWebsocket().getPort()).sync();
            channelFuture.addListener((ChannelFutureListener) future -> {
                if (future.isSuccess()) {
                    log.info("WebSocket Server started on {}:{}",
                            serverProperties.getWebsocket().getHost(),
                            serverProperties.getWebsocket().getPort());
                    isRunning = true;
                } else {
                    log.error("Failed to start WebSocket Server");
                    isRunning = false;
                }
            });
        } catch (Exception e) {
            log.error("WebSocket Server start error", e);
            stop();
        }
    }

    @Override
    public void stop() {
        log.info("Stopping WebSocket Server");
        try {
            if (channelFuture != null && channelFuture.channel() != null) {
                channelFuture.channel().close().syncUninterruptibly();
            }
            if (bossEventLoopGroup != null) {
                bossEventLoopGroup.shutdownGracefully().syncUninterruptibly();
            }
            if (workEventLoopGroup != null) {
                workEventLoopGroup.shutdownGracefully().syncUninterruptibly();
            }
        } catch (Exception e) {
            log.error("Stop WebSocket Server error", e);
        } finally {
            isRunning = false;
            log.info("Stopped WebSocket Server");
        }
    }

    @Override
    public boolean isRunning() {
        return isRunning;
    }

    @Override
    public int getPhase() {
        return 1;
    }
}
