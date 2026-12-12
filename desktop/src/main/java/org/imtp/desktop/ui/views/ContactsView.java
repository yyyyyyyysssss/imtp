package org.imtp.desktop.ui.views;

import javafx.animation.FadeTransition;
import javafx.animation.PauseTransition;
import javafx.beans.binding.Bindings;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import javafx.util.Duration;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.packet.body.UserFriendInfo;
import org.imtp.desktop.store.ChatStore;
import org.imtp.desktop.ui.components.SmartAvatar;
import org.imtp.desktop.ui.components.WindowChromeHelper;
import org.imtp.desktop.util.PinyinIndexUtil;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import java.util.*;

/**
 * Oxygen 双主题通讯录联系人面板：
 * - 左侧：A-Z 拼音首字母分组排序通讯录 + 右侧字母快捷索引条（支持点击与上下滑动快速定位）
 * - 右侧：与主画布融为一体的顶对齐编辑式详情视图（告别孤岛弹窗卡片，突出重点信息）
 */
public class ContactsView extends HBox {

    private record ContactRow(String sectionLetter, int sectionCount, UserFriendInfo friend) {
        boolean isHeader() {
            return friend == null;
        }
    }

    private final Stage stage;
    private final ChatStore store = ChatStore.getInstance();
    private final Runnable onNavigateToChat;

    private final TextField searchField = new TextField();
    private final Label countLabel = new Label("0");
    private final ObservableList<ContactRow> directoryRows = FXCollections.observableArrayList();
    private final ListView<ContactRow> listView = new ListView<>(directoryRows);
    private final Map<String, Integer> letterIndexMap = new HashMap<>();
    private final Map<String, Label> indexRailLabels = new LinkedHashMap<>();
    private final Label alphaToast = new Label();
    private final PauseTransition alphaToastHide = new PauseTransition(Duration.millis(650));

    private final StackPane detailStage = new StackPane();
    private UserFriendInfo selectedFriend;

    public ContactsView(Stage stage, Runnable onNavigateToChat) {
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

        store.getFriends().addListener((ListChangeListener<UserFriendInfo>) c -> rebuildDirectory());
        rebuildDirectory();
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
        searchField.getStyleClass().add("ox-search-field");
        searchField.setPromptText("搜索备注、昵称或账号...");
        HBox.setHgrow(searchField, Priority.ALWAYS);
        HBox searchBox = new HBox(searchIcon, searchField);
        searchBox.getStyleClass().add("ox-search-box");

        searchField.textProperty().addListener((obs, o, n) -> rebuildDirectory());

        VBox header = new VBox(10, titleRow, searchBox);
        header.getStyleClass().add("ox-sidebar-header");
        WindowChromeHelper.makeDraggable(stage, header);

        // 通讯录列表
        listView.getStyleClass().addAll("ox-list-view", "ox-directory-list");
        listView.setFocusTraversable(false);
        listView.setPlaceholder(new Label("暂无联系人"));
        listView.setCellFactory(lv -> new DirectoryCell());

        // 右侧 A-Z 快捷字母索引条
        VBox indexRail = new VBox(0);
        indexRail.getStyleClass().add("ox-alpha-rail");
        indexRail.setAlignment(Pos.CENTER);
        indexRail.setMaxWidth(Region.USE_PREF_SIZE);
        for (String letter : PinyinIndexUtil.ALPHABET_INDEX) {
            Label l = new Label(letter);
            l.getStyleClass().addAll("ox-alpha-item", "is-empty");
            l.setAlignment(Pos.CENTER);
            l.setMinSize(18, 16);
            l.setPrefSize(18, 16);
            indexRailLabels.put(letter, l);
            indexRail.getChildren().add(l);
        }

        // 支持点击或上下按住滑动连续定位
        indexRail.setOnMousePressed(e -> {
            if (e.getButton() == MouseButton.PRIMARY) {
                jumpByRailY(indexRail, e.getY());
            }
        });
        indexRail.setOnMouseDragged(e -> {
            if (e.isPrimaryButtonDown()) {
                jumpByRailY(indexRail, e.getY());
            }
        });

        alphaToast.getStyleClass().add("ox-alpha-toast");
        alphaToast.setMouseTransparent(true);
        alphaToast.setVisible(false);
        alphaToastHide.setOnFinished(e -> {
            FadeTransition ft = new FadeTransition(Duration.millis(150), alphaToast);
            ft.setFromValue(1);
            ft.setToValue(0);
            ft.setOnFinished(ev -> {
                alphaToast.setVisible(false);
                alphaToast.setOpacity(1);
            });
            ft.play();
        });

        StackPane.setAlignment(indexRail, Pos.CENTER_RIGHT);
        StackPane.setMargin(indexRail, new Insets(6, 4, 6, 0));
        StackPane.setAlignment(alphaToast, Pos.CENTER);

        StackPane listContainer = new StackPane(listView, indexRail, alphaToast);
        VBox.setVgrow(listContainer, Priority.ALWAYS);

        sidebar.getChildren().addAll(header, listContainer);
        return sidebar;
    }

