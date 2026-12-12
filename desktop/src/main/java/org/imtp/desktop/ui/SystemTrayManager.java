package org.imtp.desktop.ui;

import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.robot.Robot;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import lombok.extern.slf4j.Slf4j;
import org.imtp.desktop.util.ResourceUtils;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.net.URL;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Windows / 桌面端系统托盘管理器：
 * - 点击主窗口右上角关闭时隐藏至右下角托盘图标，保持在线接收消息与来电
 * - 左键单击托盘图标立即恢复主窗口
 * - 右键采用 Oxygen 双主题 JavaFX 悬浮菜单（彻底避免 JDK 21 Windows 下 AWT PopupMenu 中文乱码，并与浅/暗主题统一）
 * - 窗口隐藏或最小化期间收到新消息时，右下角托盘图标以 450ms 节拍闪烁提醒，恢复窗口即停止
 */
@Slf4j
public final class SystemTrayManager {

    private static final String DEFAULT_TOOLTIP = "Oxygen IM";

    private static TrayIcon trayIcon;
    private static Image normalIconImage;
    private static Image blankIconImage;
    private static volatile boolean installed = false;

    private static Stage hiddenUtilityOwner;
    private static Stage trayMenuStage;
    private static Runnable restoreCallback;
    private static Runnable exitCallback;

