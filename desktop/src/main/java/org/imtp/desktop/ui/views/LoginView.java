package org.imtp.desktop.ui.views;

import javafx.animation.Animation;
import javafx.animation.Interpolator;
import javafx.animation.RotateTransition;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.*;
import javafx.stage.Stage;
import javafx.util.Duration;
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
import org.imtp.desktop.service.AtlasAuthProvider;
import org.imtp.desktop.storage.AppSettings;
import org.imtp.desktop.storage.AppSettingsStore;
import org.imtp.desktop.ui.ThemeManager;
import org.imtp.desktop.ui.components.OxygenLogo;
import org.imtp.desktop.ui.components.WindowChromeHelper;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import java.util.function.BiConsumer;

/**
 * Oxygen 双主题极简竖版呼吸感登录页（方案 B）：
 * - 单一通透画布，告别“框套框”，顶部柔光烘托「极速纸翼 O 徽章」
 * - 支持记住账号、密码明文切换、平滑加载态与完整浅/暗双主题
 * - 内置 {@link AtlasAuthProvider} 统一登录扩展口子与 {@link #loginWithToken(TokenInfo)} 复用链路
 */
@Slf4j
public class LoginView extends StackPane {

    public static final double SHADOW_PAD = 14;

    private final Stage stage;
    private final BiConsumer<UserInfo, ClientCmdHandlerHandler> onLoginSuccess;
    private final Runnable onCloseApp;
    private AtlasAuthProvider atlasAuthProvider;

    private final TextField usernameField = new TextField();
    private final PasswordField passwordField = new PasswordField();
    private final TextField plainPasswordField = new TextField();
    private final CheckBox rememberCheck = new CheckBox("记住账号");
    private final Label feedbackLabel = new Label();
    private final Button loginBtn = new Button("登录");
    private final Button atlasBtn = new Button();

    private final FontIcon spinIcon = new FontIcon(Feather.LOADER);
    private final RotateTransition spinAnim = new RotateTransition(Duration.millis(880), spinIcon);

    private Client activeClient;
    private AuthenticationHandler authHandler;
    private boolean passwordVisible = false;

    public LoginView(Stage stage, BiConsumer<UserInfo, ClientCmdHandlerHandler> onLoginSuccess, Runnable onCloseApp) {
        this(stage, onLoginSuccess, onCloseApp, AtlasAuthProvider.placeholder());
    }

    public LoginView(
            Stage stage,
            BiConsumer<UserInfo, ClientCmdHandlerHandler> onLoginSuccess,
            Runnable onCloseApp,
            AtlasAuthProvider atlasAuthProvider) {
        this.stage = stage;
        this.onLoginSuccess = onLoginSuccess;
        this.onCloseApp = onCloseApp;
        this.atlasAuthProvider = atlasAuthProvider != null ? atlasAuthProvider : AtlasAuthProvider.placeholder();

        getStyleClass().add("ox-transparent-stage-root");
        setPadding(new Insets(SHADOW_PAD));

        spinIcon.setIconSize(15);
        spinIcon.getStyleClass().add("ox-login-spin-icon");
        spinAnim.setByAngle(360);
        spinAnim.setCycleCount(Animation.INDEFINITE);
        spinAnim.setInterpolator(Interpolator.LINEAR);

        BorderPane surface = new BorderPane();
        surface.getStyleClass().add("ox-login-surface");

        // 顶部柔和氛围光晕层（不拦截交互）
        Region ambientGlow = new Region();
        ambientGlow.getStyleClass().add("ox-login-ambient-glow");
        ambientGlow.setMouseTransparent(true);
        ambientGlow.setMaxHeight(210);
        StackPane.setAlignment(ambientGlow, Pos.TOP_CENTER);

        surface.setTop(buildTopBar());
        surface.setCenter(buildBody());
        surface.setBottom(buildFooter());
        WindowChromeHelper.makeDraggable(stage, surface);

        StackPane cardClipWrap = new StackPane(ambientGlow, surface);
        cardClipWrap.getStyleClass().add("ox-login-shell");
        getChildren().add(cardClipWrap);

        restoreRememberedAccount();
    }

    public void setAtlasAuthProvider(AtlasAuthProvider provider) {
        this.atlasAuthProvider = provider != null ? provider : AtlasAuthProvider.placeholder();
        atlasBtn.setText(this.atlasAuthProvider.displayName());
    }

