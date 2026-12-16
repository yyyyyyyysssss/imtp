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
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@Slf4j
public class Client implements Runnable {

    public enum ConnectionState {
        CONNECTING,
        AUTHENTICATED,
        CLOSED
    }

    /** 指数退避基准阶梯（毫秒）：1s -> 2s -> 4s -> 8s -> 16s -> 30s 上限 */
    private static final long[] BACKOFF_STEPS_MS = {1000L, 2000L, 4000L, 8000L, 16000L, 30000L};

    private final TokenInfo tokenInfo;
    private final EventLoopGroup group;
    private final Bootstrap bootstrap;
    @Getter
    private final ClientType clientType;
    private volatile ChannelHandler channelHandler;
    private final ServerAddress serverAddress;
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private final AtomicInteger reconnectAttempt = new AtomicInteger(0);
    private final AtomicReference<ScheduledFuture<?>> reconnectTaskRef = new AtomicReference<>();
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
                                // 仅处理当前活跃连接的断链事件，防止旧失效 Channel 的延迟回调误触发重连
                                if (ctx.channel() == activeChannel) {
                                    activeChannel = null;
                                    notifyState(ConnectionState.CLOSED);
                                    if (!stopped.get()) {
                                        scheduleReconnect();
                                    }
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
        // 仅在真正鉴权通过后归零退避计数，避免 TCP 通但鉴权失败时退化成高频死循环
        reconnectAttempt.set(0);
        cancelPendingReconnect();
        notifyState(ConnectionState.AUTHENTICATED);
        if (isReconnect && reconnectListener != null) {
            reconnectListener.run();
        }
    }

    /**
     * 主动立即重连（例如用户发送消息发现断链或手动点击重连时，跳过当前长退避等待）
     */
    public void reconnectNow() {
        if (stopped.get()) {
            return;
        }
        Channel ch = this.activeChannel;
        if (ch != null && ch.isActive()) {
            return;
        }
        reconnectAttempt.set(0);
        cancelPendingReconnect();
        if (!connecting.get()) {
            scheduler.execute(this::connect);
        }
    }

    /**
     * 计算带 ±25% 随机抖动的指数退避延迟（包级可见，供单元测试校验）
     */
    static long computeBackoffDelayMs(int attempt, double randomFactor) {
        int idx = Math.min(Math.max(0, attempt), BACKOFF_STEPS_MS.length - 1);
        long baseMs = BACKOFF_STEPS_MS[idx];
        double clampedRandom = Math.max(0.0, Math.min(1.0, randomFactor));
        double jitter = 0.75 + clampedRandom * 0.50; // [0.75, 1.25]
        return Math.max(500L, Math.round(baseMs * jitter));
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
        Channel existing = this.activeChannel;
        if (existing != null && existing.isActive()) {
            return;
        }
        if (!connecting.compareAndSet(false, true)) {
            return;
        }
        cancelPendingReconnect();
        notifyState(ConnectionState.CONNECTING);
        try {
            ServiceInfo serviceInfo = serverAddress.serviceInfo();
            if (serviceInfo == null) {
                log.warn("ServiceInfo unavailable, scheduling backoff reconnect...");
                connecting.set(false);
                notifyState(ConnectionState.CLOSED);
                scheduleReconnect();
                return;
            }
            log.info("Connecting IMTP server: {}:{}", serviceInfo.getHost(), serviceInfo.getPort());
            ChannelFuture future = bootstrap.connect(serviceInfo.getHost(), serviceInfo.getPort());
            future.addListener((ChannelFutureListener) channelFuture -> {
                connecting.set(false);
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
                    log.warn("Connect failed, scheduling backoff reconnect...");
                    notifyState(ConnectionState.CLOSED);
                    scheduleReconnect();
                }
            });
        } catch (Exception e) {
            log.error("Connect exception", e);
            connecting.set(false);
            notifyState(ConnectionState.CLOSED);
            scheduleReconnect();
        }
    }

    private void scheduleReconnect() {
        if (stopped.get() || connecting.get()) {
            return;
        }
        ScheduledFuture<?> existing = reconnectTaskRef.get();
        if (existing != null && !existing.isDone()) {
            return;
        }
        int attempt = reconnectAttempt.getAndIncrement();
        long delayMs = computeBackoffDelayMs(attempt, ThreadLocalRandom.current().nextDouble());
        log.info("Scheduling IMTP reconnect attempt #{} in {}ms", attempt + 1, delayMs);
        ScheduledFuture<?> scheduled = scheduler.schedule(() -> {
            reconnectTaskRef.set(null);
            connect();
        }, delayMs, TimeUnit.MILLISECONDS);
        ScheduledFuture<?> prev = reconnectTaskRef.getAndSet(scheduled);
        if (prev != null && prev != scheduled && !prev.isDone()) {
            prev.cancel(false);
        }
    }

    private void cancelPendingReconnect() {
        ScheduledFuture<?> prev = reconnectTaskRef.getAndSet(null);
        if (prev != null && !prev.isDone()) {
            prev.cancel(false);
        }
    }

    public void shutdown() {
        stopped.set(true);
        cancelPendingReconnect();
        connecting.set(false);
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