    private static final ScheduledExecutorService FLASH_EXECUTOR = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "oxygen-tray-flash");
        t.setDaemon(true);
        return t;
    });
    private static ScheduledFuture<?> flashTask;
    private static final AtomicBoolean flashPhaseBlank = new AtomicBoolean(false);

    private SystemTrayManager() {
    }

    public static synchronized boolean install(Runnable onRestore, Runnable onExit) {
        restoreCallback = onRestore;
        exitCallback = onExit;
        if (installed) {
            return true;
        }
        if (!SystemTray.isSupported()) {
            log.warn("SystemTray is not supported on this platform");
            return false;
        }
        try {
            normalIconImage = loadTrayImage();
            blankIconImage = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);

            // 不使用易出现中文乱码的 AWT PopupMenu，统一交由 JavaFX 主题浮窗菜单呈现
            TrayIcon icon = new TrayIcon(normalIconImage, DEFAULT_TOOLTIP, null);
            icon.setImageAutoSize(true);
            icon.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    if (e.getButton() == MouseEvent.BUTTON1 && e.getClickCount() >= 1) {
                        stopFlashing();
                        Platform.runLater(() -> {
                            hideTrayMenu();
                            if (restoreCallback != null) {
                                restoreCallback.run();
                            }
                        });
                    }
                }

                @Override
                public void mouseReleased(MouseEvent e) {
                    if (e.getButton() == MouseEvent.BUTTON3 || e.isPopupTrigger()) {
                        Platform.runLater(SystemTrayManager::showTrayMenuAtCursor);
                    }
                }
            });

            SystemTray.getSystemTray().add(icon);
            trayIcon = icon;
            installed = true;
            return true;
        } catch (Exception e) {
            log.warn("Failed to install system tray icon: {}", e.getMessage());
            return false;
        }
    }

    public static boolean isInstalled() {
        return installed;
    }

    /**
     * 收到新消息且主窗口隐藏/最小化时启动托盘图标闪烁提醒
     */
    public static synchronized void startFlashing(String tooltipHint) {
        if (!installed || trayIcon == null) {
            return;
        }
        if (tooltipHint != null && !tooltipHint.isBlank()) {
            try {
                trayIcon.setToolTip(tooltipHint);
            } catch (Exception ignored) {
            }
        }
        if (flashTask != null && !flashTask.isDone()) {
            return;
        }
        flashPhaseBlank.set(false);
        flashTask = FLASH_EXECUTOR.scheduleAtFixedRate(() -> {
            TrayIcon icon = trayIcon;
            if (!installed || icon == null) {
                return;
            }
            boolean showBlank = flashPhaseBlank.compareAndSet(false, true);
            if (!showBlank) {
                flashPhaseBlank.set(false);
            }
            try {
                icon.setImage(showBlank ? blankIconImage : normalIconImage);
            } catch (Exception ignored) {
            }
        }, 0, 450, TimeUnit.MILLISECONDS);
    }

    /**
     * 恢复窗口或已查看消息后立即停止闪烁并复原正常图标
     */
    public static synchronized void stopFlashing() {
        if (flashTask != null) {
            flashTask.cancel(false);
            flashTask = null;
        }
        flashPhaseBlank.set(false);
        if (installed && trayIcon != null && normalIconImage != null) {
            try {
                trayIcon.setImage(normalIconImage);
                trayIcon.setToolTip(DEFAULT_TOOLTIP);
            } catch (Exception ignored) {
            }
        }
    }

    public static synchronized void uninstall() {
        stopFlashing();
        Platform.runLater(() -> {
            hideTrayMenu();
            if (trayMenuStage != null) {
                trayMenuStage.close();
                trayMenuStage = null;
            }
            if (hiddenUtilityOwner != null) {
                hiddenUtilityOwner.close();
                hiddenUtilityOwner = null;
            }
        });
        if (!installed || trayIcon == null) {
            return;
        }
        try {
            SystemTray.getSystemTray().remove(trayIcon);
        } catch (Exception ignored) {
        } finally {
            trayIcon = null;
            installed = false;
        }
    }

    private static void showTrayMenuAtCursor() {
        ensureTrayMenuStage();

        double mx;
        double my;
        try {
            Robot robot = new Robot();
            mx = robot.getMouseX();
            my = robot.getMouseY();
        } catch (Exception e) {
            Rectangle2D vb = Screen.getPrimary().getVisualBounds();
            mx = vb.getMaxX() - 120;
            my = vb.getMaxY() - 20;
        }

        double menuW = 192;
        double menuH = 114;

        Rectangle2D screenBounds = Screen.getScreensForRectangle(mx - 1, my - 1, 2, 2)
                .stream()
                .findFirst()
                .orElse(Screen.getPrimary())
                .getVisualBounds();

        double targetX = Math.max(screenBounds.getMinX() + 6,
                Math.min(mx - menuW / 2.0, screenBounds.getMaxX() - menuW - 6));
        double targetY = my - menuH + 6;
        if (targetY < screenBounds.getMinY() + 6) {
            targetY = my + 6;
        }
        if (targetY + menuH > screenBounds.getMaxY() + 4) {
            targetY = screenBounds.getMaxY() - menuH + 4;
        }

        trayMenuStage.setX(targetX);
        trayMenuStage.setY(targetY);
        if (!trayMenuStage.isShowing()) {
            trayMenuStage.show();
        }
        trayMenuStage.toFront();
        trayMenuStage.requestFocus();
    }

    private static void hideTrayMenu() {
        if (trayMenuStage != null && trayMenuStage.isShowing()) {
            trayMenuStage.hide();
        }
    }

    private static void ensureTrayMenuStage() {
        if (trayMenuStage != null) {
            return;
        }
        // 使用隐藏 UTILITY Owner，确保托盘菜单在任务栏不出现多余窗口图标
        hiddenUtilityOwner = new Stage(StageStyle.UTILITY);
        hiddenUtilityOwner.setOpacity(0);
        hiddenUtilityOwner.setWidth(1);
        hiddenUtilityOwner.setHeight(1);
        hiddenUtilityOwner.setX(-10000);
        hiddenUtilityOwner.setY(-10000);
        hiddenUtilityOwner.show();

        trayMenuStage = new Stage(StageStyle.TRANSPARENT);
        trayMenuStage.initOwner(hiddenUtilityOwner);
        trayMenuStage.setAlwaysOnTop(true);

        Button openBtn = createTrayMenuItem(Feather.MAXIMIZE_2, "打开 Oxygen IM", false);
        openBtn.setOnAction(e -> {
            hideTrayMenu();
            stopFlashing();
            if (restoreCallback != null) {
                restoreCallback.run();
            }
        });

        Region sep = new Region();
        sep.getStyleClass().add("ox-tray-menu-sep");

        Button exitBtn = createTrayMenuItem(Feather.POWER, "退出程序", true);
        exitBtn.setOnAction(e -> {
            hideTrayMenu();
            stopFlashing();
            if (exitCallback != null) {
                exitCallback.run();
            }
        });

        VBox menuCard = new VBox(3, openBtn, sep, exitBtn);
        menuCard.getStyleClass().add("ox-tray-menu-card");

        StackPane root = new StackPane(menuCard);
        root.getStyleClass().add("ox-transparent-stage-root");
        root.setPadding(new Insets(12));

        Scene scene = new Scene(root, 192, 114);
        scene.setFill(javafx.scene.paint.Color.TRANSPARENT);
        ThemeManager.attach(scene);
        scene.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                hideTrayMenu();
            }
        });

        trayMenuStage.setScene(scene);
        trayMenuStage.focusedProperty().addListener((obs, was, focused) -> {
            if (!focused) {
                hideTrayMenu();
            }
        });
    }

    private static Button createTrayMenuItem(Feather iconCode, String text, boolean danger) {
        FontIcon icon = new FontIcon(iconCode);
        icon.setIconSize(14);
        Button btn = new Button(text, icon);
        btn.setAlignment(Pos.CENTER_LEFT);
        btn.setGraphicTextGap(10);
        btn.setMaxWidth(Double.MAX_VALUE);
        btn.getStyleClass().add("ox-tray-menu-item");
        if (danger) {
            btn.getStyleClass().add("is-danger");
        }
        return btn;
    }

    private static Image loadTrayImage() {
        try {
            URL url = ResourceUtils.classPathResource("/img/taskbar_icon.png");
            if (url != null) {
                BufferedImage img = ImageIO.read(url);
                if (img != null) {
                    return img;
                }
            }
        } catch (Exception e) {
            log.debug("Load tray icon resource failed: {}", e.getMessage());
        }
        BufferedImage fallback = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = fallback.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(30, 74, 233));
        g.fillRoundRect(2, 2, 28, 28, 10, 10);
        g.setColor(Color.WHITE);
        g.setFont(new Font("SansSerif", Font.BOLD, 18));
        g.drawString("O", 9, 23);
        g.dispose();
        return fallback;
    }
}
