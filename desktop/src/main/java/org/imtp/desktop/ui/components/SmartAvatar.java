package org.imtp.desktop.ui.components;

import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import org.imtp.desktop.media.MediaCache;

/**
 * 智能头像组件：
 * 1. 内置 MediaCache 命中同步渲染（ListView 滚动 0ms 零闪烁、不重复请求）
 * 2. 失败 URL 负缓存（绝不随滚动重试）
 * 3. 无头像或失败时展示名称首字 + 稳定主题渐变色底
 */
public class SmartAvatar extends StackPane {

    private static final String[] GRADIENTS = {
            "linear-gradient(to bottom right, #3B82F6, #2563EB)",
            "linear-gradient(to bottom right, #6366F1, #4F46E5)",
            "linear-gradient(to bottom right, #0EA5E9, #0284C7)",
            "linear-gradient(to bottom right, #10B981, #059669)",
            "linear-gradient(to bottom right, #F59E0B, #D97706)",
            "linear-gradient(to bottom right, #EC4899, #DB2777)",
            "linear-gradient(to bottom right, #8B5CF6, #7C3AED)",
            "linear-gradient(to bottom right, #14B8A6, #0D9488)"
    };

    private final double size;
    private final boolean circle;
    private final Label initialLabel;
    private final ImageView imageView;
    private String currentUrl;
    private long requestSeq = 0;

    public SmartAvatar(double size, boolean circle) {
        this.size = size;
        this.circle = circle;

        setMinSize(size, size);
        setPrefSize(size, size);
        setMaxSize(size, size);
        setAlignment(Pos.CENTER);

        double radius = circle ? size : Math.max(12, Math.round(size * 0.56));
        Rectangle clip = new Rectangle(size, size);
        clip.setArcWidth(radius);
        clip.setArcHeight(radius);
        setClip(clip);

        this.initialLabel = new Label("?");
        this.initialLabel.setTextFill(Color.WHITE);
        this.initialLabel.setStyle(String.format(
                "-fx-font-size: %.0fpx; -fx-font-weight: 700; -fx-text-fill: #FFFFFF;",
                Math.max(12.0, Math.round(size * 0.42))));

        this.imageView = new ImageView();
        this.imageView.setFitWidth(size);
        this.imageView.setFitHeight(size);
        this.imageView.setPreserveRatio(false);
        this.imageView.setSmooth(true);
        this.imageView.setVisible(false);

        getChildren().addAll(initialLabel, imageView);
    }

    public void setAvatar(String url, String displayName, Object seedObj) {
        String normalizedUrl = url == null ? "" : url.trim();
        String initial = extractInitial(displayName);
        String seed = seedObj != null ? String.valueOf(seedObj) : (displayName != null ? displayName : initial);

        initialLabel.setText(initial);
        String radiusCss = circle ? "999px" : Math.max(6, Math.round(size * 0.28)) + "px";
        setStyle("-fx-background-color: " + gradientFor(seed) + "; -fx-background-radius: " + radiusCss + ";");

        if (normalizedUrl.equals(this.currentUrl) && imageView.isVisible() && imageView.getImage() != null) {
            return;
        }
        this.currentUrl = normalizedUrl;
        final long token = ++requestSeq;

        if (normalizedUrl.isEmpty() || MediaCache.isKnownFailed(normalizedUrl)) {
            showPlaceholder();
            return;
        }

        // 1. 优先同步命中内存缓存，滚动复用瞬间渲染
        Image cached = MediaCache.getCached(normalizedUrl, true, size, size);
        if (cached != null) {
            showImage(cached);
            return;
        }

        // 2. 异步加载，期间先展示首字占位避免闪烁
        showPlaceholder();
        MediaCache.load(
                normalizedUrl,
                true,
                size,
                size,
                img -> {
                    if (token == requestSeq && normalizedUrl.equals(this.currentUrl)) {
                        showImage(img);
                    }
                },
                () -> {
                    if (token == requestSeq && normalizedUrl.equals(this.currentUrl)) {
                        showPlaceholder();
                    }
                });
    }

    private void showImage(Image img) {
        imageView.setImage(img);
        imageView.setVisible(true);
        initialLabel.setVisible(false);
    }

    private void showPlaceholder() {
        imageView.setImage(null);
        imageView.setVisible(false);
        initialLabel.setVisible(true);
    }

    public static String extractInitial(String name) {
        if (name == null) {
            return "?";
        }
        String trimmed = name.trim();
        if (trimmed.isEmpty()) {
            return "?";
        }
        int cp = trimmed.codePointAt(0);
        return new String(Character.toChars(cp)).toUpperCase();
    }

    public static String gradientFor(String seed) {
        String s = seed == null || seed.isEmpty() ? "oxygen" : seed;
        int hash = 0;
        for (int i = 0; i < s.length(); i++) {
            hash = hash * 31 + s.charAt(i);
        }
        return GRADIENTS[Math.abs(hash) % GRADIENTS.length];
    }
}