    /**
     * 供外部统一登录（如 Atlas SSO / 深度链接回调）直接注入 TokenInfo 完成建连登录
     */
    public void loginWithToken(TokenInfo tokenInfo) {
        if (tokenInfo == null || tokenInfo.getAccessToken() == null || tokenInfo.getAccessToken().isBlank()) {
            showFeedback("统一登录凭证无效，请重试", true);
            return;
        }
        Platform.runLater(() -> {
            clearFeedback();
            setLoading(true, "正在验证身份...");
            connectNettyAndAuth(tokenInfo);
        });
    }

    private HBox buildTopBar() {
        Button themeBtn = new Button();
        themeBtn.getStyleClass().add("ox-win-btn");
        FontIcon themeIcon = new FontIcon(ThemeManager.isDark() ? Feather.SUN : Feather.MOON);
        themeIcon.setIconSize(15);
        themeBtn.setGraphic(themeIcon);
        themeBtn.setTooltip(new Tooltip("切换浅色 / 深空暗黑主题"));
        themeBtn.setOnAction(e -> {
            ThemeManager.toggle();
            themeIcon.setIconCode(ThemeManager.isDark() ? Feather.SUN : Feather.MOON);
        });

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox controls = WindowChromeHelper.createWindowControls(stage, false, () -> {
            cleanupClient();
            if (onCloseApp != null) {
                onCloseApp.run();
            } else {
                stage.close();
            }
        });

        HBox topBar = new HBox(6, themeBtn, spacer, controls);
        topBar.setAlignment(Pos.CENTER_LEFT);
        topBar.setPadding(new Insets(12, 12, 0, 12));
        WindowChromeHelper.makeDraggable(stage, topBar);
        return topBar;
    }

