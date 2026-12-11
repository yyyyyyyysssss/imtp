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
import org.imtp.common.packet.body.GroupUserInfo;
import org.imtp.common.packet.body.UserGroupInfo;
import org.imtp.desktop.store.ChatStore;
import org.imtp.desktop.ui.components.SmartAvatar;
import org.imtp.desktop.ui.components.WindowChromeHelper;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import java.util.List;

/**
 * Oxygen 双主题群组面板
 */
public class GroupsView extends HBox {

    private final Stage stage;
    private final ChatStore store = ChatStore.getInstance();
    private final Runnable onNavigateToChat;
    private final FilteredList<UserGroupInfo> filtered;
    private final Label countLabel = new Label("0");
    private final StackPane detailStage = new StackPane();

    public GroupsView(Stage stage, Runnable onNavigateToChat) {
        this.stage = stage;
        this.onNavigateToChat = onNavigateToChat;
        this.filtered = new FilteredList<>(store.getGroups(), g -> true);

        VBox sidebar = buildSidebar();
        detailStage.getStyleClass().add("ox-chat-stage");
        HBox.setHgrow(detailStage, Priority.ALWAYS);
        showEmptyDetail();

        getChildren().addAll(sidebar, detailStage);
        store.getGroups().addListener((ListChangeListener<UserGroupInfo>) c ->
                countLabel.setText(String.valueOf(store.getGroups().size())));
    }

    private VBox buildSidebar() {
        VBox sidebar = new VBox();
        sidebar.getStyleClass().add("ox-sidebar");

        Label title = new Label("群组");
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
        searchField.setPromptText("搜索群聊...");
        HBox.setHgrow(searchField, Priority.ALWAYS);
        HBox searchBox = new HBox(searchIcon, searchField);
        searchBox.getStyleClass().add("ox-search-box");

        searchField.textProperty().addListener((obs, o, n) -> {
            String kw = n == null ? "" : n.trim().toLowerCase();
            filtered.setPredicate(g -> {
                if (g == null) return false;
                if (kw.isEmpty()) return true;
                return (g.getGroupName() != null && g.getGroupName().toLowerCase().contains(kw))
                        || (g.getNote() != null && g.getNote().toLowerCase().contains(kw));
            });
        });

        VBox header = new VBox(10, titleRow, searchBox);
        header.getStyleClass().add("ox-sidebar-header");
        WindowChromeHelper.makeDraggable(stage, header);
        WindowChromeHelper.makeDraggable(stage, detailStage);

        ListView<UserGroupInfo> listView = new ListView<>(filtered);
        listView.getStyleClass().add("ox-list-view");
        listView.setFocusTraversable(false);
        listView.setPlaceholder(new Label("暂无群聊"));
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
            protected void updateItem(UserGroupInfo item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setGraphic(null);
                    return;
                }
                String display = item.getGroupName() != null ? item.getGroupName() : "群聊";
                avatar.setAvatar(item.getAvatar(), display, item.getId());
                nameLabel.setText(display);
                int cnt = item.getGroupUserInfos() != null ? item.getGroupUserInfos().size() : 0;
                subLabel.setText(cnt + " 位成员");
                card.getStyleClass().remove("is-selected");
                if (isSelected()) card.getStyleClass().add("is-selected");
                setGraphic(card);
            }
        });
        listView.getSelectionModel().selectedItemProperty().addListener((obs, o, n) -> {
            if (n != null) showGroupDetail(n);
            else showEmptyDetail();
        });
        VBox.setVgrow(listView, Priority.ALWAYS);

        sidebar.getChildren().addAll(header, listView);
        return sidebar;
    }

    private void showEmptyDetail() {
        VBox box = new VBox(10);
        box.setAlignment(Pos.CENTER);
        FontIcon icon = new FontIcon(Feather.LAYERS);
        icon.setIconSize(32);
        icon.setIconColor(Color.web("#94A3B8"));
        Label tip = new Label("选择左侧群聊查看成员或进入对话");
        tip.setStyle("-fx-text-fill: -ox-text-muted; -fx-font-size: 13px;");
        box.getChildren().addAll(icon, tip);
        detailStage.getChildren().setAll(box);
    }

    private void showGroupDetail(UserGroupInfo group) {
        VBox card = new VBox(20);
        card.getStyleClass().add("ox-profile-card");
        card.setAlignment(Pos.TOP_LEFT);

        String display = group.getGroupName() != null ? group.getGroupName() : "群聊";
        SmartAvatar avatar = new SmartAvatar(68, false);
        avatar.setAvatar(group.getAvatar(), display, group.getId());

        List<GroupUserInfo> members = group.getGroupUserInfos();
        int count = members != null ? members.size() : 0;
        Label name = new Label(display);
        name.setStyle("-fx-font-size: 20px; -fx-font-weight: 700; -fx-text-fill: -ox-text-primary;");
        Label sub = new Label("群成员：" + count + " 人");
        sub.setStyle("-fx-font-size: 12.5px; -fx-text-fill: -ox-text-muted;");
        VBox head = new VBox(4, name, sub);
        head.setAlignment(Pos.CENTER_LEFT);
        HBox top = new HBox(16, avatar, head);
        top.setAlignment(Pos.CENTER_LEFT);

        FlowPane memberPane = new FlowPane(8, 8);
        if (members != null) {
            int limit = Math.min(14, members.size());
            for (int i = 0; i < limit; i++) {
                GroupUserInfo m = members.get(i);
                String mName = m.getNote() != null && !m.getNote().isBlank() ? m.getNote() : m.getNickname();
                SmartAvatar ma = new SmartAvatar(24, true);
                ma.setAvatar(m.getAvatar(), mName, m.getId());
                Label ml = new Label(mName != null ? mName : "成员");
                ml.setStyle("-fx-font-size: 12px; -fx-text-fill: -ox-text-primary;");
                HBox chip = new HBox(ma, ml);
                chip.getStyleClass().add("ox-member-chip");
                memberPane.getChildren().add(chip);
            }
        }

        Button enterBtn = new Button("进入群聊");
        enterBtn.getStyleClass().add("ox-primary-btn");
        enterBtn.setMaxWidth(Double.MAX_VALUE);
        FontIcon msgIcon = new FontIcon(Feather.MESSAGE_SQUARE);
        msgIcon.setIconSize(15);
        msgIcon.setIconColor(Color.WHITE);
        enterBtn.setGraphic(msgIcon);
        enterBtn.setGraphicTextGap(8);
        enterBtn.setOnAction(e -> store.openOrCreateSession(group.getId(), DeliveryMethod.GROUP)
                .thenRun(() -> javafx.application.Platform.runLater(() -> {
                    if (onNavigateToChat != null) onNavigateToChat.run();
                })));

        card.getChildren().addAll(top, new Separator(), memberPane, enterBtn);
        StackPane wrap = new StackPane(card);
        wrap.setPadding(new Insets(36));
        detailStage.getChildren().setAll(wrap);
    }
}
