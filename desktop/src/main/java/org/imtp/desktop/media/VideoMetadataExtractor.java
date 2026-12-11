package org.imtp.desktop.media;

import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.scene.SnapshotParameters;
import javafx.scene.image.WritableImage;
import javafx.scene.media.Media;
import javafx.scene.media.MediaPlayer;
import javafx.scene.media.MediaView;
import javafx.scene.paint.Color;
import javafx.util.Duration;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 零 JavaCV 依赖的视频元数据与首帧缩略图提取器（基于 JavaFX 原生 Media / MediaPlayer）。
 */
@Slf4j
public final class VideoMetadataExtractor {

    @Getter
    @AllArgsConstructor
    public static class VideoInfo {
        private final double width;
        private final double height;
        private final long durationSeconds;
        private final String durationDesc;
        private final WritableImage thumbnail;
        private final byte[] thumbnailPngBytes;
    }

    private VideoMetadataExtractor() {
    }

    public static CompletableFuture<VideoInfo> extract(File videoFile) {
        CompletableFuture<VideoInfo> future = new CompletableFuture<>();
        if (videoFile == null || !videoFile.exists()) {
            future.complete(fallbackInfo());
            return future;
        }

        Platform.runLater(() -> {
            try {
                Media media = new Media(videoFile.toURI().toString());
                MediaPlayer player = new MediaPlayer(media);
                player.setMute(true);
                MediaView mediaView = new MediaView(player);

                Runnable cleanup = () -> {
                    try {
                        player.stop();
                        player.dispose();
                    } catch (Exception ignored) {
                    }
                };

                player.setOnError(() -> {
                    log.warn("JavaFX MediaPlayer failed to inspect video {}: {}",
                            videoFile.getName(), player.getError());
                    cleanup.run();
                    future.complete(fallbackInfo());
                });

                media.setOnError(() -> {
                    log.warn("JavaFX Media error for {}: {}", videoFile.getName(), media.getError());
                    cleanup.run();
                    future.complete(fallbackInfo());
                });

                player.setOnReady(() -> {
                    double w = media.getWidth() > 0 ? media.getWidth() : 640;
                    double h = media.getHeight() > 0 ? media.getHeight() : 360;
                    Duration total = media.getDuration();
                    long seconds = (total != null && !total.isUnknown() && !total.isIndefinite())
                            ? Math.max(0, Math.round(total.toSeconds()))
                            : 0;
                    String durationDesc = formatDuration(seconds);

                    // 限制缩略图尺寸，避免超大视频截图耗内存
                    double scale = Math.min(480.0 / w, 480.0 / h);
                    scale = Math.min(scale, 1.0);
                    mediaView.setFitWidth(Math.max(120, Math.round(w * scale)));
                    mediaView.setFitHeight(Math.max(90, Math.round(h * scale)));
                    mediaView.setPreserveRatio(true);

                    // 短暂播放解码首帧后截屏
                    player.play();
                    CompletableFuture.delayedExecutor(260, TimeUnit.MILLISECONDS).execute(() ->
                            Platform.runLater(() -> {
                                try {
                                    player.pause();
                                    SnapshotParameters params = new SnapshotParameters();
                                    params.setFill(Color.BLACK);
                                    WritableImage snap = mediaView.snapshot(params, null);
                                    byte[] pngBytes = toPngBytes(snap);
                                    cleanup.run();
                                    future.complete(new VideoInfo(w, h, seconds, durationDesc, snap, pngBytes));
                                } catch (Exception ex) {
                                    log.warn("Snapshot video thumbnail failed", ex);
                                    cleanup.run();
                                    future.complete(new VideoInfo(w, h, seconds, durationDesc, null, null));
                                }
                            }));
                });
            } catch (Exception e) {
                log.warn("Video metadata extraction fallback for {}: {}", videoFile.getName(), e.getMessage());
                future.complete(fallbackInfo());
            }
        });

        // 兜底超时（4 秒），保证永不阻塞发送流程
        return future.completeOnTimeout(fallbackInfo(), 4, TimeUnit.SECONDS);
    }

    private static VideoInfo fallbackInfo() {
        return new VideoInfo(640, 360, 0, "00:00", null, null);
    }

    private static byte[] toPngBytes(WritableImage img) {
        if (img == null) {
            return null;
        }
        try {
            BufferedImage bi = SwingFXUtils.fromFXImage(img, null);
            if (bi == null) {
                return null;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ImageIO.write(bi, "png", baos);
            return baos.toByteArray();
        } catch (Exception e) {
            log.warn("Convert thumbnail to PNG failed", e);
            return null;
        }
    }

    public static String formatDuration(long seconds) {
        long h = seconds / 3600;
        long m = (seconds % 3600) / 60;
        long s = seconds % 60;
        if (h > 0) {
            return String.format("%02d:%02d:%02d", h, m, s);
        }
        return String.format("%02d:%02d", m, s);
    }
}