    private VBox buildBody() {
        // 品牌标识区
        OxygenLogo logo = new OxygenLogo(66, true);
        Label brand = new Label("Oxygen");
        brand.getStyleClass().add("ox-login-brand");
        Label subtitle = new Label("轻盈纯粹的实时沟通");
        subtitle.getStyleClass().add("ox-login-sub");

        VBox brandBox = new VBox(6, logo, brand, subtitle);
        brandBox.setAlignment(Pos.CENTER);
        VBox.setMargin(brand, new Insets(8, 0, 0, 0));

        // 账号输入框
        FontIcon userIcon = new FontIcon(Feather.USER);
        userIcon.setIconSize(15);
        userIcon.getStyleClass().add("ox-login-field-icon");
        usernameField.getStyleClass().add("ox-login-field-input");
        usernameField.setPromptText("请输入账号");
        HBox.setHgrow(usernameField, Priority.ALWAYS);
        HBox userWrap = new HBox(10, userIcon, usernameField);
        userWrap.getStyleClass().add("ox-login-field");
        userWrap.setAlignment(Pos.CENTER_LEFT);
        bindFocusClass(usernameField, userWrap);
        usernameField.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER) {
                if (getPasswordText().isEmpty()) {
                    activePasswordControl().requestFocus();
                } else {
                    doPasswordLogin();
                }
            }
        });

        // 密码输入框（支持明文/密文平滑切换）
        FontIcon lockIcon = new FontIcon(Feather.LOCK);
        lockIcon.setIconSize(15);
        lockIcon.getStyleClass().add("ox-login-field-icon");

        passwordField.getStyleClass().add("ox-login-field-input");
        passwordField.setPromptText("请输入密码");
        plainPasswordField.getStyleClass().add("ox-login-field-input");
        plainPasswordField.setPromptText("请输入密码");
        plainPasswordField.setManaged(false);
        plainPasswordField.setVisible(false);
        plainPasswordField.textProperty().bindBidirectional(passwordField.textProperty());

        StackPane pwdInputStack = new StackPane(passwordField, plainPasswordField);
        HBox.setHgrow(pwdInputStack, Priority.ALWAYS);

        FontIcon eyeIcon = new FontIcon(Feather.EYE);
        eyeIcon.setIconSize(14);
        Button eyeBtn = new Button();
        eyeBtn.getStyleClass().add("ox-login-eye-btn");
        eyeBtn.setFocusTraversable(false);
        eyeBtn.setGraphic(eyeIcon);
        eyeBtn.setTooltip(new Tooltip("显示 / 隐藏密码"));
        eyeBtn.setOnAction(e -> {
            passwordVisible = !passwordVisible;
            passwordField.setManaged(!passwordVisible);
            passwordField.setVisible(!passwordVisible);
            plainPasswordField.setManaged(passwordVisible);
            plainPasswordField.setVisible(passwordVisible);
            eyeIcon.setIconCode(passwordVisible ? Feather.EYE_OFF : Feather.EYE);
            TextInputControl active = activePasswordControl();
            active.requestFocus();
            active.positionCaret(active.getLength());
        });

        HBox pwdWrap = new HBox(10, lockIcon, pwdInputStack, eyeBtn);
        pwdWrap.getStyleClass().add("ox-login-field");
        pwdWrap.setAlignment(Pos.CENTER_LEFT);
        bindFocusClass(passwordField, pwdWrap);
        bindFocusClass(plainPasswordField, pwdWrap);
        passwordField.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER) doPasswordLogin();
        });
        plainPasswordField.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER) doPasswordLogin();
        });

        // 记住账号
        rememberCheck.getStyleClass().add("ox-login-check");
        HBox optionRow = new HBox(rememberCheck);
        optionRow.setAlignment(Pos.CENTER_LEFT);
        optionRow.setPadding(new Insets(0, 2, 0, 2));

        // 反馈提示
        feedbackLabel.getStyleClass().add("ox-error-label");
        feedbackLabel.setWrapText(true);
        feedbackLabel.setMaxWidth(Double.MAX_VALUE);
        feedbackLabel.setManaged(false);
        feedbackLabel.setVisible(false);

        // 主登录按钮
        loginBtn.getStyleClass().addAll("ox-primary-btn", "ox-login-submit-btn");
        loginBtn.setMaxWidth(Double.MAX_VALUE);
        loginBtn.setGraphicTextGap(8);
        loginBtn.setOnAction(e -> doPasswordLogin());

        // Atlas 统一登录分割线与预留入口
        Region leftLine = new Region();
        leftLine.getStyleClass().add("ox-login-divider-line");
        HBox.setHgrow(leftLine, Priority.ALWAYS);
        Label orLabel = new Label("或使用统一身份");
        orLabel.getStyleClass().add("ox-login-divider-text");
        Region rightLine = new Region();
        rightLine.getStyleClass().add("ox-login-divider-line");
        HBox.setHgrow(rightLine, Priority.ALWAYS);
        HBox dividerRow = new HBox(10, leftLine, orLabel, rightLine);
        dividerRow.setAlignment(Pos.CENTER);
        VBox.setMargin(dividerRow, new Insets(4, 0, 0, 0));

        FontIcon atlasIcon = new FontIcon(Feather.SHIELD);
        atlasIcon.setIconSize(15);
        atlasBtn.setText(atlasAuthProvider.displayName());
        atlasBtn.setGraphic(atlasIcon);
        atlasBtn.setGraphicTextGap(8);
        atlasBtn.getStyleClass().add("ox-atlas-btn");
        atlasBtn.setMaxWidth(Double.MAX_VALUE);
        atlasBtn.setOnAction(e -> doAtlasLogin());

        VBox formBox = new VBox(12, userWrap, pwdWrap, optionRow, feedbackLabel, loginBtn, dividerRow, atlasBtn);
        formBox.setAlignment(Pos.CENTER);

        VBox body = new VBox(24, brandBox, formBox);
        body.setAlignment(Pos.CENTER);
        body.setPadding(new Insets(12, 34, 8, 34));
        return body;
    }

    private HBox buildFooter() {
        Label foot = new Label("Oxygen Desktop · 安全实时通信");
        foot.getStyleClass().add("ox-login-footer");
        HBox bar = new HBox(foot);
        bar.setAlignment(Pos.CENTER);
        bar.setPadding(new Insets(6, 0, 16, 0));
        return bar;
    }

    private void restoreRememberedAccount() {
        AppSettings settings = AppSettingsStore.get();
        boolean remember = settings.isRememberUsername();
        rememberCheck.setSelected(remember);
        if (remember) {
            String savedUser = settings.getLastUsername();
            if (savedUser != null && !savedUser.isBlank()) {
                usernameField.setText(savedUser);
                Platform.runLater(() -> passwordField.requestFocus());
                return;
            }
        }
        Platform.runLater(() -> usernameField.requestFocus());
    }

    private void persistAccountPreference(String username) {
        boolean remember = rememberCheck.isSelected();
        AppSettingsStore.update(s -> {
            s.setRememberUsername(remember);
            s.setLastUsername(remember && username != null ? username : "");
        });
    }

    private void doPasswordLogin() {
        String u = usernameField.getText() == null ? "" : usernameField.getText().trim();
        String p = getPasswordText();
        if (u.isEmpty()) {
            showFeedback("请输入账号", true);
            usernameField.requestFocus();
            return;
        }
        if (p.isEmpty()) {
            showFeedback("请输入密码", true);
            activePasswordControl().requestFocus();
            return;
        }
        clearFeedback();
        setLoading(true, "正在登录...");

        ApiService.login(u, p).whenComplete((result, err) -> {
            if (err != null || result == null || !result.isSucceed() || result.getData() == null) {
                log.warn("HTTP login failed: {}", err != null ? err.getMessage() : "invalid credentials");
                Platform.runLater(() -> {
                    setLoading(false, null);
                    showFeedback("登录失败，请检查账号密码或后端服务连接", true);
                });
                return;
            }
            persistAccountPreference(u);
            TokenInfo tokenInfo = result.getData();
            Platform.runLater(() -> setLoading(true, "正在建立安全连接..."));
            connectNettyAndAuth(tokenInfo);
        });
    }

    private void doAtlasLogin() {
        clearFeedback();
        if (!atlasAuthProvider.isConfigured()) {
            showFeedback("Atlas 统一登录入口已预留，配置认证参数后即可一键登录", false);
            return;
        }
        setLoading(true, "正在拉起 Atlas 认证...");
        atlasAuthProvider.authenticate(stage).whenComplete((tokenInfo, err) -> Platform.runLater(() -> {
            if (err != null || tokenInfo == null || tokenInfo.getAccessToken() == null) {
                setLoading(false, null);
                String msg = err != null && err.getCause() != null ? err.getCause().getMessage()
                        : (err != null ? err.getMessage() : "Atlas 统一登录失败");
                showFeedback(msg != null && !msg.isBlank() ? msg : "Atlas 统一登录失败，请重试", true);
                return;
            }
            setLoading(true, "正在建立安全连接...");
            connectNettyAndAuth(tokenInfo);
        }));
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
                        setLoading(false, null);
                        onLoginSuccess.accept(userInfo, authHandler.getClientCmdHandlerHandler());
                    } else {
                        setLoading(false, null);
                        showFeedback("TCP 通道鉴权失败，请重试", true);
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

    private void setLoading(boolean loading, String text) {
        loginBtn.setDisable(loading);
        atlasBtn.setDisable(loading);
        usernameField.setDisable(loading);
        passwordField.setDisable(loading);
        plainPasswordField.setDisable(loading);
        rememberCheck.setDisable(loading);
        if (loading) {
            loginBtn.setGraphic(spinIcon);
            loginBtn.setText(text != null ? text : "正在连接...");
            if (spinAnim.getStatus() != Animation.Status.RUNNING) {
                spinAnim.play();
            }
        } else {
            spinAnim.stop();
            spinIcon.setRotate(0);
            loginBtn.setGraphic(null);
            loginBtn.setText("登录");
        }
    }

    private void showFeedback(String msg, boolean isError) {
        feedbackLabel.setText(msg);
        feedbackLabel.getStyleClass().removeAll("ox-error-label", "ox-info-label");
        feedbackLabel.getStyleClass().add(isError ? "ox-error-label" : "ox-info-label");
        feedbackLabel.setManaged(true);
        feedbackLabel.setVisible(true);
    }

    private void clearFeedback() {
        feedbackLabel.setManaged(false);
        feedbackLabel.setVisible(false);
    }

    private TextInputControl activePasswordControl() {
        return passwordVisible ? plainPasswordField : passwordField;
    }

    private String getPasswordText() {
        return passwordField.getText() == null ? "" : passwordField.getText();
    }

    private static void bindFocusClass(TextInputControl input, HBox container) {
        input.focusedProperty().addListener((obs, was, focused) -> {
            container.getStyleClass().remove("is-focused");
            if (focused) {
                container.getStyleClass().add("is-focused");
            }
        });
    }

    private void cleanupClient() {
        if (activeClient != null) {
            activeClient.shutdown();
            activeClient = null;
        }
        ClientContextHolder.remove();
    }
}
