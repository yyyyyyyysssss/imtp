package org.imtp.desktop.ui.components;

import javafx.embed.swing.SwingFXUtils;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.stage.Screen;
import lombok.extern.slf4j.Slf4j;
import org.imtp.desktop.util.ResourceUtils;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.net.URL;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Oxygen 品牌 Logo 组件：
 * - 加载高清静态资源 /img/oxygen_logo.png（512×512），并根据当前显示器 DPI 缩放比（如 2K 125%/150%、4K 200%）
 *   通过多级渐进式双三次降采样生成与屏幕物理像素 1:1 对齐的位图，彻底消除 JavaFX 单步 GPU 双线性缩图模糊
 * - 将柔和光影独立置于底层节点，避免 DropShadow 离屏缓存二次柔化 Logo 边缘
 */
@Slf4j
public class OxygenLogo extends StackPane {

    private static volatile BufferedImage masterLogo;
    private static final Map<Integer, Image> SCALED_CACHE = new ConcurrentHashMap<>();

    public OxygenLogo(double size) {
        this(size, true);
    }

    public OxygenLogo(double size, boolean withShadow) {
        setMinSize(size, size);
        setPrefSize(size, size);
        setMaxSize(size, size);
        setSnapToPixel(true);

        if (withShadow) {
            Region glow = new Region();
            glow.setMinSize(size * 0.88, size * 0.88);
            glow.setPrefSize(size * 0.88, size * 0.88);
            glow.setMaxSize(size * 0.88, size * 0.88);
            double radius = Math.max(8, Math.round(size * 0.23));
            glow.setStyle(String.format(
                    "-fx-background-color: rgba(20, 150, 235, 0.22); " +
                    "-fx-background-radius: %.0fpx; " +
                    "-fx-effect: dropshadow(gaussian, rgba(20, 150, 235, 0.34), %.0f, 0, 0, %.0f);",
                    radius, Math.max(12.0, size * 0.28), Math.max(4.0, size * 0.09)));
            glow.setMouseTransparent(true);
            getChildren().add(glow);
        }

        double scale = resolveScreenScale();
        int physicalPx = Math.max(32, (int) Math.round(size * scale));

        ImageView view = new ImageView(getSharpScaledImage(physicalPx));
        view.setFitWidth(size);
        view.setFitHeight(size);
        view.setPreserveRatio(true);
        view.setSmooth(true);
        getChildren().add(view);
    }

    private static double resolveScreenScale() {
        try {
            Screen primary = Screen.getPrimary();
            if (primary != null) {
                return Math.max(1.0, Math.max(primary.getOutputScaleX(), primary.getOutputScaleY()));
            }
        } catch (Exception ignored) {
        }
        return 1.5;
    }

    private static Image getSharpScaledImage(int targetPx) {
        return SCALED_CACHE.computeIfAbsent(targetPx, px -> {
            BufferedImage src = loadMasterLogo();
            if (src == null) {
                URL fallback = ResourceUtils.classPathResource("/img/oxygen_logo.png");
                return fallback != null ? new Image(fallback.toExternalForm(), px, px, true, true) : null;
            }
            BufferedImage scaled = px >= src.getWidth() ? src : resizeProgressive(src, px);
            return SwingFXUtils.toFXImage(scaled, null);
        });
    }

    private static BufferedImage loadMasterLogo() {
        BufferedImage img = masterLogo;
        if (img != null) {
            return img;
        }
        synchronized (OxygenLogo.class) {
            if (masterLogo != null) {
                return masterLogo;
            }
            try {
                URL url = ResourceUtils.classPathResource("/img/oxygen_logo.png");
                if (url == null) {
                    url = ResourceUtils.classPathResource("/img/taskbar_icon.png");
                }
                if (url != null) {
                    masterLogo = ImageIO.read(url);
                }
            } catch (Exception e) {
                log.warn("Failed to load oxygen_logo.png: {}", e.getMessage());
            }
            return masterLogo;
        }
    }

    private static BufferedImage resizeProgressive(BufferedImage src, int target) {
        BufferedImage current = src;
        int w = src.getWidth();
        while (w / 2 >= target) {
            w = w / 2;
            current = scaleOnce(current, w, w);
        }
        if (current.getWidth() != target) {
            current = scaleOnce(current, target, target);
        }
        return current;
    }

    private static BufferedImage scaleOnce(BufferedImage src, int w, int h) {
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.drawImage(src, 0, 0, w, h, null);
        g.dispose();
        return out;
    }
}