    private void jumpByRailY(VBox rail, double y) {
        int count = PinyinIndexUtil.ALPHABET_INDEX.length;
        if (rail.getHeight() <= 0 || count == 0) {
            return;
        }
        // 根据索引条内字母节点实际边界定位，避免 padding 偏移
        double firstY = rail.getChildren().get(0).getBoundsInParent().getMinY();
        double lastY = rail.getChildren().get(count - 1).getBoundsInParent().getMaxY();
        double span = Math.max(1.0, lastY - firstY);
        int idx = (int) Math.floor(((y - firstY) / span) * count);
        idx = Math.max(0, Math.min(count - 1, idx));
        String letter = PinyinIndexUtil.ALPHABET_INDEX[idx];
        Integer targetRow = letterIndexMap.get(letter);
        if (targetRow != null) {
            listView.scrollTo(targetRow);
            showAlphaToast(letter);
        }
    }

    private void showAlphaToast(String letter) {
        alphaToast.setText(letter);
        alphaToast.setOpacity(1);
        alphaToast.setVisible(true);
        alphaToastHide.playFromStart();
    }

    private void rebuildDirectory() {
        String kw = searchField.getText() == null ? "" : searchField.getText().trim().toLowerCase();
        List<UserFriendInfo> matched = new ArrayList<>();
        for (UserFriendInfo f : store.getFriends()) {
            if (f == null) continue;
            if (!kw.isEmpty()) {
                boolean hit = (f.getNote() != null && f.getNote().toLowerCase().contains(kw))
                        || (f.getNickname() != null && f.getNickname().toLowerCase().contains(kw))
                        || (f.getAccount() != null && f.getAccount().toLowerCase().contains(kw));
                if (!hit) continue;
            }
            matched.add(f);
        }

        countLabel.setText(String.valueOf(store.getFriends().size()));
        matched.sort((a, b) -> PinyinIndexUtil.compareDisplayNames(displayName(a), displayName(b)));

        Map<String, List<UserFriendInfo>> grouped = new LinkedHashMap<>();
        for (UserFriendInfo f : matched) {
            String letter = PinyinIndexUtil.initialLetter(displayName(f));
            grouped.computeIfAbsent(letter, k -> new ArrayList<>()).add(f);
        }

        List<ContactRow> newRows = new ArrayList<>();
        letterIndexMap.clear();
        for (String letter : PinyinIndexUtil.ALPHABET_INDEX) {
            List<UserFriendInfo> bucket = grouped.get(letter);
            if (bucket != null && !bucket.isEmpty()) {
                letterIndexMap.put(letter, newRows.size());
                newRows.add(new ContactRow(letter, bucket.size(), null));
                for (UserFriendInfo f : bucket) {
                    newRows.add(new ContactRow(letter, 0, f));
                }
            }
        }

        directoryRows.setAll(newRows);
        for (Map.Entry<String, Label> entry : indexRailLabels.entrySet()) {
            Label l = entry.getValue();
            boolean has = letterIndexMap.containsKey(entry.getKey());
            l.getStyleClass().removeAll("is-available", "is-empty");
            l.getStyleClass().add(has ? "is-available" : "is-empty");
        }
    }

