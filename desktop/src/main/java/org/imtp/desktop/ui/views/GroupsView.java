package org.imtp.desktop.ui.views;

import javafx.beans.binding.Bindings;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.packet.body.GroupUserInfo;
import org.imtp.common.packet.body.UserGroupInfo;
import org.imtp.desktop.store.ChatStore;
import org.imtp.desktop.ui.components.SmartAvatar;
import org.imtp.desktop.ui.components.WindowChromeHelper;
import org.imtp.desktop.util.PinyinIndexUtil;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Oxygen 双主题群组面板：
 * - 左侧：按首字母排序的群组列表与搜索
 * - 右侧：与主画布融为一体的顶对齐群组详情与全幅成员网格（支持成员实时检索）
 */
public class GroupsView extends HBox {

    private final Stage stage;
    private final ChatStore store = ChatStore.getInstance();
    private final Runnable onNavigateToChat;

    private final TextField searchField = new TextField();
    private final ObservableList<UserGroupInfo> sortedGroups = FXCollections.observableArrayList();
    private final ListView<UserGroupInfo> listView = new ListView<>(sortedGroups);
    private final Label countLabel = new Label("0");
    private final StackPane detailStage = new StackPane();

    private UserGroupInfo selectedGroup;

    public GroupsView(Stage stage, Runnable onNavigateToChat) {
        this.stage = stage;
        this.onNavigateToChat = onNavigateToChat;

        VBox sidebar = buildSidebar();
        sidebar.setMinWidth(250);
        sidebar.setPrefWidth(336);
        sidebar.setMaxWidth(460);

        detailStage.getStyleClass().add("ox-chat-stage");
        detailStage.setMinWidth(460);
        showEmptyDetail();

        SplitPane splitPane = new SplitPane(sidebar, detailStage);
        splitPane.getStyleClass().add("ox-split-pane");
        SplitPane.setResizableWithParent(sidebar, false);
        splitPane.setDividerPositions(0.31);
        HBox.setHgrow(splitPane, Priority.ALWAYS);
        getChildren().add(splitPane);

        store.getGroups().addListener((ListChangeListener<UserGroupInfo>) c -> rebuildList());
        rebuildList();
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
        searchField.getStyleClass().add("ox-search-field");
        searchField.setPromptText("搜索群聊名称或备注...");
        HBox.setHgrow(searchField, Priority.ALWAYS);
        HBox searchBox = new HBox(searchIcon, searchField);
        searchBox.getStyleClass().add("ox-search-box");

        searchField.textProperty().addListener((obs, o, n) -> rebuildList());

        VBox header = new VBox(10, titleRow, searchBox);
        header.getStyleClass().add("ox-sidebar-header");
        WindowChromeHelper.makeDraggable(stage, header);

        listView.getStyleClass().add("ox-list-view");
        listView.setFocusTraversable(false);
        listView.setPlaceholder(new Label("暂无群聊"));
        listView.setCellFactory(lv -> new ListCell<>() {
            private final HBox card = new HBox(10);
            private final SmartAvatar avatar = new SmartAvatar(40, false);
            private final Label nameLabel = new Label();
            private final Label subLabel = new Label();
            private UserGroupInfo boundGroup;

            {
                setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
                card.getStyleClass().add("ox-session-card");
                card.setAlignment(Pos.CENTER_LEFT);
                card.setMinWidth(0);
                card.prefWidthProperty().bind(Bindings.max(180.0, listView.widthProperty().subtract(28)));
                card.maxWidthProperty().bind(Bindings.max(180.0, listView.widthProperty().subtract(28)));

                nameLabel.getStyleClass().add("ox-session-name");
                nameLabel.setMinWidth(0);
                nameLabel.setMaxWidth(Double.MAX_VALUE);
                nameLabel.setTextOverrun(OverrunStyle.ELLIPSIS);

                subLabel.getStyleClass().add("ox-session-preview");
                subLabel.setMinWidth(0);
                subLabel.setMaxWidth(Double.MAX_VALUE);
                subLabel.setTextOverrun(OverrunStyle.ELLIPSIS);

                VBox col = new VBox(4, nameLabel, subLabel);
                col.setAlignment(Pos.CENTER_LEFT);
                col.setMinWidth(0);
                HBox.setHgrow(col, Priority.ALWAYS);
                card.getChildren().addAll(avatar, col);

                card.setOnMouseClicked(e -> {
                    if (e.getButton() == MouseButton.PRIMARY && boundGroup != null) {
                        selectGroup(boundGroup);
                    }
                });
            }

            @Override
            protected void updateItem(UserGroupInfo item, boolean empty) {
                super.updateItem(item, empty);
                boundGroup = null;
                if (empty || item == null) {
                    setGraphic(null);
                    return;
                }
                boundGroup = item;
                String display = groupDisplayName(item);
                avatar.setAvatar(item.getAvatar(), display, item.getId());
                nameLabel.setText(display);
                int cnt = item.getGroupUserInfos() != null ? item.getGroupUserInfos().size() : 0;
                subLabel.setText(cnt + " 位成员");
                card.getStyleClass().remove("is-selected");
                if (selectedGroup != null && Objects.equals(selectedGroup.getId(), item.getId())) {
                    card.getStyleClass().add("is-selected");
                }
                setGraphic(card);
            }
        });
        VBox.setVgrow(listView, Priority.ALWAYS);

        sidebar.getChildren().addAll(header, listView);
        return sidebar;
    }

