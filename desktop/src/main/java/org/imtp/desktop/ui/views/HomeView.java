package org.imtp.desktop.ui.views;

import javafx.animation.Animation;
import javafx.animation.FadeTransition;
import javafx.animation.Interpolator;
import javafx.animation.ParallelTransition;
import javafx.animation.RotateTransition;
import javafx.animation.ScaleTransition;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextInputControl;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.*;
import javafx.scene.shape.Circle;
import javafx.stage.Stage;
import javafx.util.Duration;
import org.imtp.common.packet.body.UserInfo;
import org.imtp.desktop.Client;
import org.imtp.desktop.store.ChatStore;
import org.imtp.desktop.store.SessionModel;
import org.imtp.desktop.ui.ThemeManager;
import org.imtp.desktop.ui.components.SmartAvatar;
import org.imtp.desktop.ui.components.WindowChromeHelper;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import java.util.function.BiConsumer;

/**
 * Oxygen 三栏主界面框架（极窄图标导航轨 + 侧边列表 + 主工作区 + 无边框顶部窗口控制条 + 主题模态层/全局 Loading）
 */
public class HomeView extends StackPane {

    private enum Panel { CHAT, CONTACTS, GROUPS }

    private final Stage stage;
    private final ChatStore store = ChatStore.getInstance();
    private final Runnable onLogout;

    private final BorderPane shellPane = new BorderPane();
    private final StackPane overlayLayer = new StackPane();
    private RotateTransition loadingSpin;
    private boolean loadingActive = false;

    private final SmartAvatar userAvatar = new SmartAvatar(40, true);
    private final Circle statusDot = new Circle(5.5);
    private final Label unreadBadge = new Label();

    private final Button chatNavBtn = new Button();
    private final Button contactsNavBtn = new Button();
    private final Button groupsNavBtn = new Button();

    private final StackPane workspaceStack = new StackPane();
    private final ChatWorkspaceView chatWorkspace;
    private final ContactsView contactsView;
    private final GroupsView groupsView;

    public HomeView(
            Stage stage,
            BiConsumer<SessionModel, Boolean> onStartCall,
            Runnable onLogout,
            Runnable onCloseApp) {
        this.stage = stage;
        this.onLogout = onLogout;

        getStyleClass().add("ox-window-root");

        this.chatWorkspace = new ChatWorkspaceView(stage, onStartCall);
        this.contactsView = new ContactsView(stage, () -> switchPanel(Panel.CHAT));
        this.groupsView = new GroupsView(stage, () -> switchPanel(Panel.CHAT));

        workspaceStack.getChildren().addAll(chatWorkspace, contactsView, groupsView);

        VBox rail = buildNavRail();
        HBox winControls = WindowChromeHelper.createWindowControls(stage, true, onCloseApp);
        winControls.setPadding(new Insets(10, 10, 0, 0));
        StackPane.setAlignment(winControls, Pos.TOP_RIGHT);
        winControls.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);

        WindowChromeHelper.makeDraggable(stage, rail);

        StackPane rightContainer = new StackPane(workspaceStack, winControls);

        shellPane.setLeft(rail);
        shellPane.setCenter(rightContainer);

        overlayLayer.getStyleClass().add("ox-modal-backdrop");
        overlayLayer.setAlignment(Pos.CENTER);
        overlayLayer.setManaged(false);
        overlayLayer.setVisible(false);

        getChildren().addAll(shellPane, overlayLayer);

