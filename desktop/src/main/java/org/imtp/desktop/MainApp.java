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
import org.imtp.desktop.service.ApiService;
import org.imtp.desktop.store.ChatStore;
import org.imtp.desktop.ui.ThemeManager;
import org.imtp.desktop.ui.components.WindowChromeHelper;
import org.imtp.desktop.ui.views.HomeView;
import org.imtp.desktop.ui.views.LoginView;
import org.imtp.desktop.util.ResourceUtils;
import org.imtp.desktop.webrtc.CallCoordinator;

import java.net.URL;

/**
 * Oxygen IMTP JavaFX 21 现代桌面客户端入口
 */
@Slf4j
public class MainApp extends Application {

    private static final double LOGIN_W = 420;
    private static final double LOGIN_H = 470;
    private static final double HOME_W = 1120;
    private static final double HOME_H = 740;
    private static final double HOME_MIN_W = 920;
    private static final double HOME_MIN_H = 640;

    private Stage primaryStage;
    private CallCoordinator callCoordinator;

    public static void main(String[] args) {
        launch(args);
    }

    @Override
    public void start(Stage stage) {
        this.primaryStage = stage;
        ThemeManager.init();

        stage.initStyle(StageStyle.TRANSPARENT);
        stage.setTitle("Oxygen IM");
        URL iconUrl = ResourceUtils.classPathResource("/img/taskbar_icon.png");
        if (iconUrl != null) {
            stage.getIcons().add(new Image(iconUrl.toExternalForm()));
        }

        showLoginScene();
        stage.show();
    }

    private void showLoginScene() {
        if (callCoordinator != null) {
            callCoordinator.shutdown();
            callCoordinator = null;
        }
        primaryStage.setResizable(false);
        LoginView loginView = new LoginView(primaryStage, this::enterHome);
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
        store.bindToSession(userInfo, cmdHandler);

        HomeView homeView = new HomeView(
                primaryStage,
                callCoordinator::startOutgoingCall,
                this::handleLogout,
                this::shutdownAndExit
        );

        primaryStage.setResizable(true);
        Scene scene = new Scene(homeView, HOME_W, HOME_H);
        ThemeManager.attach(scene);
        WindowChromeHelper.enableResize(primaryStage, scene, HOME_MIN_W, HOME_MIN_H);

        primaryStage.setScene(scene);
        primaryStage.setWidth(HOME_W);
        primaryStage.setHeight(HOME_H);
        primaryStage.centerOnScreen();
    }

    private void handleLogout() {
        ApiService.logout();
        if (callCoordinator != null) {
            callCoordinator.shutdown();
            callCoordinator = null;
        }
        ChatStore.getInstance().reset();
        ClientContext ctx = ClientContextHolder.clientContext();
        if (ctx != null && ctx.client() != null) {
            ctx.client().shutdown();
        }
        ClientContextHolder.remove();
        showLoginScene();
    }

    private void shutdownAndExit() {
        if (callCoordinator != null) {
            callCoordinator.shutdown();
        }
        ClientContext ctx = ClientContextHolder.clientContext();
        if (ctx != null && ctx.client() != null) {
            ctx.client().shutdown();
        }
        Platform.exit();
        System.exit(0);
    }

    @Override
    public void stop() {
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
