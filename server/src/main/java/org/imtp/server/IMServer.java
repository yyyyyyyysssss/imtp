package org.imtp.server;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.timeout.IdleStateHandler;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.codec.IMTPDecoder;
import org.imtp.common.codec.IMTPEncoder;
import org.imtp.common.enums.ServerModel;
import org.imtp.common.utils.JsonUtil;
import org.imtp.server.config.ServiceRegister;
import org.imtp.server.handler.AuthenticationHandler;
import org.imtp.server.handler.PacketDispatchHandler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * 原始 TCP IMTP 协议接入服务
 */
@Component
@Slf4j
public class IMServer implements SmartLifecycle {

    @Resource
    private AuthenticationHandler authenticationHandler;

    @Resource
    private PacketDispatchHandler packetDispatchHandler;

    @Resource
    private ServerProperties serverProperties;

    private EventLoopGroup bossEventLoopGroup;
    private EventLoopGroup workEventLoopGroup;
    private ChannelFuture channelFuture;
    private volatile boolean isRunning = false;

    private ServiceRegister serviceRegister;

    @Autowired(required = false)
    public void setServiceRegister(ServiceRegister serviceRegister) {
        this.serviceRegister = serviceRegister;
    }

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
                        protected void initChannel(SocketChannel socketChannel) {
                            ChannelPipeline pipeline = socketChannel.pipeline();
                            pipeline.addLast("decoder", new IMTPDecoder());
                            pipeline.addLast("encoder", new IMTPEncoder());
                            pipeline.addLast("idle", new IdleStateHandler(120, 60, 0));
                            pipeline.addLast("auth", authenticationHandler);
                            pipeline.addLast("dispatch", packetDispatchHandler);
                        }
                    });
            channelFuture = serverBootstrap.bind(serverProperties.getHost(), serverProperties.getPort()).sync();
            channelFuture.addListener((ChannelFutureListener) future -> {
                if (future.isSuccess()) {
                    isRunning = true;
                    log.info("IMServer started on {}:{}", serverProperties.getHost(), serverProperties.getPort());
                    if (ServerModel.CLUSTER.equals(serverProperties.getConfiguration().getModel())
                            && serviceRegister != null) {
                        String id = serverProperties.getConfiguration().getId();
                        if (id == null) {
                            id = UUID.randomUUID().toString().replace("-", "");
                            serverProperties.getConfiguration().setId(id);
                        }
                        serviceRegister.register(id, JsonUtil.toJSONString(serverProperties));
                    }
                } else {
                    isRunning = false;
                }
            });
        } catch (Exception e) {
            log.error("IMServer start error", e);
            stop();
        }
    }

    @Override
    public void stop() {
        log.info("Stopping IMServer");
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
            log.error("Stop IMServer error", e);
        } finally {
            isRunning = false;
            log.info("Stopped IMServer");
        }
    }

    @Override
    public boolean isRunning() {
        return isRunning;
    }

    @Override
    public int getPhase() {
        return 0;
    }
}
