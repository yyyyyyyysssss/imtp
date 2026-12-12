package org.imtp.desktop;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.image.Image;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.packet.body.UserInfo;
import org.imtp.desktop.context.ClientContext;
import org.imtp.desktop.context.ClientContextHolder;
import org.imtp.desktop.handler.ClientCmdHandlerHandler;
import org.imtp.desktop.media.MediaCache;
import org.imtp.desktop.service.ApiService;
import org.imtp.desktop.storage.AppSettings;
import org.imtp.desktop.storage.AppSettingsStore;
import org.imtp.desktop.storage.LocalDatabase;
import org.imtp.desktop.store.ChatStore;
import org.imtp.desktop.ui.SystemTrayManager;
import org.imtp.desktop.ui.ThemeManager;
import org.imtp.desktop.ui.components.WindowChromeHelper;
import org.imtp.desktop.ui.views.HomeView;
import org.imtp.desktop.ui.views.LoginView;
import org.imtp.desktop.util.ResourceUtils;
import org.imtp.desktop.webrtc.CallCoordinator;

import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Oxygen IMTP JavaFX 21 现代桌面客户端入口
 */
@Slf4j
public class MainApp extends Application {

    private static final double LOGIN_W = 396; // 368px 卡片 + 两侧各 14px 透明阴影区
    private static final double LOGIN_H = 556; // 528px 卡片 + 上下各 14px 透明阴影区
    private static final double HOME_W = 1160;
    private static final double HOME_H = 740;
    private static final double HOME_MIN_W = 940;
    private static final double HOME_MIN_H = 640;

    private Stage primaryStage;
    private CallCoordinator callCoordinator;
    private HomeView currentHomeView;
    private final AtomicBoolean transitionInProgress = new AtomicBoolean(false);

    public static void main(String[] args) {
        launch(args);
    }

    @Override
    public void start(Stage stage) {
        this.primaryStage = stage;
        Platform.setImplicitExit(false);
        AppSettingsStore.get(); // 提前加载 settings.json
        ThemeManager.init();
        MediaCache.pruneDiskCacheAsync(); // 后台按缓存上限执行 LRU 清理

        stage.initStyle(StageStyle.TRANSPARENT);
        stage.setTitle("Oxygen IM");
        URL iconUrl = ResourceUtils.classPathResource("/img/taskbar_icon.png");
        if (iconUrl != null) {
            stage.getIcons().add(new Image(iconUrl.toExternalForm()));
        }

        SystemTrayManager.install(this::restoreFromTray, this::shutdownAndExit);
        stage.focusedProperty().addListener((obs, o, focused) -> {
            if (focused && stage.isShowing() && !stage.isIconified()) {
                SystemTrayManager.stopFlashing();
            }
        });
        stage.iconifiedProperty().addListener((obs, o, iconified) -> {
            if (!iconified && stage.isShowing()) {
                SystemTrayManager.stopFlashing();
            }
        });

        showLoginScene();
        stage.show();
    }

    private void showLoginScene() {
        currentHomeView = null;
        if (callCoordinator != null) {
            callCoordinator.shutdown();
            callCoordinator = null;
        }
        primaryStage.setResizable(false);
        LoginView loginView = new LoginView(primaryStage, this::enterHome, this::shutdownAndExit);
        Scene scene = new Scene(loginView, LOGIN_W, LOGIN_H);
        scene.setFill(Color.TRANSPARENT);
        ThemeManager.attach(scene);
        primaryStage.setScene(scene);
        primaryStage.setWidth(LOGIN_W);
        primaryStage.setHeight(LOGIN_H);
        primaryStage.centerOnScreen();
    }

    private void enterHome(UserInfo userInfo, ClientCmdHandlerHandler cmdHandler) {
        ChatStore store = ChatStore.getInstance();
        callCoordinator = new CallCoordinator(primaryStage);
        store.setSignalingHandler(callCoordinator::handleSignaling);
        store.setOnIncomingMessage((session, msg) -> {
            if (!AppSettingsStore.get().isTrayFlashOnMessage()) {
                return;
            }
            boolean inactive = primaryStage == null
                    || !primaryStage.isShowing()
                    || primaryStage.isIconified()
                    || !primaryStage.isFocused();
            if (inactive) {
                String sender = session != null && session.getName() != null && !session.getName().isBlank()
                        ? session.getName() : "好友";
                SystemTrayManager.startFlashing("Oxygen IM · " + sender + " 发来新消息");
            }
        });
        store.bindToSession(userInfo, cmdHandler);

        HomeView homeView = new HomeView(
                primaryStage,
                callCoordinator::startOutgoingCall,
                this::handleLogout,
                this::onMainWindowCloseRequested
        );
        this.currentHomeView = homeView;
        transitionInProgress.set(false);

        AppSettings settings = AppSettingsStore.get();
        double initW = Math.max(HOME_MIN_W, settings.getWindowWidth() > 0 ? settings.getWindowWidth() : HOME_W);
        double initH = Math.max(HOME_MIN_H, settings.getWindowHeight() > 0 ? settings.getWindowHeight() : HOME_H);

        primaryStage.setResizable(true);
        Scene scene = new Scene(homeView, initW, initH);
        ThemeManager.attach(scene);
        WindowChromeHelper.enableResize(primaryStage, scene, HOME_MIN_W, HOME_MIN_H);

        primaryStage.setScene(scene);
        primaryStage.setWidth(initW);
        primaryStage.setHeight(initH);
        primaryStage.centerOnScreen();
    }

