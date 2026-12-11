package org.imtp.desktop.ui.views;

import javafx.collections.ListChangeListener;
import javafx.collections.transformation.FilteredList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.packet.body.UserFriendInfo;
import org.imtp.desktop.store.ChatStore;
import org.imtp.desktop.ui.components.SmartAvatar;
import org.imtp.desktop.ui.components.WindowChromeHelper;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

/**
 * Oxygen 双主题联系人面板
 */
public class ContactsView extends HBox {

    private final Stage stage;
    private final ChatStore store = ChatStore.getInstance();
    private final Runnable onNavigateToChat;
    private final FilteredList<UserFriendInfo> filtered;
    private final Label countLabel = new Label("0");
    private final StackPane detailStage = new StackPane();

    public ContactsView(Stage stage, Runnable onNavigateToChat) {
        this.stage = stage;
        this.onNavigateToChat = onNavigateToChat;
        this.filtered = new FilteredList<>(store.getFriends(), f -> true);

        VBox sidebar = buildSidebar();
        detailStage.getStyleClass().add("ox-chat-stage");
        HBox.setHgrow(detailStage, Priority.ALWAYS);
        showEmptyDetail();

        getChildren().addAll(sidebar, detailStage);
        store.getFriends().addListener((ListChangeListener<UserFriendInfo>) c ->
                countLabel.setText(String.valueOf(store.getFriends().size())));
    }

    private VBox buildSidebar() {
        VBox sidebar = new VBox();
        sidebar.getStyleClass().add("ox-sidebar");

        Label title = new Label("联系人");
        title.getStyleClass().add("ox-sidebar-title");
        countLabel.getStyleClass().add("ox-sidebar-count");
        Region sp = new Region();
        HBox.setHgrow(sp, Priority.ALWAYS);
        HBox titleRow = new HBox(8, title, sp, countLabel);
        titleRow.setAlignment(Pos.CENTER_LEFT);

        FontIcon searchIcon = new FontIcon(Feather.SEARCH);
        searchIcon.setIconSize(14);
        searchIcon.setIconColor(Color.web("#94A3B8"));
        TextField searchField = new TextField();
        searchField.getStyleClass().add("ox-search-field");
        searchField.setPromptText("搜索联系人...");
        HBox.setHgrow(searchField, Priority.ALWAYS);
        HBox searchBox = new HBox(searchIcon, searchField);
        searchBox.getStyleClass().add("ox-search-box");

        searchField.textProperty().addListener((obs, o, n) -> {
            String kw = n == null ? "" : n.trim().toLowerCase();
            filtered.setPredicate(f -> {
                if (f == null) return false;
                if (kw.isEmpty()) return true;
                return (f.getNote() != null && f.getNote().toLowerCase().contains(kw))
                        || (f.getNickname() != null && f.getNickname().toLowerCase().contains(kw))
                        || (f.getAccount() != null && f.getAccount().toLowerCase().contains(kw));
            });
        });

        VBox header = new VBox(10, titleRow, searchBox);
        header.getStyleClass().add("ox-sidebar-header");
        WindowChromeHelper.makeDraggable(stage, header);
        WindowChromeHelper.makeDraggable(stage, detailStage);

        ListView<UserFriendInfo> listView = new ListView<>(filtered);
        listView.getStyleClass().add("ox-list-view");
        listView.setFocusTraversable(false);
        listView.setPlaceholder(new Label("暂无联系人"));
        listView.setCellFactory(lv -> new ListCell<>() {
            private final HBox card = new HBox(10);
            private final SmartAvatar avatar = new SmartAvatar(40, false);
            private final Label nameLabel = new Label();
            private final Label subLabel = new Label();
            {
                setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
                card.getStyleClass().add("ox-session-card");
                card.setAlignment(Pos.CENTER_LEFT);
                nameLabel.getStyleClass().add("ox-session-name");
                subLabel.getStyleClass().add("ox-session-preview");
                VBox col = new VBox(2, nameLabel, subLabel);
                col.setAlignment(Pos.CENTER_LEFT);
                card.getChildren().addAll(avatar, col);
            }
            @Override
            protected void updateItem(UserFriendInfo item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setGraphic(null);
                    return;
                }
                String display = displayName(item);
                avatar.setAvatar(item.getAvatar(), display, item.getId());
                nameLabel.setText(display);
                String sub = item.getTagline() != null ? item.getTagline() : "";
                subLabel.setText(sub);
                subLabel.setManaged(!sub.isEmpty());
                subLabel.setVisible(!sub.isEmpty());
                card.getStyleClass().remove("is-selected");
                if (isSelected()) card.getStyleClass().add("is-selected");
                setGraphic(card);
            }
        });
        listView.getSelectionModel().selectedItemProperty().addListener((obs, o, n) -> {
            if (n != null) showFriendDetail(n);
            else showEmptyDetail();
        });
        VBox.setVgrow(listView, Priority.ALWAYS);

