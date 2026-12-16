package org.imtp.desktop.media;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.imtp.desktop.component.OKHttpClientHelper;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 进程内轻量本地媒体流代理（仅监听 127.0.0.1 随机空闲端口）：
 * - 通过 streamId 白名单映射真实远端 URL，禁止开放式任意 URL 代理
 * - 支持边下边播单路渐进式缓存（ProgressiveCacheSession）：只向远端发起一次下载，一边供 JavaFX 播放一边写入本地磁盘缓存，
 * 彻底消除“流播放 + 后台缓存”双倍带宽竞争与分片卡顿，下载完成后自动落盘供下次 file:// 秒播
 * - 当播放器跳转至未缓冲的远端位置（如 MP4 moov 在文件尾或拖动进度条）时，自动走按需 Range 透传，避免阻塞等待
 * - 播放器拖动进度条或关闭窗口断开连接时，及时释放资源并清理未完成的临时文件
 */
@Slf4j
public final class LocalMediaProxy {

    private static final String PATH_PREFIX = "/media/";
    private static final int COPY_BUFFER_SIZE = 64 * 1024;
    private static final int MAX_REGISTRY_SIZE = 256;
    private static final long SEEK_AHEAD_FALLBACK_BYTES = 64L * 1024L; // 超过已下载位置 64KB 的 Range 跳转直接走上游，避免等待 moov/seek 阻塞
    private static final long META_WAIT_TIMEOUT_MS = 30_000L;
    private static final Pattern CONTENT_RANGE_PATTERN = Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+)");

    private static volatile LocalMediaProxy instance;

    private final ConcurrentHashMap<String, String> streamRegistry = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ProgressiveCacheSession> progressiveSessions = new ConcurrentHashMap<>();
    private final OkHttpClient upstreamClient;
    private final Function<String, Path> cacheTargetResolver;
    private final long maxCacheBytes;
    private volatile HttpServer server;
    private volatile ExecutorService executor;
    private volatile int port = -1;

    private LocalMediaProxy(OkHttpClient upstreamClient, Function<String, Path> cacheTargetResolver,
            long maxCacheBytes) {
        this.upstreamClient = upstreamClient;
        this.cacheTargetResolver = cacheTargetResolver;
        this.maxCacheBytes = maxCacheBytes;
    }

    public static LocalMediaProxy getInstance() {
        if (instance == null) {
            synchronized (LocalMediaProxy.class) {
                if (instance == null) {
                    OkHttpClient client = OKHttpClientHelper.getInstance()
                            .rawClient()
                            .newBuilder()
                            .readTimeout(60, TimeUnit.SECONDS)
                            .build();
                    instance = new LocalMediaProxy(client, MediaCache::videoCacheTargetPath,
                            MediaCache.maxVideoCacheBytes());
                }
            }
        }
        return instance;
    }

    /**
     * 供单元测试构造自定义上游客户端的独立实例（默认不写入真实用户缓存目录）
     */
    static LocalMediaProxy createForTest(OkHttpClient testClient) {
        return new LocalMediaProxy(testClient, url -> null, MediaCache.maxVideoCacheBytes());
    }

    static LocalMediaProxy createForTest(OkHttpClient testClient, Function<String, Path> cacheTargetResolver,
            long maxCacheBytes) {
        return new LocalMediaProxy(testClient, cacheTargetResolver, maxCacheBytes);
    }

    public synchronized void ensureStarted() {
        if (server != null) {
            return;
        }
        try {
            InetSocketAddress loopback = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0);
            HttpServer httpServer = HttpServer.create(loopback, 64);
            ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
            httpServer.setExecutor(exec);
            httpServer.createContext(PATH_PREFIX, this::handleMediaRequest);
            httpServer.start();
            this.server = httpServer;
            this.executor = exec;
            this.port = httpServer.getAddress().getPort();
            Runtime.getRuntime().addShutdownHook(new Thread(this::stop, "local-media-proxy-shutdown"));
            log.info("LocalMediaProxy started on http://127.0.0.1:{}", this.port);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to start LocalMediaProxy", e);
        }
    }

    public synchronized void stop() {
        for (ProgressiveCacheSession session : progressiveSessions.values()) {
            session.cancelIfIncomplete();
        }
        progressiveSessions.clear();
        if (server != null) {
            try {
                server.stop(0);
            } catch (Exception ignored) {
            }
            server = null;
            port = -1;
        }
        if (executor != null) {
            try {
                executor.shutdownNow();
            } catch (Exception ignored) {
            }
            executor = null;
        }
        streamRegistry.clear();
    }

    /**
     * 注册远端媒体地址并返回带扩展名的本机代理 URL（不启用单路落盘缓存，适用于语音等小文件或纯代理场景）
     */
    public String register(String remoteUrl) {
        return register(remoteUrl, false, null, null);
    }

    /**
     * 注册远端媒体地址；当 enableProgressiveCache 为 true 时，同步启动单路渐进式下载缓存会话，
     * 一边给播放器提供本地高速流，一边实时回调缓存进度并在完成后落盘供下次 file:// 秒播。
     */
    public String register(
            String remoteUrl,
            boolean enableProgressiveCache,
            DoubleConsumer onCacheProgress,
            Consumer<Path> onCached) {
        if (remoteUrl == null || remoteUrl.isBlank()) {
            return remoteUrl;
        }
        String normalized = remoteUrl.trim();
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
            return normalized;
        }
        ensureStarted();
        if (streamRegistry.size() >= MAX_REGISTRY_SIZE) {
            var it = streamRegistry.entrySet().iterator();
            int toRemove = MAX_REGISTRY_SIZE / 4;
            while (it.hasNext() && toRemove-- > 0) {
                it.next();
                it.remove();
            }
        }
        String ext = extractExtension(normalized);
        String streamKey = UUID.randomUUID().toString().replace("-", "") + ext;
        streamRegistry.put(streamKey, normalized);

        if (enableProgressiveCache) {
            startOrAttachProgressiveCache(normalized, onCacheProgress, onCached);
        }

        return "http://127.0.0.1:" + port + PATH_PREFIX + streamKey;
    }

    public void unregister(String proxyUri) {
        if (proxyUri == null || proxyUri.isBlank()) {
            return;
        }
        int idx = proxyUri.indexOf(PATH_PREFIX);
        if (idx >= 0) {
            String key = proxyUri.substring(idx + PATH_PREFIX.length());
            int q = key.indexOf('?');
            if (q >= 0) {
                key = key.substring(0, q);
            }
            String remoteUrl = streamRegistry.remove(key);
            if (remoteUrl != null && !streamRegistry.containsValue(remoteUrl)) {
                ProgressiveCacheSession session = progressiveSessions.get(remoteUrl);
                if (session != null) {
                    session.cancelIfIncomplete();
                }
            }
        }
    }

    private void startOrAttachProgressiveCache(
            String remoteUrl,
            DoubleConsumer onCacheProgress,
            Consumer<Path> onCached) {
        Path existing = resolveExistingCachedFile(remoteUrl);
        if (existing != null) {
            if (onCacheProgress != null) {
                try {
                    onCacheProgress.accept(1.0);
                } catch (Exception ignored) {
                }
            }
            if (onCached != null) {
                try {
                    onCached.accept(existing);
                } catch (Exception ignored) {
                }
            }
            return;
        }
        Path target = cacheTargetResolver != null ? cacheTargetResolver.apply(remoteUrl) : null;
        if (target == null) {
            return;
        }
        ProgressiveCacheSession session = progressiveSessions.compute(remoteUrl, (k, prev) -> {
            if (prev != null && prev.isUsable()) {
                return prev;
            }
            ProgressiveCacheSession created = new ProgressiveCacheSession(remoteUrl, target);
            created.start();
            return created;
        });
        if (session != null) {
            session.addListeners(onCacheProgress, onCached);
        }
    }

    private Path resolveExistingCachedFile(String remoteUrl) {
        if (cacheTargetResolver == null) {
            return null;
        }
        try {
            Path p = cacheTargetResolver.apply(remoteUrl);
            if (p != null && Files.exists(p) && Files.size(p) > 0) {
                return p;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void handleMediaRequest(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                sendSimpleStatus(exchange, 405);
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String streamKey = path != null && path.startsWith(PATH_PREFIX)
                    ? path.substring(PATH_PREFIX.length())
                    : "";
            String remoteUrl = streamRegistry.get(streamKey);
            if (remoteUrl == null) {
                sendSimpleStatus(exchange, 404);
                return;
            }

            boolean headOnly = "HEAD".equalsIgnoreCase(method);
            String rangeHeader = exchange.getRequestHeaders().getFirst("Range");

            // 1. 优先命中已落盘的完整本地缓存文件
            Path localFile = resolveExistingCachedFile(remoteUrl);
            if (localFile != null) {
                log.info("LocalMediaProxy [local] {} range={}", method, rangeHeader);
                serveFromLocalFile(exchange, localFile, rangeHeader, headOnly, remoteUrl);
                return;
            }

            // 2. 命中进行中的单路渐进式缓存会话（边下边播，不重复向远端拉流）
            ProgressiveCacheSession session = progressiveSessions.get(remoteUrl);
            if (session != null) {
                log.info("LocalMediaProxy [progressive] {} range={} downloaded={}/{}",
                        method, rangeHeader, session.getDownloadedBytes(), session.totalSize);
                if (serveFromProgressiveSession(exchange, session, rangeHeader, headOnly, remoteUrl)) {
                    return;
                }
            }

            // 3. 回退到直接上游代理（大文件超上限 / 远端跳转 seek / 非视频流如语音）
            log.info("LocalMediaProxy [upstream] {} range={}", method, rangeHeader);
            serveFromUpstream(exchange, remoteUrl, rangeHeader, headOnly);
        } catch (IOException e) {
            if (isClientDisconnect(e)) {
                log.debug("LocalMediaProxy client disconnected: {}", e.getMessage());
            } else {
                log.warn("LocalMediaProxy I/O error: {}", e.getMessage());
            }
        } catch (Exception e) {
            log.warn("LocalMediaProxy unexpected error", e);
            try {
                sendSimpleStatus(exchange, 502);
            } catch (Exception ignored) {
            }
        } finally {
            exchange.close();
        }
    }

    private boolean serveFromProgressiveSession(
            HttpExchange exchange,
            ProgressiveCacheSession session,
            String rangeHeader,
            boolean headOnly,
            String remoteUrl) throws IOException {
        if (!session.waitForMeta(META_WAIT_TIMEOUT_MS)) {
            return false;
        }
        long totalSize = session.totalSize;
        if (totalSize <= 0) {
            return false;
        }

        boolean hasClientRange = rangeHeader != null && !rangeHeader.isBlank();
        long[] range = parseRange(rangeHeader, totalSize);
        if (hasClientRange && range == null) {
            exchange.getResponseHeaders().set("Content-Range", "bytes */" + totalSize);
            sendSimpleStatus(exchange, 416);
            return true;
        }

        long start = range != null ? range[0] : 0L;
        long end = range != null ? range[1] : (totalSize - 1);
        long contentLength = end - start + 1;

        // 若播放器跳转位置超出当前下载前沿（如 MP4 moov 在文件末尾或拖动进度条），在写响应头前立即回退上游 Range 请求，避免阻塞等待
        if (!headOnly && !session.isDownloadComplete()
                && start > session.getDownloadedBytes() + SEEK_AHEAD_FALLBACK_BYTES) {
            log.info("LocalMediaProxy seek-ahead fallback: range={}, downloaded={}/{}",
                    rangeHeader, session.getDownloadedBytes(), totalSize);
            return false;
        }

        Headers respHeaders = exchange.getResponseHeaders();
        respHeaders.set("Accept-Ranges", "bytes");
        respHeaders.set("Content-Type",
                session.contentType != null ? session.contentType : guessContentType(remoteUrl));
        if (session.etag != null) {
            respHeaders.set("ETag", session.etag);
        }
        if (session.lastModified != null) {
            respHeaders.set("Last-Modified", session.lastModified);
        }
        int status = range != null ? 206 : 200;
        if (range != null) {
            respHeaders.set("Content-Range", "bytes " + start + "-" + end + "/" + totalSize);
        }
        if (headOnly) {
            respHeaders.set("Content-Length", String.valueOf(contentLength));
            exchange.sendResponseHeaders(status, -1);
            return true;
        }

        Path readableFile = session.acquireReadableFile();
        if (readableFile == null) {
            // 若刚刚完成并已落盘，则直接走本地完整文件
            Path cached = resolveExistingCachedFile(remoteUrl);
            if (cached != null) {
                serveFromLocalFile(exchange, cached, rangeHeader, false, remoteUrl);
                return true;
            }
            return false;
        }

        try {
            exchange.sendResponseHeaders(status, contentLength);
            try (RandomAccessFile raf = new RandomAccessFile(readableFile.toFile(), "r");
                    OutputStream out = exchange.getResponseBody()) {
                byte[] buf = new byte[COPY_BUFFER_SIZE];
                long offset = start;
                while (offset <= end) {
                    long availableEnd = session.waitForDataAt(offset);
                    if (availableEnd <= offset) {
                        // 下载失败或被取消，结束当前响应
                        break;
                    }
                    long maxToRead = Math.min(end - offset + 1, availableEnd - offset);
                    raf.seek(offset);
                    int toRead = (int) Math.min(buf.length, maxToRead);
                    int n = raf.read(buf, 0, toRead);
                    if (n <= 0) {
                        if (session.isDownloadComplete() || session.isFailedOrCancelled()) {
                            break;
                        }
                        continue;
                    }
                    out.write(buf, 0, n);
                    out.flush();
                    offset += n;
                }
            }
            return true;
        } finally {
            session.releaseReader();
        }
    }

    private void serveFromLocalFile(
            HttpExchange exchange,
            Path file,
            String rangeHeader,
            boolean headOnly,
            String remoteUrl) throws IOException {
        long fileSize = Files.size(file);
        if (fileSize <= 0) {
            sendSimpleStatus(exchange, 404);
            return;
        }
        long[] range = parseRange(rangeHeader, fileSize);
        if (rangeHeader != null && !rangeHeader.isBlank() && range == null) {
            exchange.getResponseHeaders().set("Content-Range", "bytes */" + fileSize);
            sendSimpleStatus(exchange, 416);
            return;
        }

        long start = range != null ? range[0] : 0L;
        long end = range != null ? range[1] : (fileSize - 1);
        long contentLength = end - start + 1;

        Headers respHeaders = exchange.getResponseHeaders();
        respHeaders.set("Accept-Ranges", "bytes");
        respHeaders.set("Content-Type", guessContentType(remoteUrl));
        int status = range != null ? 206 : 200;
        if (range != null) {
            respHeaders.set("Content-Range", "bytes " + start + "-" + end + "/" + fileSize);
        }
        if (headOnly) {
            respHeaders.set("Content-Length", String.valueOf(contentLength));
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, contentLength);
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r");
                OutputStream out = exchange.getResponseBody()) {
            raf.seek(start);
            byte[] buf = new byte[COPY_BUFFER_SIZE];
            long remaining = contentLength;
            while (remaining > 0) {
                int toRead = (int) Math.min(buf.length, remaining);
                int n = raf.read(buf, 0, toRead);
                if (n == -1) {
                    break;
                }
                out.write(buf, 0, n);
                remaining -= n;
            }
            out.flush();
        }
    }

    private void serveFromUpstream(
            HttpExchange exchange,
            String remoteUrl,
            String rangeHeader,
            boolean headOnly) throws IOException {
        boolean hasClientRange = rangeHeader != null && !rangeHeader.isBlank();
        long[] parsedClientRange = parseClientRangeRaw(rangeHeader);
        if (hasClientRange && parsedClientRange == null) {
            sendSimpleStatus(exchange, 416);
            return;
        }

        long requestedStart = parsedClientRange != null ? parsedClientRange[0] : 0L;
        long requestedEnd = parsedClientRange != null ? parsedClientRange[1] : -1L; // -1 表示到文件末尾

        // 全量 GET 不再强行附带 Range: bytes=0-，避免触发服务端 2MB 截断；HEAD 探测仍用 bytes=0-0 获取总大小
        String firstUpstreamRange = hasClientRange
                ? (requestedEnd >= 0 ? "bytes=" + requestedStart + "-" + requestedEnd : "bytes=" + requestedStart + "-")
                : (headOnly ? "bytes=0-0" : null);

        Call firstCall = buildUpstreamCall(remoteUrl, firstUpstreamRange);
        try (Response firstResp = firstCall.execute()) {
            int code = firstResp.code();
            if (code == 416) {
                copyIfPresent(firstResp, exchange.getResponseHeaders(), "Content-Range");
                sendSimpleStatus(exchange, 416);
                return;
            }
            if (!firstResp.isSuccessful() || firstResp.body() == null) {
                sendSimpleStatus(exchange, code >= 400 ? code : 502);
                return;
            }

            String contentType = firstResp.header("Content-Type");
            if (contentType == null || contentType.isBlank()) {
                contentType = guessContentType(remoteUrl);
            }

            RangeMeta firstMeta = parseUpstreamRangeMeta(firstResp);
            Headers respHeaders = exchange.getResponseHeaders();
            respHeaders.set("Accept-Ranges", "bytes");
            respHeaders.set("Content-Type", contentType);
            copyIfPresent(firstResp, respHeaders, "ETag");
            copyIfPresent(firstResp, respHeaders, "Last-Modified");

            if (firstMeta == null || firstMeta.totalSize <= 0) {
                long len = firstResp.body().contentLength();
                int status = hasClientRange && code == 206 ? 206 : 200;
                copyIfPresent(firstResp, respHeaders, "Content-Range");
                if (headOnly) {
                    if (len >= 0) {
                        respHeaders.set("Content-Length", String.valueOf(len));
                    }
                    exchange.sendResponseHeaders(status, -1);
                    return;
                }
                exchange.sendResponseHeaders(status, len >= 0 ? len : 0);
                streamBodyToOutput(firstResp.body(), exchange.getResponseBody(), firstCall);
                return;
            }

            long totalSize = firstMeta.totalSize;
            long targetEnd = requestedEnd >= 0 ? Math.min(requestedEnd, totalSize - 1) : (totalSize - 1);
            if (requestedStart >= totalSize || targetEnd < requestedStart) {
                respHeaders.set("Content-Range", "bytes */" + totalSize);
                sendSimpleStatus(exchange, 416);
                return;
            }

            long totalResponseLength = targetEnd - requestedStart + 1;
            int responseStatus = hasClientRange ? 206 : 200;
            if (hasClientRange) {
                respHeaders.set("Content-Range", "bytes " + requestedStart + "-" + targetEnd + "/" + totalSize);
            }
            if (headOnly) {
                respHeaders.set("Content-Length", String.valueOf(totalResponseLength));
                exchange.sendResponseHeaders(responseStatus, -1);
                return;
            }

            exchange.sendResponseHeaders(responseStatus, totalResponseLength);
            OutputStream out = exchange.getResponseBody();

            long written = streamBodyToOutput(firstResp.body(), out, firstCall, totalResponseLength);
            long nextOffset = requestedStart + written;

            // 若上游按分片上限（如 2MB）截断，则自动续拉后续分片，保证播放器收到连续完整流
            while (nextOffset <= targetEnd) {
                String nextRange = "bytes=" + nextOffset + "-" + targetEnd;
                Call nextCall = buildUpstreamCall(remoteUrl, nextRange);
                try (Response nextResp = nextCall.execute()) {
                    if (!nextResp.isSuccessful() || nextResp.body() == null) {
                        log.warn("LocalMediaProxy follow-up range {} failed with HTTP {}", nextRange, nextResp.code());
                        break;
                    }
                    long remaining = targetEnd - nextOffset + 1;
                    long chunkWritten = streamBodyToOutput(nextResp.body(), out, nextCall, remaining);
                    if (chunkWritten <= 0) {
                        break;
                    }
                    nextOffset += chunkWritten;
                }
            }
            out.flush();
        }
    }

    private Call buildUpstreamCall(String remoteUrl, String rangeHeader) {
        Request.Builder reqBuilder = new Request.Builder().url(remoteUrl).get();
        if (rangeHeader != null && !rangeHeader.isBlank()) {
            reqBuilder.header("Range", rangeHeader);
        }
        return upstreamClient.newCall(reqBuilder.build());
    }

    private long streamBodyToOutput(ResponseBody body, OutputStream out, Call upstreamCall) throws IOException {
        return streamBodyToOutput(body, out, upstreamCall, Long.MAX_VALUE);
    }

    private long streamBodyToOutput(ResponseBody body, OutputStream out, Call upstreamCall, long maxBytes)
            throws IOException {
        long written = 0;
        byte[] buf = new byte[COPY_BUFFER_SIZE];
        try (InputStream in = body.byteStream()) {
            while (written < maxBytes) {
                int toRead = (int) Math.min(buf.length, maxBytes - written);
                int n = in.read(buf, 0, toRead);
                if (n == -1) {
                    break;
                }
                try {
                    out.write(buf, 0, n);
                    out.flush();
                } catch (IOException writeErr) {
                    upstreamCall.cancel();
                    throw writeErr;
                }
                written += n;
            }
        }
        return written;
    }

    /**
     * 单路渐进式缓存会话：
     * - 仅对同一远端 URL 发起一次全量 GET 请求，顺序写入本地 .part 临时文件
     * - 多个本地读取请求（如 Locator 探测、播放器主读取流）共享同一份已下载数据，读到写入前沿时轻量等待
     * - 下载完成后在 Windows 下无文件锁冲突地落盘为正式缓存文件，供下次直接 file:// 秒开
     */
    private final class ProgressiveCacheSession {
        private final String remoteUrl;
        private final Path targetFile;
        private final Path partFile;
        private final Object lock = new Object();
        private final Set<DoubleConsumer> progressListeners = ConcurrentHashMap.newKeySet();
        private final Set<Consumer<Path>> cachedListeners = ConcurrentHashMap.newKeySet();

        private volatile Call activeCall;
        private volatile long totalSize = -1L;
        private volatile String contentType;
        private volatile String etag;
        private volatile String lastModified;
        private volatile long downloadedBytes = 0L;
        private volatile boolean metaReady = false;
        private volatile boolean fallbackDirect = false;
        private volatile boolean downloadComplete = false;
        private volatile boolean targetCommitted = false;
        private volatile boolean failed = false;
        private volatile boolean cancelled = false;
        private int activeReaders = 0;
        private boolean partDeleted = false;

        ProgressiveCacheSession(String remoteUrl, Path targetFile) {
            this.remoteUrl = remoteUrl;
            this.targetFile = targetFile;
            this.partFile = targetFile.resolveSibling(
                    targetFile.getFileName() + "." + UUID.randomUUID().toString().replace("-", "") + ".part");
        }

        void start() {
            ExecutorService exec = executor;
            if (exec != null) {
                exec.submit(this::runDownload);
            } else {
                Thread.ofVirtual().name("local-media-cache").start(this::runDownload);
            }
        }

        void addListeners(DoubleConsumer onProgress, Consumer<Path> onCached) {
            if (onProgress != null) {
                progressListeners.add(onProgress);
                long total = totalSize;
                long cur = downloadedBytes;
                if (downloadComplete) {
                    safeNotifyProgress(onProgress, 1.0);
                } else if (total > 0 && cur > 0) {
                    safeNotifyProgress(onProgress, Math.min(0.99, (double) cur / total));
                }
            }
            if (onCached != null) {
                cachedListeners.add(onCached);
                if (targetCommitted && Files.exists(targetFile)) {
                    safeNotifyCached(onCached, targetFile);
                }
            }
        }

        boolean isUsable() {
            return !failed && !cancelled && !fallbackDirect;
        }

        boolean isDownloadComplete() {
            return downloadComplete;
        }

        boolean isFailedOrCancelled() {
            return failed || cancelled;
        }

        long getDownloadedBytes() {
            return downloadedBytes;
        }

        boolean waitForMeta(long timeoutMs) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            synchronized (lock) {
                while (!metaReady && !failed && !cancelled && !fallbackDirect) {
                    long wait = deadline - System.currentTimeMillis();
                    if (wait <= 0) {
                        return false;
                    }
                    try {
                        lock.wait(wait);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                return metaReady && !failed && !cancelled && !fallbackDirect;
            }
        }

        Path acquireReadableFile() {
            synchronized (lock) {
                if (failed || cancelled || fallbackDirect) {
                    return null;
                }
                if (targetCommitted && Files.exists(targetFile)) {
                    activeReaders++;
                    return targetFile;
                }
                if (partDeleted || !Files.exists(partFile)) {
                    return null;
                }
                activeReaders++;
                return partFile;
            }
        }

        void releaseReader() {
            boolean shouldCleanupPart = false;
            boolean shouldMovePart = false;
            synchronized (lock) {
                if (activeReaders > 0) {
                    activeReaders--;
                }
                if (activeReaders == 0) {
                    lock.notifyAll();
                    if (downloadComplete && !targetCommitted && !partDeleted) {
                        shouldMovePart = true;
                    } else if ((failed || cancelled || targetCommitted) && !partDeleted) {
                        shouldCleanupPart = true;
                        partDeleted = true;
                    }
                }
            }
            if (shouldMovePart) {
                commitTargetFile(true);
            } else if (shouldCleanupPart) {
                deleteQuietly(partFile);
            }
        }

        long waitForDataAt(long offset) {
            synchronized (lock) {
                while (downloadedBytes <= offset && !downloadComplete && !failed && !cancelled) {
                    try {
                        lock.wait(250);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return downloadedBytes;
                    }
                }
                return downloadedBytes;
            }
        }

        void cancelIfIncomplete() {
            boolean shouldDelete = false;
            synchronized (lock) {
                if (downloadComplete) {
                    return;
                }
                cancelled = true;
                lock.notifyAll();
                if (activeReaders == 0 && !partDeleted) {
                    shouldDelete = true;
                    partDeleted = true;
                }
            }
            Call call = activeCall;
            if (call != null) {
                call.cancel();
            }
            progressiveSessions.remove(remoteUrl, this);
            if (shouldDelete) {
                deleteQuietly(partFile);
            }
        }

        private void runDownload() {
            try {
                if (targetFile.getParent() != null) {
                    Files.createDirectories(targetFile.getParent());
                }
                Call call = buildUpstreamCall(remoteUrl, null);
                this.activeCall = call;
                try (Response resp = call.execute()) {
                    if (!resp.isSuccessful() || resp.body() == null) {
                        markFailed("HTTP " + resp.code());
                        return;
                    }
                    ResponseBody body = resp.body();
                    long len = body.contentLength();
                    if (len <= 0 || len > maxCacheBytes) {
                        log.info("Progressive cache skipped for {} (size={}, limit={}), fallback to direct stream",
                                remoteUrl, len, maxCacheBytes);
                        markFallbackDirect();
                        return;
                    }
                    String ct = resp.header("Content-Type");
                    this.contentType = (ct != null && !ct.isBlank()) ? ct : guessContentType(remoteUrl);
                    this.etag = resp.header("ETag");
                    this.lastModified = resp.header("Last-Modified");
                    this.totalSize = len;
                    log.info("ProgressiveCacheSession started: size={}, contentType={}", len, this.contentType);

                    try (InputStream in = body.byteStream();
                            FileOutputStream fos = new FileOutputStream(partFile.toFile())) {
                        synchronized (lock) {
                            metaReady = true;
                            lock.notifyAll();
                        }
                        byte[] buf = new byte[COPY_BUFFER_SIZE];
                        long written = 0;
                        int lastPercent = -1;
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            if (cancelled) {
                                return;
                            }
                            fos.write(buf, 0, n);
                            written += n;
                            synchronized (lock) {
                                downloadedBytes = written;
                                lock.notifyAll();
                            }
                            int pct = (int) Math.min(99, (written * 100) / len);
                            if (pct != lastPercent) {
                                lastPercent = pct;
                                notifyProgress(pct / 100.0);
                            }
                        }
                        fos.flush();
                    }

                    if (cancelled) {
                        return;
                    }
                    if (downloadedBytes < totalSize) {
                        markFailed("Incomplete download: " + downloadedBytes + "/" + totalSize);
                        return;
                    }

                    synchronized (lock) {
                        downloadComplete = true;
                        lock.notifyAll();
                    }
                    notifyProgress(1.0);
                    commitTargetFile(false);
                }
            } catch (Exception e) {
                if (!cancelled) {
                    markFailed(e.getMessage());
                }
            } finally {
                this.activeCall = null;
            }
        }

        private void commitTargetFile(boolean calledFromLastReader) {
            boolean canMoveDirectly;
            synchronized (lock) {
                if (targetCommitted || !downloadComplete) {
                    return;
                }
                canMoveDirectly = (activeReaders == 0);
            }

            // 若仍有读线程在读取 .part，短暂等待其读完最后几 KB（通常几毫秒内结束，避免额外复制）
            if (!canMoveDirectly && !calledFromLastReader) {
                long deadline = System.currentTimeMillis() + 200;
                synchronized (lock) {
                    while (activeReaders > 0 && System.currentTimeMillis() < deadline) {
                        try {
                            lock.wait(30);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    canMoveDirectly = (activeReaders == 0);
                }
            }

            try {
                if (canMoveDirectly) {
                    synchronized (lock) {
                        if (targetCommitted) {
                            return;
                        }
                        if (activeReaders == 0 && !partDeleted && Files.exists(partFile)) {
                            Files.move(partFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
                            partDeleted = true;
                            targetCommitted = true;
                        }
                    }
                }
                // Windows 下若仍有活跃读句柄，则安全拷贝一份到临时文件再原子重命名为正式缓存，原 .part 等最后一个读句柄关闭时自动删除
                if (!targetCommitted && Files.exists(partFile)) {
                    Path copyTmp = targetFile.resolveSibling(
                            targetFile.getFileName() + "." + UUID.randomUUID().toString().replace("-", "") + ".tmp");
                    try {
                        Files.copy(partFile, copyTmp, StandardCopyOption.REPLACE_EXISTING);
                        Files.move(copyTmp, targetFile, StandardCopyOption.REPLACE_EXISTING);
                        synchronized (lock) {
                            targetCommitted = true;
                            if (activeReaders == 0 && !partDeleted) {
                                partDeleted = true;
                                deleteQuietly(partFile);
                            }
                        }
                    } finally {
                        deleteQuietly(copyTmp);
                    }
                }
                if (targetCommitted) {
                    progressiveSessions.remove(remoteUrl, this);
                    notifyCached(targetFile);
                }
            } catch (Exception e) {
                log.warn("Failed to commit cached media file {}: {}", targetFile, e.getMessage());
            }
        }

        private void markFallbackDirect() {
            boolean shouldDelete = false;
            synchronized (lock) {
                fallbackDirect = true;
                metaReady = true;
                lock.notifyAll();
                if (activeReaders == 0 && !partDeleted) {
                    shouldDelete = true;
                    partDeleted = true;
                }
            }
            progressiveSessions.remove(remoteUrl, this);
            if (shouldDelete) {
                deleteQuietly(partFile);
            }
        }

        private void markFailed(String reason) {
            log.debug("Progressive media cache failed for {}: {}", remoteUrl, reason);
            boolean shouldDelete = false;
            synchronized (lock) {
                failed = true;
                lock.notifyAll();
                if (activeReaders == 0 && !partDeleted) {
                    shouldDelete = true;
                    partDeleted = true;
                }
            }
            progressiveSessions.remove(remoteUrl, this);
            if (shouldDelete) {
                deleteQuietly(partFile);
            }
        }

        private void notifyProgress(double progress) {
            for (DoubleConsumer listener : progressListeners) {
                safeNotifyProgress(listener, progress);
            }
        }

        private void notifyCached(Path path) {
            for (Consumer<Path> listener : cachedListeners) {
                safeNotifyCached(listener, path);
            }
        }

        private void safeNotifyProgress(DoubleConsumer listener, double progress) {
            try {
                listener.accept(progress);
            } catch (Exception ignored) {
            }
        }

        private void safeNotifyCached(Consumer<Path> listener, Path path) {
            try {
                listener.accept(path);
            } catch (Exception ignored) {
            }
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (Exception ignored) {
        }
    }

    private RangeMeta parseUpstreamRangeMeta(Response resp) {
        String contentRange = resp.header("Content-Range");
        if (contentRange != null) {
            Matcher m = CONTENT_RANGE_PATTERN.matcher(contentRange);
            if (m.find()) {
                long start = Long.parseLong(m.group(1));
                long end = Long.parseLong(m.group(2));
                long total = Long.parseLong(m.group(3));
                return new RangeMeta(start, end, total);
            }
        }
        if (resp.code() == 200 && resp.body() != null) {
            long len = resp.body().contentLength();
            if (len > 0) {
                return new RangeMeta(0, len - 1, len);
            }
        }
        return null;
    }

    private static long[] parseClientRangeRaw(String rangeHeader) {
        if (rangeHeader == null || rangeHeader.isBlank()) {
            return null;
        }
        String value = rangeHeader.trim();
        if (!value.startsWith("bytes=")) {
            return null;
        }
        String spec = value.substring("bytes=".length()).split(",")[0].trim();
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        String startPart = spec.substring(0, dash).trim();
        String endPart = spec.substring(dash + 1).trim();
        try {
            long start = startPart.isEmpty() ? 0L : Long.parseLong(startPart);
            long end = endPart.isEmpty() ? -1L : Long.parseLong(endPart);
            if (start < 0 || (end >= 0 && end < start)) {
                return null;
            }
            return new long[] { start, end };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long[] parseRange(String rangeHeader, long fileSize) {
        if (rangeHeader == null || rangeHeader.isBlank()) {
            return null;
        }
        String value = rangeHeader.trim();
        if (!value.startsWith("bytes=")) {
            return null;
        }
        String spec = value.substring("bytes=".length()).split(",")[0].trim();
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        String startPart = spec.substring(0, dash).trim();
        String endPart = spec.substring(dash + 1).trim();
        try {
            long start;
            long end;
            if (startPart.isEmpty()) {
                long suffix = Long.parseLong(endPart);
                if (suffix <= 0) {
                    return null;
                }
                start = Math.max(0L, fileSize - suffix);
                end = fileSize - 1;
            } else {
                start = Long.parseLong(startPart);
                end = endPart.isEmpty() ? (fileSize - 1) : Math.min(Long.parseLong(endPart), fileSize - 1);
            }
            if (start < 0 || start >= fileSize || end < start) {
                return null;
            }
            return new long[] { start, end };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void copyIfPresent(Response src, Headers target, String name) {
        String val = src.header(name);
        if (val != null && !val.isBlank()) {
            target.set(name, val);
        }
    }

    private static void sendSimpleStatus(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
    }

    private static String extractExtension(String url) {
        String clean = url;
        int q = clean.indexOf('?');
        if (q >= 0) {
            clean = clean.substring(0, q);
        }
        int slash = clean.lastIndexOf('/');
        String name = slash >= 0 ? clean.substring(slash + 1) : clean;
        int dot = name.lastIndexOf('.');
        if (dot > 0 && dot < name.length() - 1) {
            String ext = name.substring(dot).toLowerCase(Locale.ROOT);
            if (ext.length() <= 8 && ext.matches("\\.[a-z0-9]+")) {
                return ext;
            }
        }
        return ".mp4";
    }

    private static String guessContentType(String url) {
        String ext = extractExtension(url);
        return switch (ext) {
            case ".mp4", ".m4v" -> "video/mp4";
            case ".mov" -> "video/quicktime";
            case ".webm" -> "video/webm";
            case ".mkv" -> "video/x-matroska";
            case ".mp3" -> "audio/mpeg";
            case ".wav" -> "audio/wav";
            case ".m4a", ".aac" -> "audio/mp4";
            case ".ogg" -> "audio/ogg";
            default -> "application/octet-stream";
        };
    }

    private static boolean isClientDisconnect(Throwable e) {
        Throwable t = e;
        while (t != null) {
            String msg = t.getMessage();
            if (msg != null && (msg.contains("中止")
                    || msg.contains("aborted")
                    || msg.contains("Broken pipe")
                    || msg.contains("Connection reset")
                    || msg.contains("insufficient bytes written")
                    || msg.contains("stream is closed"))) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    private record RangeMeta(long start, long end, long totalSize) {
    }
}