    private void selectFriend(UserFriendInfo friend) {
        this.selectedFriend = friend;
        listView.refresh();
        if (friend != null) {
            showFriendDetail(friend);
        } else {
            showEmptyDetail();
        }
    }

    private void showEmptyDetail() {
        StackPane badge = new StackPane();
        badge.getStyleClass().add("ox-empty-badge");
        FontIcon icon = new FontIcon(Feather.USERS);
        icon.setIconSize(28);
        icon.getStyleClass().add("ox-empty-badge-icon");
        badge.getChildren().add(icon);

        Label title = new Label("通讯录");
        title.getStyleClass().add("ox-empty-title");
        Label tip = new Label("从左侧按字母索引选择联系人，查看资料或发起会话");
        tip.getStyleClass().add("ox-empty-desc");

        VBox box = new VBox(12, badge, title, tip);
        box.setAlignment(Pos.CENTER);
        WindowChromeHelper.makeDraggable(stage, box);
        detailStage.getChildren().setAll(box);
    }

    /**
     * 与右侧主区融为一体的顶对齐编辑式详情页（无孤岛浮动卡片）
     */
    private void showFriendDetail(UserFriendInfo friend) {
        String display = displayName(friend);
        String accountText = nonBlankOrNull(friend.getAccount());
        String regionText = nonBlankOrNull(friend.getRegion());
        String taglineText = nonBlankOrNull(friend.getTagline());

        // 1. 顶部一体化导航栏（与聊天主区顶栏严格对齐）
        Label topTitle = new Label("好友资料");
        topTitle.getStyleClass().add("ox-room-title");
        Label topTag = new Label("通讯录");
        topTag.getStyleClass().add("ox-room-tag");
        HBox topHeader = new HBox(8, topTitle, topTag);
        topHeader.getStyleClass().add("ox-room-header");
        topHeader.setAlignment(Pos.CENTER_LEFT);
        WindowChromeHelper.makeDraggable(stage, topHeader);

        // 2. 顶部 Hero 身份区（重点突出：大头像 + 醒目姓名 + 账号快捷复制 + 地区 + 个性签名 + 主操作）
        SmartAvatar avatar = new SmartAvatar(78, false);
        avatar.setAvatar(friend.getAvatar(), display, friend.getId());

        Label nameLabel = new Label(display);
        nameLabel.getStyleClass().add("ox-detail-hero-name");
        nameLabel.setTextOverrun(OverrunStyle.ELLIPSIS);

        Label friendBadge = new Label("好友");
        friendBadge.getStyleClass().add("ox-detail-accent-pill");

        HBox nameRow = new HBox(10, nameLabel, friendBadge);
        nameRow.setAlignment(Pos.CENTER_LEFT);

        // 账号 + 地区元信息行
        HBox metaRow = new HBox(14);
        metaRow.setAlignment(Pos.CENTER_LEFT);

        HBox accountChip = new HBox(6);
        accountChip.setAlignment(Pos.CENTER_LEFT);
        Label accountLbl = new Label("账号 " + (accountText != null ? accountText : "未设置"));
        accountLbl.getStyleClass().add("ox-detail-meta-text");
        accountChip.getChildren().add(accountLbl);

        if (accountText != null) {
            Button copyInlineBtn = new Button();
            copyInlineBtn.getStyleClass().add("ox-detail-inline-copy");
            FontIcon copyIcon = new FontIcon(Feather.COPY);
            copyIcon.setIconSize(12);
            copyInlineBtn.setGraphic(copyIcon);
            copyInlineBtn.setTooltip(new Tooltip("复制账号"));
            copyInlineBtn.setOnAction(e -> {
                ClipboardContent cc = new ClipboardContent();
                cc.putString(accountText);
                Clipboard.getSystemClipboard().setContent(cc);
                copyIcon.setIconCode(Feather.CHECK);
                PauseTransition pt = new PauseTransition(Duration.millis(1200));
                pt.setOnFinished(ev -> copyIcon.setIconCode(Feather.COPY));
                pt.play();
            });
            accountChip.getChildren().add(copyInlineBtn);
        }
        metaRow.getChildren().add(accountChip);

        if (regionText != null) {
            FontIcon pinIcon = new FontIcon(Feather.MAP_PIN);
            pinIcon.setIconSize(12);
            pinIcon.getStyleClass().add("ox-detail-meta-icon");
            Label regLbl = new Label(regionText);
            regLbl.getStyleClass().add("ox-detail-meta-text");
            HBox regChip = new HBox(5, pinIcon, regLbl);
            regChip.setAlignment(Pos.CENTER_LEFT);
            metaRow.getChildren().add(regChip);
        }

        VBox identityCol = new VBox(6, nameRow, metaRow);
        identityCol.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(identityCol, Priority.ALWAYS);

        if (taglineText != null) {
            Label bioLabel = new Label(taglineText);
            bioLabel.getStyleClass().add("ox-detail-hero-bio");
            bioLabel.setWrapText(true);
            identityCol.getChildren().add(bioLabel);
        }

        Button chatBtn = new Button("发消息");
        chatBtn.getStyleClass().add("ox-primary-btn");
        FontIcon msgIcon = new FontIcon(Feather.MESSAGE_SQUARE);
        msgIcon.setIconSize(15);
        chatBtn.setGraphic(msgIcon);
        chatBtn.setGraphicTextGap(7);
        chatBtn.setMinWidth(116);
        chatBtn.setOnAction(e -> store.openOrCreateSession(friend.getId(), DeliveryMethod.SINGLE)
                .thenRun(() -> javafx.application.Platform.runLater(() -> {
                    if (onNavigateToChat != null) onNavigateToChat.run();
                })));

        HBox heroBand = new HBox(20, avatar, identityCol, chatBtn);
        heroBand.getStyleClass().add("ox-detail-hero-band");
        heroBand.setAlignment(Pos.CENTER_LEFT);

        // 3. 扁平编辑式详细信息区（顶对齐、自然融入画布）
        Label sectionLabel = new Label("基础资料");
        sectionLabel.getStyleClass().add("ox-detail-section-kicker");

        VBox infoList = new VBox();
        infoList.getStyleClass().add("ox-detail-flat-list");
        infoList.getChildren().addAll(
                detailFieldRow(Feather.TAG, "备注名", friend.getNote(), true),
                detailFieldRow(Feather.USER, "昵称", friend.getNickname(), true),
                detailFieldRow(Feather.HASH, "账号 ID", friend.getAccount(), true),
                detailFieldRow(Feather.MAP_PIN, "所在地区", friend.getRegion(), true),
                detailFieldRow(Feather.EDIT_3, "个性签名", friend.getTagline(), false)
        );

        VBox contentColumn = new VBox(22, heroBand, sectionLabel, infoList);
        contentColumn.setAlignment(Pos.TOP_LEFT);
        contentColumn.setPadding(new Insets(28, 40, 36, 40));
        contentColumn.setMaxWidth(760);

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

    private HBox detailFieldRow(Feather iconCode, String key, String value, boolean withDivider) {
        FontIcon fi = new FontIcon(iconCode);
        fi.setIconSize(14);
        fi.getStyleClass().add("ox-profile-row-icon");

        Label k = new Label(key);
        k.getStyleClass().add("ox-detail-field-key");
        k.setMinWidth(84);

        String clean = nonBlankOrNull(value);
        Label v = new Label(clean != null ? clean : "未设置");
        v.getStyleClass().add(clean != null ? "ox-detail-field-val" : "ox-detail-field-muted");
        v.setWrapText(true);
        HBox.setHgrow(v, Priority.ALWAYS);

        HBox row = new HBox(12, fi, k, v);
        row.getStyleClass().add("ox-detail-field-row");
        if (withDivider) {
            row.getStyleClass().add("has-divider");
        }
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    private class DirectoryCell extends ListCell<ContactRow> {
        private final HBox sectionRow = new HBox(8);
        private final Label sectionLetterLabel = new Label();
        private final Region sectionLine = new Region();

        private final HBox card = new HBox(10);
        private final SmartAvatar avatar = new SmartAvatar(38, false);
        private final Label nameLabel = new Label();
        private final Label subLabel = new Label();
        private UserFriendInfo boundFriend;

        DirectoryCell() {
            setContentDisplay(ContentDisplay.GRAPHIC_ONLY);

            sectionLetterLabel.getStyleClass().add("ox-alpha-section-letter");
            sectionLine.getStyleClass().add("ox-alpha-section-line");
            HBox.setHgrow(sectionLine, Priority.ALWAYS);
            sectionRow.getStyleClass().add("ox-alpha-section-row");
            sectionRow.setAlignment(Pos.CENTER_LEFT);
            sectionRow.getChildren().addAll(sectionLetterLabel, sectionLine);
            sectionRow.prefWidthProperty().bind(Bindings.max(160.0, listView.widthProperty().subtract(42)));
            sectionRow.maxWidthProperty().bind(Bindings.max(160.0, listView.widthProperty().subtract(42)));

            card.getStyleClass().add("ox-session-card");
            card.setAlignment(Pos.CENTER_LEFT);
            card.setMinWidth(0);
            card.prefWidthProperty().bind(Bindings.max(160.0, listView.widthProperty().subtract(42)));
            card.maxWidthProperty().bind(Bindings.max(160.0, listView.widthProperty().subtract(42)));

            nameLabel.getStyleClass().add("ox-session-name");
            nameLabel.setMinWidth(0);
            nameLabel.setMaxWidth(Double.MAX_VALUE);
            nameLabel.setTextOverrun(OverrunStyle.ELLIPSIS);

            subLabel.getStyleClass().add("ox-session-preview");
            subLabel.setMinWidth(0);
            subLabel.setMaxWidth(Double.MAX_VALUE);
            subLabel.setTextOverrun(OverrunStyle.ELLIPSIS);

            VBox col = new VBox(3, nameLabel, subLabel);
            col.setAlignment(Pos.CENTER_LEFT);
            col.setMinWidth(0);
            HBox.setHgrow(col, Priority.ALWAYS);
            card.getChildren().addAll(avatar, col);

            card.setOnMouseClicked(e -> {
                if (e.getButton() == MouseButton.PRIMARY && boundFriend != null) {
                    selectFriend(boundFriend);
                }
            });
        }

        @Override
        protected void updateItem(ContactRow item, boolean empty) {
            super.updateItem(item, empty);
            boundFriend = null;
            if (empty || item == null) {
                setGraphic(null);
                return;
            }
            if (item.isHeader()) {
                sectionLetterLabel.setText(item.sectionLetter());
                setGraphic(sectionRow);
                return;
            }
            UserFriendInfo f = item.friend();
            boundFriend = f;
            String display = displayName(f);
            avatar.setAvatar(f.getAvatar(), display, f.getId());
            nameLabel.setText(display);
            String sub = nonBlankOrNull(f.getTagline());
            subLabel.setText(sub != null ? sub : "");
            subLabel.setManaged(sub != null);
            subLabel.setVisible(sub != null);

            card.getStyleClass().remove("is-selected");
            if (selectedFriend != null && Objects.equals(selectedFriend.getId(), f.getId())) {
                card.getStyleClass().add("is-selected");
            }
            setGraphic(card);
        }
    }

    private static String nonBlankOrNull(String s) {
        return s != null && !s.isBlank() ? s.trim() : null;
    }

    private static String displayName(UserFriendInfo f) {
        if (f.getNote() != null && !f.getNote().isBlank()) return f.getNote().trim();
        if (f.getNickname() != null && !f.getNickname().isBlank()) return f.getNickname().trim();
        if (f.getAccount() != null && !f.getAccount().isBlank()) return f.getAccount().trim();
        return "联系人";
    }
}
