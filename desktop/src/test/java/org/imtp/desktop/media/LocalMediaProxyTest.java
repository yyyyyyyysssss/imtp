package org.imtp.desktop.media;

import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.Assert;
import org.junit.Test;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 验证 LocalMediaProxy 的白名单校验、HEAD 探测、分片拼接以及单路渐进式缓存落盘能力
 */
public class LocalMediaProxyTest {

    @Test
    public void testChunkedRangeStitchingAndWhitelistSecurity() throws Exception {
        // 构造 10KB 测试视频负载，模拟后端单次 Range 最多返回 3KB 分片
        byte[] payload = new byte[10 * 1024];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i % 251);
        }
        int upstreamMaxChunk = 3 * 1024;
        AtomicInteger upstreamCalls = new AtomicInteger(0);

        HttpServer mockUpstream = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16);
        mockUpstream.createContext("/file/test.mp4", exchange -> {
            upstreamCalls.incrementAndGet();
            String range = exchange.getRequestHeaders().getFirst("Range");
            int start = 0;
            int end = payload.length - 1;
            if (range != null && range.startsWith("bytes=")) {
                String spec = range.substring("bytes=".length());
                String[] parts = spec.split("-", -1);
                start = parts[0].isEmpty() ? 0 : Integer.parseInt(parts[0]);
                int reqEnd = parts.length > 1 && !parts[1].isEmpty() ? Integer.parseInt(parts[1]) : (payload.length - 1);
                // 模拟服务端分片上限
                end = Math.min(reqEnd, Math.min(start + upstreamMaxChunk - 1, payload.length - 1));
            }
            int len = end - start + 1;
            exchange.getResponseHeaders().set("Content-Type", "video/mp4");
            exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
            exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + payload.length);
            exchange.sendResponseHeaders(206, len);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload, start, len);
            }
            exchange.close();
        });
        mockUpstream.start();

        OkHttpClient client = new OkHttpClient();
        LocalMediaProxy proxy = LocalMediaProxy.createForTest(client);
        try {
            String remoteUrl = "http://127.0.0.1:" + mockUpstream.getAddress().getPort() + "/file/test.mp4";
            String proxyUri = proxy.register(remoteUrl);
            Assert.assertTrue("Proxy URI should preserve .mp4 extension", proxyUri.endsWith(".mp4"));
            Assert.assertTrue("Proxy URI must bind 127.0.0.1", proxyUri.startsWith("http://127.0.0.1:"));

            // 1. HEAD 探测返回完整文件总大小
            try (Response headResp = client.newCall(new Request.Builder().url(proxyUri).head().build()).execute()) {
                Assert.assertEquals(200, headResp.code());
                Assert.assertEquals(String.valueOf(payload.length), headResp.header("Content-Length"));
                Assert.assertEquals("bytes", headResp.header("Accept-Ranges"));
            }

            // 2. 开放式 Range 请求（bytes=1024-），验证代理自动拼接多个 3KB 上游分片为完整连续流
            upstreamCalls.set(0);
            try (Response rangeResp = client.newCall(
                    new Request.Builder().url(proxyUri).header("Range", "bytes=1024-").get().build()).execute()) {
                Assert.assertEquals(206, rangeResp.code());
                Assert.assertEquals("bytes 1024-" + (payload.length - 1) + "/" + payload.length,
                        rangeResp.header("Content-Range"));
                byte[] body = rangeResp.body().bytes();
                byte[] expected = Arrays.copyOfRange(payload, 1024, payload.length);
                Assert.assertArrayEquals(expected, body);
                Assert.assertTrue("Should stitch multiple upstream chunks", upstreamCalls.get() >= 3);
            }

            // 3. 注销后返回 404，防止未注册 URL 被滥用
            proxy.unregister(proxyUri);
            try (Response notFoundResp = client.newCall(new Request.Builder().url(proxyUri).get().build()).execute()) {
                Assert.assertEquals(404, notFoundResp.code());
            }
        } finally {
            proxy.stop();
            mockUpstream.stop(0);
        }
    }

    @Test
    public void testProgressiveSingleDownloadCache() throws Exception {
        byte[] payload = new byte[128 * 1024];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) ((i * 13) % 251);
        }
        AtomicInteger upstreamCalls = new AtomicInteger(0);

        HttpServer mockUpstream = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16);
        mockUpstream.createContext("/file/progressive.mp4", exchange -> {
            upstreamCalls.incrementAndGet();
            exchange.getResponseHeaders().set("Content-Type", "video/mp4");
            exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                // 模拟慢速流式下载，确保边下边播与进度回调真实发生
                int chunk = 16 * 1024;
                for (int off = 0; off < payload.length; off += chunk) {
                    int len = Math.min(chunk, payload.length - off);
                    out.write(payload, off, len);
                    out.flush();
                    Thread.sleep(15);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        mockUpstream.start();

        Path tempDir = Files.createTempDirectory("imtp-proxy-cache-test");
        Path cacheTarget = tempDir.resolve("video-cache.mp4");
        OkHttpClient client = new OkHttpClient();
        LocalMediaProxy proxy = LocalMediaProxy.createForTest(client, url -> cacheTarget, 10 * 1024 * 1024L);
        try {
            String remoteUrl = "http://127.0.0.1:" + mockUpstream.getAddress().getPort() + "/file/progressive.mp4";
            CountDownLatch cachedLatch = new CountDownLatch(1);
            AtomicReference<Path> cachedPathRef = new AtomicReference<>();
            AtomicReference<Double> maxProgress = new AtomicReference<>(0.0);

            String proxyUri = proxy.register(
                    remoteUrl,
                    true,
                    p -> maxProgress.accumulateAndGet(p, Math::max),
                    path -> {
                        cachedPathRef.set(path);
                        cachedLatch.countDown();
                    }
            );

            // 1. HEAD 探测复用同一单路会话
            try (Response headResp = client.newCall(new Request.Builder().url(proxyUri).head().build()).execute()) {
                Assert.assertEquals(200, headResp.code());
                Assert.assertEquals(String.valueOf(payload.length), headResp.header("Content-Length"));
            }

            // 2. 全量 GET 边下边播
            try (Response fullResp = client.newCall(new Request.Builder().url(proxyUri).get().build()).execute()) {
                Assert.assertEquals(200, fullResp.code());
                byte[] received = fullResp.body().bytes();
                Assert.assertArrayEquals(payload, received);
            }

            // 3. 验证单路下载完成后正常落盘（Windows 下无文件锁冲突）且仅发起过 1 次上游请求
            Assert.assertTrue("Cache file should be committed promptly", cachedLatch.await(5, TimeUnit.SECONDS));
            Assert.assertEquals(cacheTarget, cachedPathRef.get());
            Assert.assertTrue("Progress should reach 1.0", maxProgress.get() >= 0.99);
            Assert.assertTrue("Cached file must exist on disk", Files.exists(cacheTarget));
            Assert.assertArrayEquals(payload, Files.readAllBytes(cacheTarget));
            Assert.assertEquals("Should only issue ONE upstream download", 1, upstreamCalls.get());

            // 4. 落盘后再次 Range 读取直接命中本地缓存，不再访问上游
            try (Response cachedRange = client.newCall(
                    new Request.Builder().url(proxyUri).header("Range", "bytes=4096-8191").get().build()).execute()) {
                Assert.assertEquals(206, cachedRange.code());
                byte[] slice = cachedRange.body().bytes();
                Assert.assertArrayEquals(Arrays.copyOfRange(payload, 4096, 8192), slice);
            }
            Assert.assertEquals("Subsequent reads must hit local cache without upstream calls", 1, upstreamCalls.get());
        } finally {
            proxy.stop();
            mockUpstream.stop(0);
            Files.walk(tempDir)
                    .sorted((a, b) -> b.compareTo(a))
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (Exception ignored) {
                        }
                    });
        }
    }
}