    private void onMainWindowCloseRequested() {
        persistMainWindowSize();
        if (AppSettingsStore.get().isCloseToTray()) {
            hideToTray();
        } else {
            shutdownAndExit();
        }
    }

    private void persistMainWindowSize() {
        if (primaryStage != null && currentHomeView != null && !Boolean.TRUE.equals(primaryStage.getProperties().get("ox_maximized"))) {
            double w = primaryStage.getWidth();
            double h = primaryStage.getHeight();
            if (w >= HOME_MIN_W && h >= HOME_MIN_H) {
                AppSettingsStore.update(s -> {
                    s.setWindowWidth(w);
                    s.setWindowHeight(h);
                });
            }
        }
    }

    private void handleLogout() {
        if (!transitionInProgress.compareAndSet(false, true)) {
            return;
        }
        SystemTrayManager.stopFlashing();
        ChatStore.getInstance().setOnIncomingMessage(null);
        if (currentHomeView != null) {
            currentHomeView.showGlobalLoading("正在退出登录...", "正在同步状态并断开连接");
        }
        if (callCoordinator != null) {
            callCoordinator.shutdown();
            callCoordinator = null;
        }
        ClientContext ctx = ClientContextHolder.clientContext();
        long startMs = System.currentTimeMillis();

        Thread worker = new Thread(() -> {
            try {
                ApiService.logout();
            } catch (Exception e) {
                log.warn("Logout request failed: {}", e.getMessage());
            }
            try {
                if (ctx != null && ctx.client() != null) {
                    ctx.client().shutdown();
                }
            } catch (Exception e) {
                log.warn("Client shutdown during logout failed: {}", e.getMessage());
            }
            ensureMinLoadingDuration(startMs, 240);
            Platform.runLater(() -> {
                ChatStore.getInstance().reset();
                ClientContextHolder.remove();
                transitionInProgress.set(false);
                showLoginScene();
            });
        }, "oxygen-logout-worker");
        worker.setDaemon(true);
        worker.start();
    }

    private void hideToTray() {
        if (primaryStage == null) {
            return;
        }
        if (SystemTrayManager.isInstalled()) {
            primaryStage.hide();
        } else {
            primaryStage.setIconified(true);
        }
    }

    private void restoreFromTray() {
        SystemTrayManager.stopFlashing();
        if (primaryStage == null) {
            return;
        }
        if (!primaryStage.isShowing()) {
            primaryStage.show();
        }
        if (primaryStage.isIconified()) {
            primaryStage.setIconified(false);
        }
        primaryStage.toFront();
        primaryStage.requestFocus();
    }

    private void shutdownAndExit() {
        if (!transitionInProgress.compareAndSet(false, true)) {
            return;
        }
        boolean showingHome = primaryStage != null && primaryStage.isShowing() && currentHomeView != null;
        if (showingHome) {
            currentHomeView.showGlobalLoading("正在退出程序...", "正在断开连接并释放资源");
        }
        if (callCoordinator != null) {
            callCoordinator.shutdown();
            callCoordinator = null;
        }
        SystemTrayManager.uninstall();
        ClientContext ctx = ClientContextHolder.clientContext();
        long startMs = System.currentTimeMillis();

        Thread worker = new Thread(() -> {
            try {
                persistMainWindowSize();
                LocalDatabase.getInstance().close().join();
            } catch (Exception ignored) {
            }
            try {
                if (ctx != null && ctx.client() != null) {
                    ctx.client().shutdown();
                }
            } catch (Exception e) {
                log.warn("Client shutdown during exit failed: {}", e.getMessage());
            }
            if (showingHome) {
                ensureMinLoadingDuration(startMs, 200);
            }
            Platform.runLater(() -> {
                Platform.exit();
                System.exit(0);
            });
        }, "oxygen-exit-worker");
        worker.setDaemon(true);
        worker.start();
    }

    private static void ensureMinLoadingDuration(long startMs, long minDurationMs) {
        long remain = minDurationMs - (System.currentTimeMillis() - startMs);
        if (remain > 0) {
            try {
                Thread.sleep(remain);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void stop() {
        SystemTrayManager.uninstall();
        try {
            LocalDatabase.getInstance().close().join();
        } catch (Exception ignored) {
        }
        if (callCoordinator != null) {
            callCoordinator.shutdown();
        }
        ClientContext ctx = ClientContextHolder.clientContext();
        if (ctx != null && ctx.client() != null) {
            ctx.client().shutdown();
        }
        System.exit(0);
    }
}