        sidebar.getChildren().addAll(header, listView);
        return sidebar;
    }

    private void showEmptyDetail() {
        VBox box = new VBox(10);
        box.setAlignment(Pos.CENTER);
        FontIcon icon = new FontIcon(Feather.USERS);
        icon.setIconSize(32);
        icon.setIconColor(Color.web("#94A3B8"));
        Label tip = new Label("选择左侧联系人查看资料");
        tip.setStyle("-fx-text-fill: -ox-text-muted; -fx-font-size: 13px;");
        box.getChildren().addAll(icon, tip);
        detailStage.getChildren().setAll(box);
    }

    private void showFriendDetail(UserFriendInfo friend) {
        VBox card = new VBox(20);
        card.getStyleClass().add("ox-profile-card");
        card.setAlignment(Pos.TOP_LEFT);

        String display = displayName(friend);
        SmartAvatar avatar = new SmartAvatar(68, false);
        avatar.setAvatar(friend.getAvatar(), display, friend.getId());

        Label name = new Label(display);
        name.setStyle("-fx-font-size: 20px; -fx-font-weight: 700; -fx-text-fill: -ox-text-primary;");
        Label account = new Label("账号：" + (friend.getAccount() != null ? friend.getAccount() : "-"));
        account.setStyle("-fx-font-size: 12.5px; -fx-text-fill: -ox-text-muted;");
        VBox head = new VBox(4, name, account);
        head.setAlignment(Pos.CENTER_LEFT);

        HBox top = new HBox(16, avatar, head);
        top.setAlignment(Pos.CENTER_LEFT);

        VBox fields = new VBox(10,
                fieldRow("昵称", friend.getNickname()),
                fieldRow("备注", friend.getNote()),
                fieldRow("地区", friend.getRegion()),
                fieldRow("签名", friend.getTagline())
        );

        Button chatBtn = new Button("发消息");
        chatBtn.getStyleClass().add("ox-primary-btn");
        chatBtn.setMaxWidth(Double.MAX_VALUE);
        FontIcon msgIcon = new FontIcon(Feather.MESSAGE_SQUARE);
        msgIcon.setIconSize(15);
        msgIcon.setIconColor(Color.WHITE);
        chatBtn.setGraphic(msgIcon);
        chatBtn.setGraphicTextGap(8);
        chatBtn.setOnAction(e -> store.openOrCreateSession(friend.getId(), DeliveryMethod.SINGLE)
                .thenRun(() -> javafx.application.Platform.runLater(() -> {
                    if (onNavigateToChat != null) onNavigateToChat.run();
                })));

        card.getChildren().addAll(top, new Separator(), fields, chatBtn);
        StackPane wrap = new StackPane(card);
        wrap.setPadding(new Insets(36));
        detailStage.getChildren().setAll(wrap);
    }

    private HBox fieldRow(String label, String value) {
        Label k = new Label(label);
        k.setMinWidth(60);
        k.setStyle("-fx-font-size: 13px; -fx-text-fill: -ox-text-muted;");
        Label v = new Label(value != null && !value.isBlank() ? value : "-");
        v.setStyle("-fx-font-size: 13.5px; -fx-text-fill: -ox-text-primary;");
        v.setWrapText(true);
        return new HBox(12, k, v);
    }

    private static String displayName(UserFriendInfo f) {
        if (f.getNote() != null && !f.getNote().isBlank()) return f.getNote();
        if (f.getNickname() != null && !f.getNickname().isBlank()) return f.getNickname();
        return "联系人";
    }
}
