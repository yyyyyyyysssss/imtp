package org.imtp.desktop.ui.views;

import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.packet.AuthenticationRequest;
import org.imtp.common.packet.AuthenticationResponse;
import org.imtp.common.packet.body.TokenInfo;
import org.imtp.common.packet.body.UserInfo;
import org.imtp.desktop.Client;
import org.imtp.desktop.context.ClientContextHolder;
import org.imtp.desktop.context.UserContextHolder;
import org.imtp.desktop.handler.AuthenticationHandler;
import org.imtp.desktop.handler.ClientCmdHandlerHandler;
import org.imtp.desktop.model.Observer;
import org.imtp.desktop.service.ApiService;
import org.imtp.desktop.ui.ThemeManager;
import org.imtp.desktop.ui.components.WindowChromeHelper;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import java.util.function.BiConsumer;

/**
 * Oxygen 双主题登录页
 */
@Slf4j
public class LoginView extends BorderPane {

    private final Stage stage;
    private final BiConsumer<UserInfo, ClientCmdHandlerHandler> onLoginSuccess;

    private final TextField usernameField = new TextField();
    private final PasswordField passwordField = new PasswordField();
    private final Label errorLabel = new Label();
    private final Button loginBtn = new Button("登录");
    private final ProgressIndicator loadingSpinner = new ProgressIndicator();

    private Client activeClient;
    private AuthenticationHandler authHandler;

    public LoginView(Stage stage, BiConsumer<UserInfo, ClientCmdHandlerHandler> onLoginSuccess) {
        this.stage = stage;
        this.onLoginSuccess = onLoginSuccess;

        getStyleClass().add("ox-login-root");
        buildTopBar();
        buildCenterCard();
    }

    private void buildTopBar() {
        Button themeBtn = new Button();
        themeBtn.getStyleClass().add("ox-win-btn");
        FontIcon themeIcon = new FontIcon(ThemeManager.isDark() ? Feather.SUN : Feather.MOON);
        themeBtn.setGraphic(themeIcon);
        themeBtn.setTooltip(new Tooltip("切换主题"));
        themeBtn.setOnAction(e -> {
            ThemeManager.toggle();
            themeIcon.setIconCode(ThemeManager.isDark() ? Feather.SUN : Feather.MOON);
        });

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox controls = WindowChromeHelper.createWindowControls(stage, false, () -> {
            cleanupClient();
            stage.close();
        });

        HBox topBar = new HBox(6, themeBtn, spacer, controls);
        topBar.setAlignment(Pos.CENTER_LEFT);
        topBar.setPadding(new Insets(10, 10, 0, 10));
        WindowChromeHelper.makeDraggable(stage, topBar);
        setTop(topBar);
    }