    private void rebuildList() {
        String kw = searchField.getText() == null ? "" : searchField.getText().trim().toLowerCase();
        List<UserGroupInfo> matched = new ArrayList<>();
        for (UserGroupInfo g : store.getGroups()) {
            if (g == null) continue;
            if (!kw.isEmpty()) {
                boolean hit = (g.getGroupName() != null && g.getGroupName().toLowerCase().contains(kw))
                        || (g.getNote() != null && g.getNote().toLowerCase().contains(kw));
                if (!hit) continue;
            }
            matched.add(g);
        }
        countLabel.setText(String.valueOf(store.getGroups().size()));
        matched.sort((a, b) -> PinyinIndexUtil.compareDisplayNames(groupDisplayName(a), groupDisplayName(b)));
        sortedGroups.setAll(matched);
    }

    private void selectGroup(UserGroupInfo group) {
        this.selectedGroup = group;
        listView.refresh();
        if (group != null) {
            showGroupDetail(group);
        } else {
            showEmptyDetail();
        }
    }

    private void showEmptyDetail() {
        StackPane badge = new StackPane();
        badge.getStyleClass().add("ox-empty-badge");
        FontIcon icon = new FontIcon(Feather.LAYERS);
        icon.setIconSize(28);
        icon.getStyleClass().add("ox-empty-badge-icon");
        badge.getChildren().add(icon);

        Label title = new Label("群组");
        title.getStyleClass().add("ox-empty-title");
        Label tip = new Label("从左侧选择一个群聊，查看群资料、成员列表或进入对话");
        tip.getStyleClass().add("ox-empty-desc");

        VBox box = new VBox(12, badge, title, tip);
        box.setAlignment(Pos.CENTER);
        WindowChromeHelper.makeDraggable(stage, box);
        detailStage.getChildren().setAll(box);
    }