        switchPanel(Panel.CHAT);
        bindUserAndConnection();
        installClickOutsideBlur();
    }

    /**
     * 点击输入控件外部的非聚焦区域时，主动将焦点移回主容器，避免输入框一直处于聚焦状态。
     */
    private void installClickOutsideBlur() {
        addEventFilter(MouseEvent.MOUSE_PRESSED, event -> {
            Scene scene = getScene();
            if (scene == null) {
                return;
            }
            Node focusOwner = scene.getFocusOwner();
            if (!(focusOwner instanceof TextInputControl)) {
                return;
            }
            Node target = event.getTarget() instanceof Node n ? n : null;
            if (target != null && (isDescendantOf(target, focusOwner) || isInsideTextInput(target))) {
                return;
            }
            requestFocus();
        });
    }

    private static boolean isDescendantOf(Node node, Node ancestor) {
        Node cur = node;
        while (cur != null) {
            if (cur == ancestor) {
                return true;
            }
            cur = cur.getParent();
        }
        return false;
    }

    private static boolean isInsideTextInput(Node node) {
        Node cur = node;
        while (cur != null) {
            if (cur instanceof TextInputControl) {
                return true;
            }
            cur = cur.getParent();
        }
        return false;
    }

    private VBox buildNavRail() {
        VBox rail = new VBox(14);
        rail.getStyleClass().add("ox-nav-rail");
        rail.setAlignment(Pos.TOP_CENTER);

        StackPane.setAlignment(statusDot, Pos.BOTTOM_RIGHT);
        StackPane avatarWrap = new StackPane(userAvatar, statusDot);
        avatarWrap.setMaxSize(42, 42);

        setupNavBtn(chatNavBtn, Feather.MESSAGE_SQUARE, "消息");
        setupNavBtn(contactsNavBtn, Feather.USERS, "联系人");
        setupNavBtn(groupsNavBtn, Feather.LAYERS, "群组");

        unreadBadge.getStyleClass().add("ox-badge-pill");
        unreadBadge.setManaged(false);
        unreadBadge.setVisible(false);
        StackPane.setAlignment(unreadBadge, Pos.TOP_RIGHT);
        StackPane chatBtnWrap = new StackPane(chatNavBtn, unreadBadge);
        chatBtnWrap.setMaxSize(46, 46);

        chatNavBtn.setOnAction(e -> switchPanel(Panel.CHAT));
        contactsNavBtn.setOnAction(e -> switchPanel(Panel.CONTACTS));
        groupsNavBtn.setOnAction(e -> switchPanel(Panel.GROUPS));

        VBox navGroup = new VBox(10, chatBtnWrap, contactsNavBtn, groupsNavBtn);
        navGroup.setAlignment(Pos.CENTER);

        Region spacer = new Region();
        VBox.setVgrow(spacer, Priority.ALWAYS);

        Button settingsBtn = new Button();
        settingsBtn.getStyleClass().add("ox-nav-btn");
        FontIcon settingsIcon = new FontIcon(Feather.SETTINGS);
        settingsIcon.setIconSize(19);
        settingsBtn.setGraphic(settingsIcon);
        settingsBtn.setTooltip(new Tooltip("系统设置与缓存管理"));
        settingsBtn.setOnAction(e -> SettingsDialog.show(stage));

        Button themeBtn = new Button();
        themeBtn.getStyleClass().add("ox-nav-btn");
        FontIcon themeIcon = new FontIcon(ThemeManager.isDark() ? Feather.SUN : Feather.MOON);
        themeIcon.setIconSize(19);
        themeBtn.setGraphic(themeIcon);
        themeBtn.setTooltip(new Tooltip("切换浅色 / 深空暗黑主题"));
        themeBtn.setOnAction(e -> ThemeManager.toggle());
        ThemeManager.darkModeProperty().addListener((obs, o, dark) ->
                themeIcon.setIconCode(dark ? Feather.SUN : Feather.MOON));

        Button logoutBtn = new Button();
        logoutBtn.getStyleClass().addAll("ox-nav-btn", "ox-nav-btn-danger");
        FontIcon logoutIcon = new FontIcon(Feather.LOG_OUT);
        logoutIcon.setIconSize(19);
        logoutBtn.setGraphic(logoutIcon);
        logoutBtn.setTooltip(new Tooltip("退出登录"));
        logoutBtn.setOnAction(e -> confirmLogout());

        VBox bottomGroup = new VBox(8, settingsBtn, themeBtn, logoutBtn);
        bottomGroup.setAlignment(Pos.CENTER);

        rail.getChildren().addAll(avatarWrap, navGroup, spacer, bottomGroup);
        return rail;
    }

    private void setupNavBtn(Button btn, Feather icon, String tooltip) {
        btn.getStyleClass().add("ox-nav-btn");
        FontIcon fi = new FontIcon(icon);
        fi.setIconSize(20);
        btn.setGraphic(fi);
        btn.setTooltip(new Tooltip(tooltip));
    }

    private void switchPanel(Panel panel) {
        chatWorkspace.setVisible(panel == Panel.CHAT);
        chatWorkspace.setManaged(panel == Panel.CHAT);
        contactsView.setVisible(panel == Panel.CONTACTS);
        contactsView.setManaged(panel == Panel.CONTACTS);
        groupsView.setVisible(panel == Panel.GROUPS);
        groupsView.setManaged(panel == Panel.GROUPS);

        chatNavBtn.getStyleClass().remove("is-active");
        contactsNavBtn.getStyleClass().remove("is-active");
        groupsNavBtn.getStyleClass().remove("is-active");
        if (panel == Panel.CHAT) chatNavBtn.getStyleClass().add("is-active");
        else if (panel == Panel.CONTACTS) contactsNavBtn.getStyleClass().add("is-active");
        else groupsNavBtn.getStyleClass().add("is-active");
    }

    private void bindUserAndConnection() {
        updateUserAvatar(store.getCurrentUser().get());
        store.getCurrentUser().addListener((obs, o, n) -> updateUserAvatar(n));

        updateConnectionDot(store.getConnectionState().get());
        store.getConnectionState().addListener((obs, o, n) -> updateConnectionDot(n));

        store.getTotalUnreadCount().addListener((obs, o, n) -> {
            int val = n.intValue();
            boolean show = val > 0;
            unreadBadge.setManaged(show);
            unreadBadge.setVisible(show);
            if (show) {
                unreadBadge.setText(val > 99 ? "99+" : String.valueOf(val));
            }
        });
    }

    private void updateUserAvatar(UserInfo info) {
        if (info == null) {
            userAvatar.setAvatar(null, "O", "oxygen");
            return;
        }
        String name = info.getNickname() != null && !info.getNickname().isBlank()
                ? info.getNickname() : info.getUsername();
        userAvatar.setAvatar(info.getAvatar(), name, info.getId());
        Tooltip.install(userAvatar, new Tooltip(name != null ? name : "Oxygen 用户"));
    }

    private void updateConnectionDot(Client.ConnectionState state) {
        statusDot.getStyleClass().removeAll(
                "ox-status-dot-online", "ox-status-dot-connecting", "ox-status-dot-offline");
        if (state == Client.ConnectionState.AUTHENTICATED) {
            statusDot.getStyleClass().add("ox-status-dot-online");
        } else if (state == Client.ConnectionState.CONNECTING) {
            statusDot.getStyleClass().add("ox-status-dot-connecting");
        } else {
            statusDot.getStyleClass().add("ox-status-dot-offline");
        }
    }

    private void confirmLogout() {
        if (loadingActive) {
            return;
        }

        StackPane iconBadge = new StackPane();
        iconBadge.getStyleClass().add("ox-modal-icon-danger");
        FontIcon icon = new FontIcon(Feather.LOG_OUT);
        icon.setIconSize(19);
        iconBadge.getChildren().add(icon);

        Label title = new Label("退出登录");
        title.getStyleClass().add("ox-modal-title");

        Label desc = new Label("确定要退出当前账号吗？退出后将断开实时连接并返回登录界面。");
        desc.getStyleClass().add("ox-modal-desc");
        desc.setWrapText(true);

        VBox textCol = new VBox(5, title, desc);
        textCol.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(textCol, Priority.ALWAYS);

        HBox bodyRow = new HBox(14, iconBadge, textCol);
        bodyRow.setAlignment(Pos.TOP_LEFT);

        Button cancelBtn = new Button("取消");
        cancelBtn.getStyleClass().add("ox-modal-cancel-btn");
        cancelBtn.setOnAction(e -> dismissOverlay());

        Button confirmBtn = new Button("确认退出");
        confirmBtn.getStyleClass().add("ox-modal-danger-btn");
        confirmBtn.setOnAction(e -> {
            if (onLogout != null) {
                onLogout.run();
            }
        });

        HBox actionBar = new HBox(10, cancelBtn, confirmBtn);
        actionBar.setAlignment(Pos.CENTER_RIGHT);

        VBox dialogCard = new VBox(20, bodyRow, actionBar);
        dialogCard.getStyleClass().add("ox-modal-card");
        dialogCard.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        dialogCard.setOnMouseClicked(MouseEvent::consume);

        overlayLayer.setOnMouseClicked(e -> {
            if (!loadingActive && e.getTarget() == overlayLayer) {
                dismissOverlay();
            }
        });
        overlayLayer.setOnKeyPressed((KeyEvent e) -> {
            if (!loadingActive && e.getCode() == KeyCode.ESCAPE) {
                e.consume();
                dismissOverlay();
            }
        });

        showOverlayCard(dialogCard);
        cancelBtn.requestFocus();
    }

    /**
     * 展示覆盖整个主窗口的全局加载态（退出登录 / 安全关闭时阻止重复交互）
     */
    public void showGlobalLoading(String titleText, String subtitleText) {
        loadingActive = true;
        stopLoadingSpin();

        StackPane spinnerBadge = new StackPane();
        spinnerBadge.getStyleClass().add("ox-loading-spinner-badge");
        FontIcon spinIcon = new FontIcon(Feather.LOADER);
        spinIcon.setIconSize(20);
        spinIcon.getStyleClass().add("ox-loading-spinner-icon");
        spinnerBadge.getChildren().add(spinIcon);

        loadingSpin = new RotateTransition(Duration.millis(860), spinIcon);
        loadingSpin.setByAngle(360);
        loadingSpin.setCycleCount(Animation.INDEFINITE);
        loadingSpin.setInterpolator(Interpolator.LINEAR);
        loadingSpin.play();

        Label title = new Label(titleText != null ? titleText : "请稍候...");
        title.getStyleClass().add("ox-loading-title");

        VBox card = new VBox(10, spinnerBadge, title);
        card.setAlignment(Pos.CENTER);
        if (subtitleText != null && !subtitleText.isBlank()) {
            Label sub = new Label(subtitleText);
            sub.getStyleClass().add("ox-loading-sub");
            card.getChildren().add(sub);
        }
        card.getStyleClass().add("ox-loading-card");
        card.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);

        overlayLayer.setOnMouseClicked(MouseEvent::consume);
        overlayLayer.setOnKeyPressed(KeyEvent::consume);
        showOverlayCard(card);
    }

    public void hideGlobalLoading() {
        loadingActive = false;
        dismissOverlay();
    }

    private void showOverlayCard(Region card) {
        overlayLayer.getChildren().setAll(card);
        overlayLayer.setManaged(true);
        overlayLayer.setVisible(true);
        overlayLayer.setOpacity(0);
        card.setScaleX(0.95);
        card.setScaleY(0.95);

        FadeTransition fade = new FadeTransition(Duration.millis(150), overlayLayer);
        fade.setFromValue(0);
        fade.setToValue(1);

        ScaleTransition scale = new ScaleTransition(Duration.millis(160), card);
        scale.setFromX(0.95);
        scale.setFromY(0.95);
        scale.setToX(1.0);
        scale.setToY(1.0);
        scale.setInterpolator(Interpolator.EASE_OUT);

        new ParallelTransition(fade, scale).play();
    }

    private void dismissOverlay() {
        stopLoadingSpin();
        overlayLayer.setManaged(false);
        overlayLayer.setVisible(false);
        overlayLayer.getChildren().clear();
    }

    private void stopLoadingSpin() {
        if (loadingSpin != null) {
            loadingSpin.stop();
            loadingSpin = null;
        }
    }
}