    private void buildCenterCard() {
        StackPane logoBadge = new StackPane();
        logoBadge.setMinSize(54, 54);
        logoBadge.setMaxSize(54, 54);
        logoBadge.setStyle("-fx-background-color: linear-gradient(to bottom right, -ox-bubble-self-start, -ox-bubble-self-end); " +
                "-fx-background-radius: 16px;");
        FontIcon logoIcon = new FontIcon(Feather.MESSAGE_CIRCLE);
        logoIcon.setIconSize(26);
        logoIcon.setIconColor(Color.WHITE);
        logoBadge.getChildren().add(logoIcon);

        Label brand = new Label("Oxygen IM");
        brand.getStyleClass().add("ox-login-brand");
        Label subtitle = new Label("轻快、现代的跨平台即时通讯桌面端");
        subtitle.getStyleClass().add("ox-login-sub");

        VBox headerBox = new VBox(6, logoBadge, brand, subtitle);
        headerBox.setAlignment(Pos.CENTER);

        usernameField.getStyleClass().add("ox-input");
        usernameField.setPromptText("请输入账号");
        usernameField.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER) doLogin();
        });

        passwordField.getStyleClass().add("ox-input");
        passwordField.setPromptText("请输入密码");
        passwordField.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER) doLogin();
        });

        errorLabel.getStyleClass().add("ox-error-label");
        errorLabel.setWrapText(true);
        errorLabel.setManaged(false);
        errorLabel.setVisible(false);

        loadingSpinner.setMaxSize(18, 18);
        loadingSpinner.setPrefSize(18, 18);

        loginBtn.getStyleClass().add("ox-primary-btn");
        loginBtn.setMaxWidth(Double.MAX_VALUE);
        loginBtn.setOnAction(e -> doLogin());

        VBox form = new VBox(12, usernameField, passwordField, errorLabel, loginBtn);
        form.setAlignment(Pos.CENTER);

        VBox card = new VBox(22, headerBox, form);
        card.getStyleClass().add("ox-login-card");
        card.setMaxWidth(340);
        card.setAlignment(Pos.CENTER);

        StackPane center = new StackPane(card);
        center.setPadding(new Insets(16, 24, 28, 24));
        setCenter(center);
    }

    private void doLogin() {
        String u = usernameField.getText() == null ? "" : usernameField.getText().trim();
        String p = passwordField.getText() == null ? "" : passwordField.getText();
        if (u.isEmpty()) {
            showError("请输入账号");
            usernameField.requestFocus();
            return;
        }
        if (p.isEmpty()) {
            showError("请输入密码");
            passwordField.requestFocus();
            return;
        }
        clearError();
        setLoading(true);

        ApiService.login(u, p).whenComplete((result, err) -> {
            if (err != null || result == null || !result.isSucceed() || result.getData() == null) {
                log.warn("HTTP login failed: {}", err != null ? err.getMessage() : "invalid credentials");
                Platform.runLater(() -> {
                    setLoading(false);
                    showError("登录失败，请检查账号密码或后端服务连接");
                });
                return;
            }
            TokenInfo tokenInfo = result.getData();
            connectNettyAndAuth(tokenInfo);
        });
    }

    private void connectNettyAndAuth(TokenInfo tokenInfo) {
        cleanupClient();
        authHandler = new AuthenticationHandler();
        Observer authObserver = new Observer() {
            @Override
            public void update(Object object) {
                if (!(object instanceof AuthenticationResponse resp)) {
                    return;
                }
                authHandler.removeObserver(this.getClass());
                Platform.runLater(() -> {
                    if (resp.isAuthenticated()) {
                        UserInfo userInfo = resp.getUserInfo();
                        UserContextHolder.createUserContext(userInfo);
                        setLoading(false);
                        onLoginSuccess.accept(userInfo, authHandler.getClientCmdHandlerHandler());
                    } else {
                        setLoading(false);
                        showError("TCP 通道鉴权失败，请重试");
                        cleanupClient();
                    }
                });
            }
        };
        authHandler.registerObserver(authObserver);

        activeClient = new Client(authHandler, tokenInfo);
        activeClient.addListener(() -> {
            if (ClientContextHolder.clientContext() != null && ClientContextHolder.clientContext().channel() != null) {
                ClientContextHolder.clientContext().channel()
                        .writeAndFlush(new AuthenticationRequest(tokenInfo.getAccessToken()));
            }
        });
        Thread.ofVirtual().name("imtp-netty-boot").start(activeClient);
    }

    private void setLoading(boolean loading) {
        loginBtn.setDisable(loading);
        usernameField.setDisable(loading);
        passwordField.setDisable(loading);
        loginBtn.setGraphic(loading ? loadingSpinner : null);
        loginBtn.setText(loading ? "正在连接..." : "登录");
    }

    private void showError(String msg) {
        errorLabel.setText(msg);
        errorLabel.setManaged(true);
        errorLabel.setVisible(true);
    }

    private void clearError() {
        errorLabel.setManaged(false);
        errorLabel.setVisible(false);
    }

    private void cleanupClient() {
        if (activeClient != null) {
            activeClient.shutdown();
            activeClient = null;
        }
        ClientContextHolder.remove();
    }
}