    /**
     * 与右侧主区融为一体的顶对齐群组详情页（顶部身份横带 + 群备注 + 全幅可检索群成员网格）
     */
    private void showGroupDetail(UserGroupInfo group) {
        String display = groupDisplayName(group);
        List<GroupUserInfo> members = group.getGroupUserInfos() != null ? group.getGroupUserInfos() : List.of();
        int count = members.size();

        // 1. 顶部一体化导航栏
        Label topTitle = new Label("群组详情");
        topTitle.getStyleClass().add("ox-room-title");
        Label topTag = new Label(count + " 位成员");
        topTag.getStyleClass().add("ox-room-tag");
        HBox topHeader = new HBox(8, topTitle, topTag);
        topHeader.getStyleClass().add("ox-room-header");
        topHeader.setAlignment(Pos.CENTER_LEFT);
        WindowChromeHelper.makeDraggable(stage, topHeader);

        // 2. 顶部 Hero 身份横带
        SmartAvatar avatar = new SmartAvatar(78, false);
        avatar.setAvatar(group.getAvatar(), display, group.getId());

        Label nameLabel = new Label(display);
        nameLabel.getStyleClass().add("ox-detail-hero-name");
        nameLabel.setTextOverrun(OverrunStyle.ELLIPSIS);

        Label groupBadge = new Label("群聊");
        groupBadge.getStyleClass().add("ox-detail-accent-pill");
        HBox nameRow = new HBox(10, nameLabel, groupBadge);
        nameRow.setAlignment(Pos.CENTER_LEFT);

        Label countSub = new Label("共 " + count + " 位成员");
        countSub.getStyleClass().add("ox-detail-meta-text");

        VBox identityCol = new VBox(6, nameRow, countSub);
        identityCol.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(identityCol, Priority.ALWAYS);

        if (group.getNote() != null && !group.getNote().isBlank()) {
            Label noteLbl = new Label("备注：" + group.getNote().trim());
            noteLbl.getStyleClass().add("ox-detail-hero-bio");
            noteLbl.setWrapText(true);
            identityCol.getChildren().add(noteLbl);
        }

        Button enterBtn = new Button("进入群聊");
        enterBtn.getStyleClass().add("ox-primary-btn");
        FontIcon msgIcon = new FontIcon(Feather.MESSAGE_SQUARE);
        msgIcon.setIconSize(15);
        enterBtn.setGraphic(msgIcon);
        enterBtn.setGraphicTextGap(7);
        enterBtn.setMinWidth(122);
        enterBtn.setOnAction(e -> store.openOrCreateSession(group.getId(), DeliveryMethod.GROUP)
                .thenRun(() -> javafx.application.Platform.runLater(() -> {
                    if (onNavigateToChat != null) onNavigateToChat.run();
                })));

        HBox heroBand = new HBox(20, avatar, identityCol, enterBtn);
        heroBand.getStyleClass().add("ox-detail-hero-band");
        heroBand.setAlignment(Pos.CENTER_LEFT);

        // 3. 群成员区标题 + 实时检索
        Label memberKicker = new Label("群成员");
        memberKicker.getStyleClass().add("ox-detail-section-kicker");
        Label memberPill = new Label(String.valueOf(count));
        memberPill.getStyleClass().add("ox-sidebar-count");

        Region secSpacer = new Region();
        HBox.setHgrow(secSpacer, Priority.ALWAYS);

        HBox memberHeader = new HBox(8, memberKicker, memberPill, secSpacer);
        memberHeader.setAlignment(Pos.CENTER_LEFT);

        FlowPane memberGrid = new FlowPane(10, 10);
        memberGrid.setAlignment(Pos.TOP_LEFT);

        TextField memberSearch = new TextField();
        if (count > 6) {
            FontIcon msIcon = new FontIcon(Feather.SEARCH);
            msIcon.setIconSize(13);
            msIcon.setIconColor(Color.web("#94A3B8"));
            memberSearch.getStyleClass().add("ox-search-field");
            memberSearch.setPromptText("搜索群成员...");
            memberSearch.setPrefWidth(160);
            HBox msBox = new HBox(6, msIcon, memberSearch);
            msBox.getStyleClass().add("ox-detail-member-search");
            msBox.setAlignment(Pos.CENTER_LEFT);
            memberHeader.getChildren().add(msBox);
        }

        Runnable fillMembers = () -> {
            memberGrid.getChildren().clear();
            String kw = memberSearch.getText() == null ? "" : memberSearch.getText().trim().toLowerCase();
            List<GroupUserInfo> sorted = new ArrayList<>(members);
            sorted.sort((a, b) -> PinyinIndexUtil.compareDisplayNames(memberName(a), memberName(b)));
            for (GroupUserInfo m : sorted) {
                String mName = memberName(m);
                if (!kw.isEmpty() && !mName.toLowerCase().contains(kw)
                        && (m.getNickname() == null || !m.getNickname().toLowerCase().contains(kw))) {
                    continue;
                }
                SmartAvatar ma = new SmartAvatar(34, true);
                ma.setAvatar(m.getAvatar(), mName, m.getId());

                Label ml = new Label(mName);
                ml.getStyleClass().add("ox-member-tile-name");
                ml.setMinWidth(0);
                ml.setMaxWidth(Double.MAX_VALUE);
                ml.setTextOverrun(OverrunStyle.ELLIPSIS);
                HBox.setHgrow(ml, Priority.ALWAYS);

                HBox tile = new HBox(10, ma, ml);
                tile.getStyleClass().add("ox-member-tile");
                tile.setAlignment(Pos.CENTER_LEFT);
                memberGrid.getChildren().add(tile);
            }
            if (memberGrid.getChildren().isEmpty()) {
                Label emptyLbl = new Label("未找到匹配的群成员");
                emptyLbl.getStyleClass().add("ox-detail-field-muted");
                memberGrid.getChildren().add(emptyLbl);
            }
        };
        memberSearch.textProperty().addListener((o, a, b) -> fillMembers.run());
        fillMembers.run();

        VBox contentColumn = new VBox(22, heroBand, memberHeader, memberGrid);
        contentColumn.setAlignment(Pos.TOP_LEFT);
        contentColumn.setPadding(new Insets(28, 40, 36, 40));

        ScrollPane bodyScroll = new ScrollPane(contentColumn);
        bodyScroll.getStyleClass().add("ox-preview-scroll");
        bodyScroll.setFitToWidth(true);
        bodyScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        bodyScroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);

        BorderPane detailPane = new BorderPane();
        detailPane.setTop(topHeader);
        detailPane.setCenter(bodyScroll);
        detailStage.getChildren().setAll(detailPane);
    }

    private static String groupDisplayName(UserGroupInfo g) {
        return g.getGroupName() != null && !g.getGroupName().isBlank() ? g.getGroupName().trim() : "群聊";
    }

    private static String memberName(GroupUserInfo m) {
        if (m.getNote() != null && !m.getNote().isBlank()) return m.getNote().trim();
        if (m.getNickname() != null && !m.getNickname().isBlank()) return m.getNickname().trim();
        return "成员";
    }
}
