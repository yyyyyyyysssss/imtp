package org.imtp.desktop;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.codec.IMTPDecoder;
import org.imtp.common.codec.IMTPEncoder;
import org.imtp.common.packet.AuthenticationRequest;
import org.imtp.common.packet.body.TokenInfo;
import org.imtp.desktop.component.ServiceInfo;
import org.imtp.desktop.constant.ConnectListener;
import org.imtp.desktop.context.ClientContextHolder;
import org.imtp.desktop.enums.ClientType;
import org.imtp.desktop.handler.AuthenticationHandler;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

@Slf4j
public class Client implements Runnable {

    public enum ConnectionState {
        CONNECTING,
        AUTHENTICATED,
        CLOSED
    }

    private final TokenInfo tokenInfo;
    private final EventLoopGroup group;
    private final Bootstrap bootstrap;
    @Getter
    private final ClientType clientType;
    private volatile ChannelHandler channelHandler;
    private final ServerAddress serverAddress;
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "imtp-reconnect");
        t.setDaemon(true);
        return t;
    });

    private volatile ConnectListener connectListener;
    private volatile Consumer<ConnectionState> stateListener;
    private volatile Runnable reconnectListener;
    private volatile Channel activeChannel;

    public Client(ChannelHandler channelHandler, TokenInfo tokenInfo) {
        this(tokenInfo, channelHandler, ClientType.WINDOW);
    }

    public Client(TokenInfo tokenInfo, ChannelHandler channelHandler, ClientType clientType) {
        this.tokenInfo = tokenInfo;
        this.clientType = clientType;
        this.channelHandler = channelHandler;
        this.group = new NioEventLoopGroup(2);
        this.bootstrap = new Bootstrap();
        bootstrap.group(group)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 8000)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel socketChannel) {
                        ChannelPipeline pipeline = socketChannel.pipeline();
                        pipeline.addLast(new IMTPDecoder());
                        pipeline.addLast(new IMTPEncoder());
                        if (channelHandler instanceof AuthenticationHandler) {
                            pipeline.addLast(channelHandler);
                        } else {
                            AuthenticationHandler auth = new AuthenticationHandler();
                            auth.setClientCmdHandlerHandler(channelHandler);
                            pipeline.addLast(auth);
                        }
                        pipeline.addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                                notifyState(ConnectionState.CLOSED);
                                if (!stopped.get()) {
                                    scheduleReconnect(2);
                                }
                                super.channelInactive(ctx);
                            }
                        });
                    }
                });
        Config config = Config.getInstance();
        this.serverAddress = ServerAddressFactory.getServerAddress(config.getModel());
    }

    public void addListener(ConnectListener connectListener) {
        this.connectListener = connectListener;
    }

    public void setStateListener(Consumer<ConnectionState> stateListener) {
        this.stateListener = stateListener;
    }

    public void setReconnectListener(Runnable reconnectListener) {
        this.reconnectListener = reconnectListener;
    }

    public void resetChannelHandler(ChannelHandler handler) {
        if (handler != null) {
            this.channelHandler = handler;
        }
    }

    public void notifyAuthenticated(boolean isReconnect) {
        notifyState(ConnectionState.AUTHENTICATED);
        if (isReconnect && reconnectListener != null) {
            reconnectListener.run();
        }
    }

    private void notifyState(ConnectionState state) {
        Consumer<ConnectionState> listener = this.stateListener;
        if (listener != null) {
            listener.accept(state);
        }
    }

    public void connect() {
        if (stopped.get()) {
            return;
        }
        notifyState(ConnectionState.CONNECTING);
        try {
            ServiceInfo serviceInfo = serverAddress.serviceInfo();
            if (serviceInfo == null) {
                log.warn("ServiceInfo unavailable, retrying...");
                scheduleReconnect(2);
                return;
            }
            log.info("Connecting IMTP server: {}:{}", serviceInfo.getHost(), serviceInfo.getPort());
            ChannelFuture future = bootstrap.connect(serviceInfo.getHost(), serviceInfo.getPort());
            future.addListener((ChannelFutureListener) channelFuture -> {
                if (stopped.get()) {
                    if (channelFuture.isSuccess()) {
                        channelFuture.channel().close();
                    }
                    return;
                }
                if (channelFuture.isSuccess()) {
                    Channel channel = channelFuture.channel();
                    this.activeChannel = channel;
                    log.info("Connected to IMTP server");
                    if (ClientContextHolder.clientContext() == null) {
                        ClientContextHolder.createClientContext(channel, this, tokenInfo);
                        if (connectListener != null) {
                            connectListener.connected();
                        }
                    } else {
                        AuthenticationHandler authHandler = channel.pipeline().get(AuthenticationHandler.class);
                        if (authHandler != null) {
                            authHandler.setClientCmdHandlerHandler(this.channelHandler);
                        }
                        ClientContextHolder.clientContext().resetChannel(channel);
                        channel.writeAndFlush(new AuthenticationRequest(this.tokenInfo.getAccessToken()));
                    }
                } else {
                    log.warn("Connect failed, retrying in 2s...");
                    notifyState(ConnectionState.CLOSED);
                    scheduleReconnect(2);
                }
            });
        } catch (Exception e) {
            log.error("Connect exception", e);
            notifyState(ConnectionState.CLOSED);
            scheduleReconnect(3);
        }
    }

    private void scheduleReconnect(long delaySec) {
        if (stopped.get()) {
            return;
        }
        scheduler.schedule(this::connect, delaySec, TimeUnit.SECONDS);
    }

    public void shutdown() {
        stopped.set(true);
        notifyState(ConnectionState.CLOSED);
        try {
            if (activeChannel != null) {
                activeChannel.close();
            }
        } catch (Exception ignored) {
        }
        try {
            scheduler.shutdownNow();
        } catch (Exception ignored) {
        }
        try {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void run() {
        connect();
    }
}
