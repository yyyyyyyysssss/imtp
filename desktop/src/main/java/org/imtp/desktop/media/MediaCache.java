package org.imtp.desktop.media;

import javafx.application.Platform;
import javafx.scene.image.Image;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.imtp.desktop.component.OKHttpClientHelper;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * 全局图片与头像缓存（LRU 内存缓存 + 失败 URL 负缓存 + 本地磁盘缓存 + 并发去重 + 按目标尺寸解码）。
 * 彻底消除虚拟滚动 ListView 复用时的重复网络请求、闪烁与 OOM。
 */
@Slf4j
public final class MediaCache {

    private static final int AVATAR_CACHE_LIMIT = 250;
    private static final int MEDIA_CACHE_LIMIT = 150;
    private static final long MAX_CACHE_BYTES = 15L * 1024 * 1024; // 15MB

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
    private static final ExecutorService IO_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final Path DISK_CACHE_DIR = resolveDiskCacheDir();

    private MediaCache() {
    }

    private static Path resolveDiskCacheDir() {
        try {
            Path dir = Path.of(System.getProperty("user.home"), ".imtp", "cache", "media");
            Files.createDirectories(dir);
            return dir;
        } catch (Exception e) {
            log.warn("Failed to create disk cache dir, memory-only cache enabled", e);
            return null;
        }
    }

    private static String cacheKey(String url, double reqW, double reqH) {
        int w = (int) Math.round(reqW);
        int h = (int) Math.round(reqH);
        return url + "#" + w + "x" + h;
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
        String key = cacheKey(url.trim(), reqW, reqH);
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

        String key = cacheKey(normalized, reqW, reqH);
        Map<String, Image> pool = isAvatar ? AVATAR_CACHE : MEDIA_CACHE;
        Image cached = pool.get(key);
        if (cached != null) {
            if (onSuccess != null) {
                onSuccess.accept(cached);
            }
            return;
        }

        CompletableFuture<Image> future = IN_FLIGHT.computeIfAbsent(key, k ->
                CompletableFuture.supplyAsync(() -> fetchAndDecode(normalized, reqW, reqH), IO_EXECUTOR)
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
        (isAvatar ? AVATAR_CACHE : MEDIA_CACHE).put(cacheKey(normalized, reqW, reqH), image);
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

            // 2. 磁盘缓存命中
            Path diskFile = diskPathFor(url);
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
                    if (diskFile != null) {
                        try {
                            Files.write(diskFile, bytes);
                        } catch (Exception ignored) {
                        }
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

    private static Path diskPathFor(String url) {
        if (DISK_CACHE_DIR == null) {
            return null;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return DISK_CACHE_DIR.resolve(sb.toString() + ".bin");
        } catch (Exception e) {
            return null;
        }
    }
}
