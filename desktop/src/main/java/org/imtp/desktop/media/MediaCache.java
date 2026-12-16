package org.imtp.desktop.media;

import javafx.application.Platform;
import javafx.scene.image.Image;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.imtp.desktop.component.OKHttpClientHelper;
import org.imtp.desktop.storage.AppPaths;
import org.imtp.desktop.storage.AppSettingsStore;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.stream.Stream;

/**
 * 全局图片与头像缓存（LRU 内存缓存 + 失败 URL 负缓存 + 本地磁盘缓存 + 并发去重 + 按目标尺寸解码）。
 * 彻底消除虚拟滚动 ListView 复用时的重复网络请求、闪烁与 OOM。
 */
@Slf4j
public final class MediaCache {

    private static final int AVATAR_CACHE_LIMIT = 250;
    private static final int MEDIA_CACHE_LIMIT = 150;
    private static final long MAX_CACHE_BYTES = 15L * 1024 * 1024; // 15MB 图片缓存上限
    private static final long MAX_VIDEO_CACHE_BYTES = 150L * 1024 * 1024; // 150MB 视频缓存上限
    private static final double AVATAR_BUCKET_SIZE = 128.0;
    private static final double THUMB_BUCKET_SIZE = 320.0;

    private static final Map<String, Image> AVATAR_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(AVATAR_CACHE_LIMIT, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Image> eldest) {
                    return size() > AVATAR_CACHE_LIMIT;
                }
            });

    private static final Map<String, Image> MEDIA_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(MEDIA_CACHE_LIMIT, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Image> eldest) {
                    return size() > MEDIA_CACHE_LIMIT;
                }
            });

    // 失败 URL 负缓存：一旦加载失败（404/超时/损坏），不再反复请求
    private static final Set<String> FAILED_URLS = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<String, CompletableFuture<Image>> IN_FLIGHT = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, CompletableFuture<Path>> VIDEO_IN_FLIGHT = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Set<DoubleConsumer>> VIDEO_PROGRESS_LISTENERS = new ConcurrentHashMap<>();
    private static final ExecutorService IO_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    private MediaCache() {
    }

    /**
     * 统计当前图片与视频磁盘缓存总占用字节数
     */
    public static long calculateDiskCacheBytes() {
        return AppPaths.calculateDirectorySize(AppPaths.getCacheDir());
    }

    /**
     * 一键清空图片与视频磁盘缓存（同步重置失败负缓存与内存缓存）
     */
    public static CompletableFuture<Long> clearDiskCache() {
        return CompletableFuture.supplyAsync(() -> {
            long before = calculateDiskCacheBytes();
            AVATAR_CACHE.clear();
            MEDIA_CACHE.clear();
            FAILED_URLS.clear();
            deleteDirectoryContents(AppPaths.getMediaCacheDir());
            deleteDirectoryContents(AppPaths.getVideoCacheDir());
            return before;
        }, IO_EXECUTOR);
    }

    /**
     * 按 AppSettings.maxCacheSizeMb 上限异步执行 LRU 淘汰（按最后修改时间优先清理最旧文件）
     */
    public static void pruneDiskCacheAsync() {
        IO_EXECUTOR.submit(() -> {
            long limitBytes = (long) Math.max(128, AppSettingsStore.get().getMaxCacheSizeMb()) * 1024L * 1024L;
            List<Path> files = new ArrayList<>();
            collectFiles(AppPaths.getMediaCacheDir(), files);
            collectFiles(AppPaths.getVideoCacheDir(), files);
            long total = 0L;
            for (Path p : files) {
                try {
                    total += Files.size(p);
                } catch (Exception ignored) {
                }
            }
            if (total <= limitBytes) {
                return;
            }
            files.sort(Comparator.comparingLong(MediaCache::safeLastModified));
            long target = (long) (limitBytes * 0.85);
            for (Path p : files) {
                if (total <= target) {
                    break;
                }
                try {
                    long sz = Files.size(p);
                    if (Files.deleteIfExists(p)) {
                        total -= sz;
                    }
                } catch (Exception ignored) {
                }
            }
            log.info("Pruned disk media cache down to {}", AppPaths.formatBytes(total));
        });
    }

    /**
     * 切换自定义缓存目录（自动创建 media/video 子目录并可选迁移已有缓存）
     */
    public static CompletableFuture<Boolean> changeCacheDir(Path targetDir, boolean migrateExisting) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Path oldDir = AppPaths.getCacheDir().toAbsolutePath().normalize();
                Path newDir = (targetDir != null ? targetDir : AppPaths.getDefaultCacheDir()).toAbsolutePath().normalize();
                Files.createDirectories(newDir.resolve("media"));
                Files.createDirectories(newDir.resolve("video"));
                if (!Files.isWritable(newDir)) {
                    return false;
                }
                if (migrateExisting && !oldDir.equals(newDir) && Files.exists(oldDir)) {
                    copyDirFiles(oldDir.resolve("media"), newDir.resolve("media"));
                    copyDirFiles(oldDir.resolve("video"), newDir.resolve("video"));
                }
                AppSettingsStore.update(s -> s.setCustomCacheDir(targetDir == null ? "" : newDir.toString()));
                return true;
            } catch (Exception e) {
                log.error("Failed to change cache directory", e);
                return false;
            }
        }, IO_EXECUTOR);
    }

    /**
     * 规范化缓存分桶尺寸：
     * - 头像（<=128px）统一复用同一 128px 桶，避免侧边栏(42px)/消息流(38px)/详情页(74px)重复解码与重复缓存
     * - 聊天缩略图（<=320px）统一复用 320px 桶，避免上传后因长宽比差异导致缓存未命中
     * - 大图预览（如 1800px）独立高分辨率缓存，并直接命中缩略图写入的本地磁盘原文件，零重复下载
     */
    private static double[] normalizeDecodeSize(boolean isAvatar, double reqW, double reqH) {
        if (isAvatar && reqW > 0 && reqH > 0 && reqW <= AVATAR_BUCKET_SIZE && reqH <= AVATAR_BUCKET_SIZE) {
            return new double[]{AVATAR_BUCKET_SIZE, AVATAR_BUCKET_SIZE};
        }
        if (!isAvatar && reqW > 0 && reqH > 0 && reqW <= THUMB_BUCKET_SIZE && reqH <= THUMB_BUCKET_SIZE) {
            return new double[]{THUMB_BUCKET_SIZE, THUMB_BUCKET_SIZE};
        }
        return new double[]{reqW, reqH};
    }

    private static String cacheKey(String url, boolean isAvatar, double reqW, double reqH) {
        double[] norm = normalizeDecodeSize(isAvatar, reqW, reqH);
        int w = (int) Math.round(norm[0]);
        int h = (int) Math.round(norm[1]);
        return url + "#" + (isAvatar ? "a" : "m") + w + "x" + h;
    }

    public static boolean isKnownFailed(String url) {
        return url == null || url.isBlank() || FAILED_URLS.contains(url.trim());
    }

    /**
     * 同步命中内存缓存，供 ListCell.updateItem 零延迟渲染
     */
    public static Image getCached(String url, boolean isAvatar, double reqW, double reqH) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String key = cacheKey(url.trim(), isAvatar, reqW, reqH);
        return (isAvatar ? AVATAR_CACHE : MEDIA_CACHE).get(key);
    }

    /**
     * 异步加载并缓存图片（命中内存缓存则立刻回调，未命中则去重异步加载）
     */
    public static void load(
            String url,
            boolean isAvatar,
            double reqW,
            double reqH,
            Consumer<Image> onSuccess,
            Runnable onError) {
        if (url == null || url.isBlank()) {
            if (onError != null) {
                onError.run();
            }
            return;
        }
        String normalized = url.trim();
        if (FAILED_URLS.contains(normalized)) {
            if (onError != null) {
                onError.run();
            }
            return;
        }

        double[] norm = normalizeDecodeSize(isAvatar, reqW, reqH);
        String key = cacheKey(normalized, isAvatar, reqW, reqH);
        Map<String, Image> pool = isAvatar ? AVATAR_CACHE : MEDIA_CACHE;
        Image cached = pool.get(key);
        if (cached != null) {
            if (onSuccess != null) {
                onSuccess.accept(cached);
            }
            return;
        }

        CompletableFuture<Image> future = IN_FLIGHT.computeIfAbsent(key, k ->
                CompletableFuture.supplyAsync(() -> fetchAndDecode(normalized, norm[0], norm[1]), IO_EXECUTOR)
                        .whenComplete((img, err) -> {
                            IN_FLIGHT.remove(k);
                            if (img != null && !img.isError()) {
                                pool.put(k, img);
                            } else {
                                FAILED_URLS.add(normalized);
                            }
                        })
        );

        future.whenComplete((img, err) -> Platform.runLater(() -> {
            if (img != null && !img.isError()) {
                if (onSuccess != null) {
                    onSuccess.accept(img);
                }
            } else if (onError != null) {
                onError.run();
            }
        }));
    }

    public static void putLocalImage(String keyUrl, Image image, boolean isAvatar, double reqW, double reqH) {
        if (keyUrl == null || image == null || image.isError()) {
            return;
        }
        String normalized = keyUrl.trim();
        FAILED_URLS.remove(normalized);
        (isAvatar ? AVATAR_CACHE : MEDIA_CACHE).put(cacheKey(normalized, isAvatar, reqW, reqH), image);
    }

    /**
     * 查询视频本地磁盘缓存（若为本地文件或已缓存则返回本地 Path，否则返回 null）
     */
    public static Path getCachedVideoFile(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String normalized = url.trim();
        try {
            if (normalized.startsWith("file:")) {
                Path p = Path.of(new java.net.URI(normalized));
                return Files.exists(p) ? p : null;
            }
            if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
                Path p = Path.of(normalized);
                return Files.exists(p) ? p : null;
            }
            Path diskFile = videoDiskPathFor(normalized);
            if (diskFile != null && Files.exists(diskFile) && Files.size(diskFile) > 0) {
                return diskFile;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * 解析视频播放 URI：命中本地磁盘缓存则直接返回 file:// URI（0缓冲、拖动秒跳），
     * 否则返回进程内 LocalMediaProxy 地址边下边播，并同步后台去重缓存到本地磁盘供下次秒开。
     */
    public static String resolvePlayableVideoUri(String url) {
        if (url == null || url.isBlank()) {
            return url;
        }
        Path cached = getCachedVideoFile(url);
        if (cached != null) {
            return cached.toUri().toString();
        }
        return LocalMediaProxy.getInstance().register(url, true, null, null);
    }

    public static void cacheLocalVideoFile(String remoteUrl, File localFile) {
        if (remoteUrl == null || remoteUrl.isBlank() || localFile == null || !localFile.exists()) {
            return;
        }
        Path target = videoDiskPathFor(remoteUrl.trim());
        if (target == null || Files.exists(target)) {
            return;
        }
        IO_EXECUTOR.submit(() -> {
            try {
                if (localFile.length() <= MAX_VIDEO_CACHE_BYTES) {
                    Path tmp = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
                    Files.copy(localFile.toPath(), tmp, StandardCopyOption.REPLACE_EXISTING);
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception ignored) {
            }
        });
    }

    /**
     * 确保视频已通过 OKHttpClientHelper 缓存到本地磁盘（支持 HTTPS 证书信任、鉴权头、实时下载进度回调与并发去重）。
     * 若命中本地缓存则立即完成；若超过本地缓存上限则返回 null 供调用方回退流式播放；若网络/HTTP 异常则以异常完成。
     */
    public static CompletableFuture<Path> ensureVideoCached(String url, DoubleConsumer onProgress) {
        if (url == null || url.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("视频地址为空"));
        }
        Path cached = getCachedVideoFile(url);
        if (cached != null) {
            if (onProgress != null) {
                onProgress.accept(1.0);
            }
            return CompletableFuture.completedFuture(cached);
        }
        String normalized = url.trim();
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
            return CompletableFuture.failedFuture(new IOException("本地视频文件不存在: " + normalized));
        }
        Path target = videoDiskPathFor(normalized);
        if (target == null) {
            return CompletableFuture.failedFuture(new IOException("无法创建视频缓存路径"));
        }
        if (onProgress != null) {
            VIDEO_PROGRESS_LISTENERS.computeIfAbsent(normalized, k -> ConcurrentHashMap.newKeySet()).add(onProgress);
        }
        CompletableFuture<Path> future = VIDEO_IN_FLIGHT.computeIfAbsent(normalized, k ->
                CompletableFuture.supplyAsync(() -> downloadVideoToCache(normalized, target), IO_EXECUTOR)
                        .whenComplete((p, err) -> {
                            VIDEO_IN_FLIGHT.remove(k);
                            VIDEO_PROGRESS_LISTENERS.remove(k);
                        })
        );
        return future;
    }

    public static void cacheVideoAsync(String url) {
        if (url == null || url.isBlank()) {
            return;
        }
        String normalized = url.trim();
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
            return;
        }
        ensureVideoCached(normalized, null).exceptionally(ex -> {
            log.debug("Background video cache skipped for {}: {}", normalized, ex.getMessage());
            return null;
        });
    }

    private static Path downloadVideoToCache(String normalized, Path target) {
        Path tmp = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Request req = new Request.Builder().url(normalized).get().build();
            okhttp3.OkHttpClient videoClient = OKHttpClientHelper.getInstance()
                    .rawClient()
                    .newBuilder()
                    .readTimeout(60, TimeUnit.SECONDS)
                    .build();
            try (Response resp = videoClient.newCall(req).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) {
                    throw new IOException("HTTP " + resp.code());
                }
                long contentLen = resp.body().contentLength();
                if (contentLen > MAX_VIDEO_CACHE_BYTES) {
                    log.info("Video size {} exceeds local cache limit {}, fallback to streaming", contentLen, MAX_VIDEO_CACHE_BYTES);
                    return null;
                }
                try (var in = resp.body().byteStream(); var out = Files.newOutputStream(tmp)) {
                    byte[] buf = new byte[64 * 1024];
                    long total = 0;
                    int lastPercent = -1;
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        total += n;
                        if (total > MAX_VIDEO_CACHE_BYTES) {
                            return null;
                        }
                        out.write(buf, 0, n);
                        if (contentLen > 0) {
                            int percent = (int) Math.min(99, (total * 100) / contentLen);
                            if (percent != lastPercent) {
                                lastPercent = percent;
                                notifyVideoProgress(normalized, percent / 100.0);
                            }
                        }
                    }
                }
                if (!Files.exists(tmp) || Files.size(tmp) == 0) {
                    throw new IOException("下载的视频内容为空");
                }
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                notifyVideoProgress(normalized, 1.0);
                return target;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (Exception ignored) {
            }
        }
    }

    private static void notifyVideoProgress(String url, double progress) {
        Set<DoubleConsumer> listeners = VIDEO_PROGRESS_LISTENERS.get(url);
        if (listeners == null || listeners.isEmpty()) {
            return;
        }
        for (DoubleConsumer listener : listeners) {
            try {
                listener.accept(progress);
            } catch (Exception ignored) {
            }
        }
    }

    private static Image fetchAndDecode(String url, double reqW, double reqH) {
        try {
            // 1. 本地文件 URL
            if (url.startsWith("file:")) {
                File f = new File(new java.net.URI(url));
                if (!f.exists()) {
                    return null;
                }
                byte[] bytes = Files.readAllBytes(f.toPath());
                return decodeBytes(bytes, reqW, reqH);
            }
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                File f = new File(url);
                if (f.exists()) {
                    byte[] bytes = Files.readAllBytes(f.toPath());
                    return decodeBytes(bytes, reqW, reqH);
                }
                return null;
            }

            // 2. 磁盘缓存命中（按真实图片后缀依次查找，同时兼容历史 .bin 缓存）
            Path diskFile = findExistingMediaDiskFile(url);
            if (diskFile != null && Files.exists(diskFile)) {
                byte[] cachedBytes = Files.readAllBytes(diskFile);
                if (cachedBytes.length > 0) {
                    Image img = decodeBytes(cachedBytes, reqW, reqH);
                    if (img != null && !img.isError()) {
                        return img;
                    }
                    Files.deleteIfExists(diskFile);
                }
            }

            // 3. 网络拉取（使用共享 OkHttp 连接池）
            Request req = new Request.Builder().url(url).get().build();
            try (Response resp = OKHttpClientHelper.getInstance().rawClient().newCall(req).execute()) {
                if (!resp.isSuccessful()) {
                    return null;
                }
                ResponseBody body = resp.body();
                if (body == null) {
                    return null;
                }
                long len = body.contentLength();
                if (len > MAX_CACHE_BYTES) {
                    return null;
                }
                byte[] bytes = body.bytes();
                if (bytes.length == 0 || bytes.length > MAX_CACHE_BYTES) {
                    return null;
                }
                Image img = decodeBytes(bytes, reqW, reqH);
                if (img != null && !img.isError()) {
                    String ext = detectImageExtension(bytes, url);
                    Path targetFile = hashedPath(AppPaths.getMediaCacheDir(), url, ext);
                    if (targetFile != null) {
                        writeAtomically(targetFile, bytes);
                    }
                    return img;
                }
                return null;
            }
        } catch (Exception e) {
            log.debug("MediaCache load failed for {}: {}", url, e.getMessage());
            return null;
        }
    }

    private static Image decodeBytes(byte[] bytes, double reqW, double reqH) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        // 按目标展示像素的 2 倍（兼容高分屏 DPI）解码，避免 4K 原图浪费显存
        double targetW = reqW > 0 ? reqW * 2.0 : 0;
        double targetH = reqH > 0 ? reqH * 2.0 : 0;
        Image img = new Image(new ByteArrayInputStream(bytes), targetW, targetH, true, true);
        return img.isError() ? null : img;
    }

    private static void writeAtomically(Path target, byte[] bytes) {
        Path tmp = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            Files.write(tmp, bytes);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception ignored) {
            try {
                Files.deleteIfExists(tmp);
            } catch (Exception ignored2) {
            }
        }
    }

    private static final String[] MEDIA_EXT_CANDIDATES = {".jpg", ".png", ".webp", ".gif", ".bmp", ".bin"};

    private static Path findExistingMediaDiskFile(String url) {
        Path dir = AppPaths.getMediaCacheDir();
        String hash = sha256Hex(url);
        if (dir == null || hash == null) {
            return null;
        }
        for (String ext : MEDIA_EXT_CANDIDATES) {
            Path p = dir.resolve(hash + ext);
            if (Files.exists(p)) {
                return p;
            }
        }
        return null;
    }

    /**
     * 通过文件头魔数识别真实图片格式后缀，保证打开缓存目录时可直接预览缩略图
     */
    private static String detectImageExtension(byte[] bytes, String url) {
        if (bytes != null && bytes.length >= 12) {
            if ((bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47) {
                return ".png";
            }
            if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
                return ".jpg";
            }
            if (bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8') {
                return ".gif";
            }
            if (bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                    && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
                return ".webp";
            }
            if (bytes[0] == 'B' && bytes[1] == 'M') {
                return ".bmp";
            }
        }
        String lower = url != null ? url.toLowerCase(Locale.ROOT) : "";
        int q = lower.indexOf('?');
        if (q >= 0) lower = lower.substring(0, q);
        if (lower.endsWith(".png")) return ".png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return ".jpg";
        if (lower.endsWith(".webp")) return ".webp";
        if (lower.endsWith(".gif")) return ".gif";
        if (lower.endsWith(".bmp")) return ".bmp";
        return ".jpg";
    }

    static long maxVideoCacheBytes() {
        return MAX_VIDEO_CACHE_BYTES;
    }

    static Path videoCacheTargetPath(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String normalized = url.trim();
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
            return null;
        }
        return videoDiskPathFor(normalized);
    }

    private static Path videoDiskPathFor(String url) {
        String ext = ".mp4";
        if (url != null) {
            String lower = url.toLowerCase(Locale.ROOT);
            int q = lower.indexOf('?');
            if (q >= 0) lower = lower.substring(0, q);
            if (lower.endsWith(".mov")) ext = ".mov";
            else if (lower.endsWith(".webm")) ext = ".webm";
            else if (lower.endsWith(".mkv")) ext = ".mkv";
        }
        return hashedPath(AppPaths.getVideoCacheDir(), url, ext);
    }

    private static void collectFiles(Path dir, List<Path> out) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(Files::isRegularFile).forEach(out::add);
        } catch (Exception ignored) {
        }
    }

    private static long safeLastModified(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (Exception e) {
            return 0L;
        }
    }

    private static void deleteDirectoryContents(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    try {
                        Files.deleteIfExists(file);
                    } catch (Exception ignored) {
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception ignored) {
        }
    }

    private static void copyDirFiles(Path srcDir, Path dstDir) {
        if (srcDir == null || !Files.exists(srcDir)) return;
        try {
            Files.createDirectories(dstDir);
            try (Stream<Path> s = Files.list(srcDir)) {
                s.filter(Files::isRegularFile).forEach(f -> {
                    try {
                        Files.copy(f, dstDir.resolve(f.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                    } catch (Exception ignored) {
                    }
                });
            }
        } catch (Exception ignored) {
        }
    }

    private static Path hashedPath(Path dir, String url, String ext) {
        String hash = sha256Hex(url);
        if (dir == null || hash == null) {
            return null;
        }
        return dir.resolve(hash + ext);
    }

    private static String sha256Hex(String url) {
        if (url == null) {
            return null;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }
}
