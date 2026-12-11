package org.imtp.desktop.webrtc;

import dev.onvoid.webrtc.media.FourCC;
import dev.onvoid.webrtc.media.video.I420Buffer;
import dev.onvoid.webrtc.media.video.VideoBufferConverter;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoTrackSink;
import javafx.application.Platform;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelBuffer;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import lombok.extern.slf4j.Slf4j;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 JavaFX PixelBuffer 的零拷贝 WebRTC 视频帧渲染器（带掉帧保护，避免 FX 线程积压）
 */
@Slf4j
public class VideoFrameRenderer implements VideoTrackSink {

    private final ImageView targetView;
    private final AtomicBoolean framePending = new AtomicBoolean(false);
    private final Object lock = new Object();

    private ByteBuffer pixelBytes;
    private PixelBuffer<ByteBuffer> pixelBuffer;
    private WritableImage writableImage;
    private int width;
    private int height;

    public VideoFrameRenderer(ImageView targetView) {
        this.targetView = targetView;
    }

    @Override
    public void onVideoFrame(VideoFrame frame) {
        if (frame == null || frame.buffer == null) {
            return;
        }
        // 上一帧尚未刷新到 GPU 时丢弃当前帧，确保低延迟不积压
        if (!framePending.compareAndSet(false, true)) {
            return;
        }
        I420Buffer i420 = null;
        try {
            i420 = frame.buffer.toI420();
            int w = i420.getWidth();
            int h = i420.getHeight();
            if (w <= 0 || h <= 0) {
                framePending.set(false);
                return;
            }

            boolean recreated = false;
            synchronized (lock) {
                if (pixelBuffer == null || w != width || h != height) {
                    width = w;
                    height = h;
                    pixelBytes = ByteBuffer.allocateDirect(w * h * 4);
                    pixelBuffer = new PixelBuffer<>(w, h, pixelBytes, PixelFormat.getByteBgraPreInstance());
                    writableImage = new WritableImage(pixelBuffer);
                    recreated = true;
                }
                pixelBytes.clear();
                VideoBufferConverter.convertFromI420(i420, pixelBytes, FourCC.ARGB);
            }

            final boolean needSetImage = recreated;
            final WritableImage imgRef = writableImage;
            final PixelBuffer<ByteBuffer> pbRef = pixelBuffer;

            Platform.runLater(() -> {
                try {
                    if (needSetImage || targetView.getImage() != imgRef) {
                        targetView.setImage(imgRef);
                    }
                    if (pbRef != null) {
                        pbRef.updateBuffer(b -> null);
                    }
                } finally {
                    framePending.set(false);
                }
            });
        } catch (Exception e) {
            framePending.set(false);
            log.debug("Render video frame error: {}", e.getMessage());
        } finally {
            if (i420 != null) {
                try {
                    i420.release();
                } catch (Exception ignored) {
                }
            }
        }
    }

    public void clear() {
        synchronized (lock) {
            pixelBuffer = null;
            pixelBytes = null;
            writableImage = null;
            width = 0;
            height = 0;
        }
        Platform.runLater(() -> targetView.setImage(null));
    }
}
