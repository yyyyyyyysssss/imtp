package org.imtp.desktop.ui.views;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.*;
import javafx.scene.shape.Circle;
import javafx.stage.Stage;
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
 * Oxygen 三栏主界面框架（极窄图标导航轨 + 侧边列表 + 主工作区 + 无边框顶部窗口控制条）
 */
public class HomeView extends BorderPane {

    private enum Panel { CHAT, CONTACTS, GROUPS }

    private final Stage stage;
    private final ChatStore store = ChatStore.getInstance();
    private final Runnable onLogout;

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

        setLeft(rail);
        setCenter(rightContainer);

        switchPanel(Panel.CHAT);
        bindUserAndConnection();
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

        Button themeBtn = new Button();
        themeBtn.getStyleClass().add("ox-nav-btn");
        FontIcon themeIcon = new FontIcon(ThemeManager.isDark() ? Feather.SUN : Feather.MOON);
        themeIcon.setIconSize(19);
        themeBtn.setGraphic(themeIcon);
        themeBtn.setTooltip(new Tooltip("切换浅色 / 深空暗黑主题"));
        themeBtn.setOnAction(e -> {
            ThemeManager.toggle();
            themeIcon.setIconCode(ThemeManager.isDark() ? Feather.SUN : Feather.MOON);
        });

        Button logoutBtn = new Button();
        logoutBtn.getStyleClass().addAll("ox-nav-btn", "ox-nav-btn-danger");
        FontIcon logoutIcon = new FontIcon(Feather.LOG_OUT);
        logoutIcon.setIconSize(19);
        logoutBtn.setGraphic(logoutIcon);
        logoutBtn.setTooltip(new Tooltip("退出登录"));
        logoutBtn.setOnAction(e -> confirmLogout());

        VBox bottomGroup = new VBox(8, themeBtn, logoutBtn);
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
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, "确定要退出当前账号吗？", ButtonType.OK, ButtonType.CANCEL);
        alert.initOwner(stage);
        alert.setHeaderText("退出登录");
        alert.showAndWait().ifPresent(btn -> {
            if (btn == ButtonType.OK && onLogout != null) {
                onLogout.run();
            }
        });
    }
}
