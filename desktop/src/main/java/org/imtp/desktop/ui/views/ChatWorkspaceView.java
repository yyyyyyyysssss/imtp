package org.imtp.desktop.ui.views;

import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.value.ChangeListener;
import javafx.collections.ListChangeListener;
import javafx.collections.transformation.FilteredList;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.input.Dragboard;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import javafx.util.Duration;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.desktop.store.ChatStore;
import org.imtp.desktop.store.MessageItemModel;
import org.imtp.desktop.store.SessionModel;
import org.imtp.desktop.ui.components.MessageComposer;
import org.imtp.desktop.ui.components.MessageListCell;
import org.imtp.desktop.ui.components.SmartAvatar;
import org.imtp.desktop.ui.components.WindowChromeHelper;
import org.imtp.desktop.util.DateTimeFormatterUtil;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import java.util.function.BiConsumer;

/**
 * 聊天工作区（单一聊天主区复用架构：100 个会话也仅维护 1 个 ListView 与 1 个 Composer）
 */
public class ChatWorkspaceView extends HBox {

    private enum FilterMode { ALL, UNREAD, GROUP }

    private final Stage stage;
    private final ChatStore store = ChatStore.getInstance();
    private final BiConsumer<SessionModel, Boolean> onStartCall; // (session, isVideo)

    private final FilteredList<SessionModel> filteredSessions;
    private final ListView<SessionModel> sessionListView = new ListView<>();
    private final TextField searchField = new TextField();
    private final Label sessionCountLabel = new Label("0");
    private FilterMode filterMode = FilterMode.ALL;

    // 右侧主区
    private final StackPane rightStage = new StackPane();
    private final VBox emptyStage = new VBox(12);
    private final BorderPane roomPane = new BorderPane();
    private final SmartAvatar roomAvatar = new SmartAvatar(38, false);
    private final Label roomTitleLabel = new Label();
    private final Label roomTagLabel = new Label();
    private final Button headerVoiceBtn = new Button();
    private final Button headerVideoBtn = new Button();

    private final ListView<MessageItemModel> messageListView = new ListView<>();
    private final Button loadMoreTopBtn = new Button("加载更早历史消息");
    private final Button scrollBottomBtn = new Button("回到底部");
    private final MessageComposer composer;

    private SessionModel boundSession;
    private ScrollBar verticalScrollBar;
    private boolean atBottom = true;
    private boolean restoringScroll = false;
    private int pendingNewCount = 0;
    private long scrollSnapToken = 0;

    public ChatWorkspaceView(Stage stage, BiConsumer<SessionModel, Boolean> onStartCall) {
        this.stage = stage;
        this.onStartCall = onStartCall;
        this.filteredSessions = new FilteredList<>(store.getSessions(), s -> true);

        this.composer = new MessageComposer(
                (text, quote) -> {
                    if (boundSession != null) {
                        store.sendTextMessage(boundSession, text, quote);
                    }
                },
                (files, quote) -> {
                    if (boundSession != null) {
                        for (int i = 0; i < files.size(); i++) {
                            store.sendFileOrMedia(boundSession, files.get(i), i == 0 ? quote : null);
                        }
                    }
                },
                isVideo -> {
                    if (boundSession != null && this.onStartCall != null) {
                        this.onStartCall.accept(boundSession, isVideo);
                    }
                }
        );

        VBox sidebar = buildSidebar();
        buildRightStage();
        HBox.setHgrow(rightStage, Priority.ALWAYS);
        getChildren().addAll(sidebar, rightStage);

        wireStoreBindings();
    }

    private VBox buildSidebar() {
        VBox sidebar = new VBox();
        sidebar.getStyleClass().add("ox-sidebar");

        VBox header = new VBox(10);
        header.getStyleClass().add("ox-sidebar-header");

        Label title = new Label("消息");
        title.getStyleClass().add("ox-sidebar-title");
        sessionCountLabel.getStyleClass().add("ox-sidebar-count");
        Region sp = new Region();
        HBox.setHgrow(sp, Priority.ALWAYS);
        HBox titleRow = new HBox(8, title, sp, sessionCountLabel);
        titleRow.setAlignment(Pos.CENTER_LEFT);
        WindowChromeHelper.makeDraggable(stage, header);

        FontIcon searchIcon = new FontIcon(Feather.SEARCH);
        searchIcon.setIconSize(14);
        searchIcon.setIconColor(Color.web("#94A3B8"));
        searchField.getStyleClass().add("ox-search-field");
        searchField.setPromptText("搜索会话或消息...");
        HBox.setHgrow(searchField, Priority.ALWAYS);
        HBox searchBox = new HBox(searchIcon, searchField);
        searchBox.getStyleClass().add("ox-search-box");

        Button allPill = createFilterPill("全部", FilterMode.ALL);
        Button unreadPill = createFilterPill("未读", FilterMode.UNREAD);
        Button groupPill = createFilterPill("群聊", FilterMode.GROUP);
        allPill.getStyleClass().add("is-active");
        HBox filterBar = new HBox(6, allPill, unreadPill, groupPill);

        Runnable updateFilterPills = () -> {
            allPill.getStyleClass().remove("is-active");
            unreadPill.getStyleClass().remove("is-active");
            groupPill.getStyleClass().remove("is-active");
            if (filterMode == FilterMode.ALL) allPill.getStyleClass().add("is-active");
            else if (filterMode == FilterMode.UNREAD) unreadPill.getStyleClass().add("is-active");
            else groupPill.getStyleClass().add("is-active");
            applySessionFilter();
        };
        allPill.setOnAction(e -> { filterMode = FilterMode.ALL; updateFilterPills.run(); });
        unreadPill.setOnAction(e -> { filterMode = FilterMode.UNREAD; updateFilterPills.run(); });
        groupPill.setOnAction(e -> { filterMode = FilterMode.GROUP; updateFilterPills.run(); });
        searchField.textProperty().addListener((obs, o, n) -> applySessionFilter());

        header.getChildren().addAll(titleRow, searchBox, filterBar);

        sessionListView.setItems(filteredSessions);
        sessionListView.getStyleClass().add("ox-list-view");
        sessionListView.setFocusTraversable(false);
        sessionListView.setPlaceholder(new Label("暂无会话记录"));
        sessionListView.setCellFactory(lv -> new SessionListCell());
        sessionListView.getSelectionModel().selectedItemProperty().addListener((obs, oldS, newS) -> {
            if (newS != null && newS != store.getSelectedSession().get()) {
                store.selectSession(newS);
            }
        });
        VBox.setVgrow(sessionListView, Priority.ALWAYS);

        sidebar.getChildren().addAll(header, sessionListView);
        return sidebar;
    }

    private Button createFilterPill(String text, FilterMode mode) {
        Button b = new Button(text);
        b.getStyleClass().add("ox-filter-pill");
        return b;
    }

    private void buildRightStage() {
        rightStage.getStyleClass().add("ox-chat-stage");

        // 空状态
        StackPane badge = new StackPane();
        badge.setMinSize(64, 64);
        badge.setMaxSize(64, 64);
        badge.setStyle("-fx-background-color: -ox-accent-soft; -fx-background-radius: 18px;");
        FontIcon msgIcon = new FontIcon(Feather.MESSAGE_CIRCLE);
        msgIcon.setIconSize(28);
        msgIcon.setIconColor(Color.web("#3B82F6"));
        badge.getChildren().add(msgIcon);

        Label emptyTitle = new Label("Oxygen");
        emptyTitle.setStyle("-fx-font-size: 20px; -fx-font-weight: 700; -fx-text-fill: -ox-text-primary;");
        Label emptyDesc = new Label("从左侧选择一个会话，或前往联系人发起新对话");
        emptyDesc.setStyle("-fx-font-size: 13px; -fx-text-fill: -ox-text-muted;");
        emptyStage.setAlignment(Pos.CENTER);
        emptyStage.getChildren().addAll(badge, emptyTitle, emptyDesc);
        WindowChromeHelper.makeDraggable(stage, emptyStage);

        // 聊天房间顶栏
        roomTitleLabel.getStyleClass().add("ox-room-title");
        roomTagLabel.getStyleClass().add("ox-room-tag");
        HBox titleGroup = new HBox(8, roomTitleLabel, roomTagLabel);
        titleGroup.setAlignment(Pos.CENTER_LEFT);

        Region headerSpacer = new Region();
        HBox.setHgrow(headerSpacer, Priority.ALWAYS);

        headerVoiceBtn.getStyleClass().add("ox-icon-btn");
        headerVoiceBtn.setGraphic(new FontIcon(Feather.PHONE));
        headerVoiceBtn.setTooltip(new Tooltip("语音通话"));
        headerVoiceBtn.setOnAction(e -> {
            if (boundSession != null && onStartCall != null) {
                onStartCall.accept(boundSession, false);
            }
        });

        headerVideoBtn.getStyleClass().add("ox-icon-btn");
        headerVideoBtn.setGraphic(new FontIcon(Feather.VIDEO));
        headerVideoBtn.setTooltip(new Tooltip("视频通话"));
        headerVideoBtn.setOnAction(e -> {
            if (boundSession != null && onStartCall != null) {
                onStartCall.accept(boundSession, true);
            }
        });

        HBox roomHeader = new HBox(12, roomAvatar, titleGroup, headerSpacer, headerVoiceBtn, headerVideoBtn);
        roomHeader.getStyleClass().add("ox-room-header");
        roomHeader.setAlignment(Pos.CENTER_LEFT);
        WindowChromeHelper.makeDraggable(stage, roomHeader);

        // 聊天消息列表
        messageListView.getStyleClass().add("ox-msg-list");
        messageListView.setFocusTraversable(false);
        messageListView.setSelectionModel(new NoSelectionModel<>());
        messageListView.setCellFactory(lv -> new MessageListCell(
                lv,
                composer::setQuote,
                msg -> {
                    if (boundSession != null) {
                        store.deleteMessage(boundSession, msg);
                    }
                },
                (msg, isVideo) -> {
                    if (boundSession != null && onStartCall != null) {
                        onStartCall.accept(boundSession, isVideo);
                    }
                }
        ));

        loadMoreTopBtn.getStyleClass().add("ox-filter-pill");
        loadMoreTopBtn.setManaged(false);
        loadMoreTopBtn.setVisible(false);
        loadMoreTopBtn.setOnAction(e -> triggerLoadMore());
        StackPane.setAlignment(loadMoreTopBtn, Pos.TOP_CENTER);
        StackPane.setMargin(loadMoreTopBtn, new Insets(8, 0, 0, 0));

        scrollBottomBtn.getStyleClass().add("ox-scroll-bottom-btn");
        scrollBottomBtn.setManaged(false);
        scrollBottomBtn.setVisible(false);
        FontIcon downIcon = new FontIcon(Feather.ARROW_DOWN);
        downIcon.setIconSize(13);
        scrollBottomBtn.setGraphic(downIcon);
        scrollBottomBtn.setOnAction(e -> scrollToBottom());
        StackPane.setAlignment(scrollBottomBtn, Pos.BOTTOM_RIGHT);
        StackPane.setMargin(scrollBottomBtn, new Insets(0, 20, 14, 0));

        StackPane listStack = new StackPane(messageListView, loadMoreTopBtn, scrollBottomBtn);

        // 支持直接拖拽文件到整个聊天消息区域
        listStack.setOnDragOver(e -> {
            if (e.getDragboard().hasFiles()) {
                e.acceptTransferModes(TransferMode.COPY);
            }
            e.consume();
        });
        listStack.setOnDragDropped(e -> {
            Dragboard db = e.getDragboard();
            if (db.hasFiles()) {
                composer.addAttachmentFiles(db.getFiles());
                e.setDropCompleted(true);
            } else {
                e.setDropCompleted(false);
            }
            e.consume();
        });

        roomPane.setTop(roomHeader);
        roomPane.setCenter(listStack);
        roomPane.setBottom(composer);
        roomPane.setVisible(false);

        rightStage.getChildren().addAll(emptyStage, roomPane);
    }

    private void wireStoreBindings() {
        store.getSessions().addListener((ListChangeListener<SessionModel>) c ->
                sessionCountLabel.setText(String.valueOf(store.getSessions().size())));

        store.getSelectedSession().addListener((obs, oldS, newS) -> bindSession(newS));

        store.setOnMessageAppended((session, msg) -> {
            if (session != boundSession) {
                return;
            }
            if (msg.isSelf() || atBottom) {
                scrollToBottom();
            } else {
                pendingNewCount++;
                updateScrollBottomBtn();
            }
        });
    }

    private void bindSession(SessionModel session) {
        // 切换会话前，保存上一个会话的滚动条位置，切回来时不重置到底部
        if (this.boundSession != null && this.boundSession != session) {
            ScrollBar sb = findVerticalScrollBar();
            if (sb != null && sb.isVisible()) {
                this.boundSession.setHasSavedScroll(true);
                this.boundSession.setSavedScrollValue(sb.getValue());
                this.boundSession.setSavedAtBottom(atBottom);
            }
        }

        this.boundSession = session;
        this.pendingNewCount = 0;
        ++scrollSnapToken;

        composer.clearQuote();

        if (session == null) {
            this.atBottom = true;
            updateScrollBottomBtn();
            roomPane.setVisible(false);
            emptyStage.setVisible(true);
            messageListView.setItems(javafx.collections.FXCollections.emptyObservableList());
            return;
        }

        emptyStage.setVisible(false);
        roomPane.setVisible(true);
        if (sessionListView.getSelectionModel().getSelectedItem() != session) {
            sessionListView.getSelectionModel().select(session);
        }

        boolean isGroup = session.getDeliveryMethod() == DeliveryMethod.GROUP;
        roomAvatar.setAvatar(session.getAvatar(), session.getName(), session.getId());
        roomTitleLabel.setText(session.getName());
        roomTagLabel.setText(isGroup ? "群聊" : "私聊");

        headerVoiceBtn.setVisible(!isGroup);
        headerVoiceBtn.setManaged(!isGroup);
        headerVideoBtn.setVisible(!isGroup);
        headerVideoBtn.setManaged(!isGroup);
        composer.setCallButtonsVisible(!isGroup);

        boolean shouldRestoreSavedPosition = session.isHasSavedScroll() && !session.isSavedAtBottom();
        restoringScroll = shouldRestoreSavedPosition;
        messageListView.setItems(session.getMessages());
        hookScrollBarIfNeeded();

        if (shouldRestoreSavedPosition) {
            double savedVal = session.getSavedScrollValue();
            this.atBottom = false;
            updateScrollBottomBtn();
            restoreScrollPosition(session, savedVal);
        } else {
            this.atBottom = true;
            updateScrollBottomBtn();
            if (!session.getMessages().isEmpty()) {
                snapToTrueBottom(session);
            } else {
                ListChangeListener<MessageItemModel> firstLoadListener = new ListChangeListener<>() {
                    @Override
                    public void onChanged(Change<? extends MessageItemModel> c) {
                        if (boundSession == session && !session.getMessages().isEmpty()) {
                            snapToTrueBottom(session);
                            session.getMessages().removeListener(this);
                        }
                    }
                };
                session.getMessages().addListener(firstLoadListener);
            }
        }
    }

    private ScrollBar findVerticalScrollBar() {
        if (verticalScrollBar != null) {
            return verticalScrollBar;
        }
        for (Node n : messageListView.lookupAll(".scroll-bar")) {
            if (n instanceof ScrollBar sb && sb.getOrientation() == Orientation.VERTICAL) {
                verticalScrollBar = sb;
                return sb;
            }
        }
        return null;
    }

    private void hookScrollBarIfNeeded() {
        if (verticalScrollBar != null) {
            return;
        }
        Platform.runLater(() -> {
            ScrollBar sb = findVerticalScrollBar();
            if (sb == null) {
                return;
            }
            sb.valueProperty().addListener((obs, oldV, newV) -> {
                if (restoringScroll) {
                    return;
                }
                double v = newV.doubleValue();
                double max = sb.getMax();
                boolean nearBottom = !sb.isVisible() || (max - v) <= 0.03;
                atBottom = nearBottom;
                if (boundSession != null) {
                    boundSession.setHasSavedScroll(true);
                    boundSession.setSavedScrollValue(v);
                    boundSession.setSavedAtBottom(nearBottom);
                }
                if (nearBottom && pendingNewCount > 0) {
                    pendingNewCount = 0;
                }
                updateScrollBottomBtn();

                boolean nearTop = sb.isVisible() && v <= 0.02;
                if (nearTop && boundSession != null && boundSession.isHasMore() && !boundSession.isLoadingMore()) {
                    loadMoreTopBtn.setManaged(true);
                    loadMoreTopBtn.setVisible(true);
                } else {
                    loadMoreTopBtn.setManaged(false);
                    loadMoreTopBtn.setVisible(false);
                }
            });
        });
    }

    /**
     * 多帧精准贴底：VirtualFlow 首次渲染变高 Cell 后会更新总高度，连续两轮 layout + scrollBar=max 消除残留偏移
     */
    private void snapToTrueBottom(SessionModel targetSession) {
        final long token = ++scrollSnapToken;
        restoringScroll = true;
        atBottom = true;
        pendingNewCount = 0;
        updateScrollBottomBtn();

        Runnable doSnap = () -> {
            if (boundSession != targetSession || token != scrollSnapToken) {
                return;
            }
            int size = messageListView.getItems() != null ? messageListView.getItems().size() : 0;
            if (size > 0) {
                messageListView.scrollTo(size - 1);
                messageListView.layout();
                ScrollBar sb = findVerticalScrollBar();
                if (sb != null && sb.isVisible()) {
                    sb.setValue(sb.getMax());
                }
            }
        };

        Platform.runLater(() -> {
            doSnap.run();
            Platform.runLater(() -> {
                doSnap.run();
                PauseTransition settle = new PauseTransition(Duration.millis(90));
                settle.setOnFinished(e -> {
                    if (boundSession == targetSession && token == scrollSnapToken) {
                        doSnap.run();
                        atBottom = true;
                        targetSession.setHasSavedScroll(true);
                        targetSession.setSavedAtBottom(true);
                        ScrollBar sb = findVerticalScrollBar();
                        if (sb != null) {
                            targetSession.setSavedScrollValue(sb.getMax());
                        }
                        restoringScroll = false;
                        updateScrollBottomBtn();
                    }
                });
                settle.play();
            });
        });
    }

    private void restoreScrollPosition(SessionModel targetSession, double savedVal) {
        final long token = ++scrollSnapToken;
        restoringScroll = true;
        Platform.runLater(() -> {
            if (boundSession != targetSession || token != scrollSnapToken) {
                return;
            }
            messageListView.layout();
            ScrollBar sb = findVerticalScrollBar();
            if (sb != null && sb.isVisible()) {
                double clamped = Math.max(sb.getMin(), Math.min(sb.getMax(), savedVal));
                sb.setValue(clamped);
            }
            Platform.runLater(() -> {
                if (boundSession == targetSession && token == scrollSnapToken) {
                    ScrollBar sb2 = findVerticalScrollBar();
                    if (sb2 != null && sb2.isVisible()) {
                        double clamped = Math.max(sb2.getMin(), Math.min(sb2.getMax(), savedVal));
                        sb2.setValue(clamped);
                        atBottom = (sb2.getMax() - clamped) <= 0.03;
                    }
                    restoringScroll = false;
                    updateScrollBottomBtn();
                }
            });
        });
    }

    private void triggerLoadMore() {
        if (boundSession == null || boundSession.isLoadingMore() || !boundSession.isHasMore()) {
            return;
        }
        loadMoreTopBtn.setText("正在加载...");
        loadMoreTopBtn.setDisable(true);
        SessionModel target = boundSession;
        store.loadMoreMessages(target, addedCount -> {
            loadMoreTopBtn.setText("加载更早历史消息");
            loadMoreTopBtn.setDisable(false);
            loadMoreTopBtn.setManaged(false);
            loadMoreTopBtn.setVisible(false);
            if (boundSession == target && addedCount > 0) {
                messageListView.scrollTo(addedCount);
            }
        });
    }

    private void scrollToBottom() {
        if (boundSession != null) {
            snapToTrueBottom(boundSession);
        }
    }

    private void updateScrollBottomBtn() {
        boolean show = !atBottom || pendingNewCount > 0;
        scrollBottomBtn.setManaged(show);
        scrollBottomBtn.setVisible(show);
        if (pendingNewCount > 0) {
            scrollBottomBtn.setText((pendingNewCount > 99 ? "99+" : pendingNewCount) + " 条新消息");
        } else {
            scrollBottomBtn.setText("回到底部");
        }
    }

    private void applySessionFilter() {
        String kw = searchField.getText() == null ? "" : searchField.getText().trim().toLowerCase();
        filteredSessions.setPredicate(s -> {
            if (s == null) return false;
            if (filterMode == FilterMode.UNREAD && s.getUnreadCount() <= 0) return false;
            if (filterMode == FilterMode.GROUP && s.getDeliveryMethod() != DeliveryMethod.GROUP) return false;
            if (!kw.isEmpty()) {
                boolean matchName = s.getName() != null && s.getName().toLowerCase().contains(kw);
                boolean matchPreview = s.getLastPreview() != null && s.getLastPreview().toLowerCase().contains(kw);
                return matchName || matchPreview;
            }
            return true;
        });
    }

    /**
     * 高性能复用会话列表单元格（同步更新、解绑旧监听、右键删除）
     */
    private class SessionListCell extends ListCell<SessionModel> {
        private final HBox card = new HBox(10);
        private final SmartAvatar avatar = new SmartAvatar(42, false);
        private final Label nameLabel = new Label();
        private final Label timeLabel = new Label();
        private final Label previewLabel = new Label();
        private final Label unreadBadge = new Label();
        private SessionModel bound;

        private final ChangeListener<String> previewListener = (o, a, b) -> previewLabel.setText(b);
        private final ChangeListener<Number> timeListener = (o, a, b) -> timeLabel.setText(DateTimeFormatterUtil.formatSessionTime(b.longValue()));
        private final ChangeListener<Number> unreadListener = (o, a, b) -> updateUnread(b.intValue());

        SessionListCell() {
            setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
            card.getStyleClass().add("ox-session-card");
            card.setAlignment(Pos.CENTER_LEFT);

            nameLabel.getStyleClass().add("ox-session-name");
            nameLabel.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(nameLabel, Priority.ALWAYS);
            timeLabel.getStyleClass().add("ox-session-time");
            HBox topRow = new HBox(6, nameLabel, timeLabel);
            topRow.setAlignment(Pos.CENTER_LEFT);

            previewLabel.getStyleClass().add("ox-session-preview");
            previewLabel.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(previewLabel, Priority.ALWAYS);
            unreadBadge.getStyleClass().add("ox-badge-pill");
            HBox bottomRow = new HBox(6, previewLabel, unreadBadge);
            bottomRow.setAlignment(Pos.CENTER_LEFT);

            VBox body = new VBox(4, topRow, bottomRow);
            body.setAlignment(Pos.CENTER_LEFT);
            HBox.setHgrow(body, Priority.ALWAYS);

            card.getChildren().addAll(avatar, body);

            MenuItem deleteItem = new MenuItem("删除会话");
            deleteItem.setOnAction(e -> {
                if (bound != null) {
                    store.deleteSession(bound);
                }
            });
            ContextMenu menu = new ContextMenu(deleteItem);
            card.setOnContextMenuRequested(e -> {
                if (bound != null) {
                    menu.show(card, e.getScreenX(), e.getScreenY());
                }
            });
        }

        @Override
        protected void updateItem(SessionModel item, boolean empty) {
            super.updateItem(item, empty);
            if (bound != null) {
                bound.lastPreviewProperty().removeListener(previewListener);
                bound.lastMsgTimeProperty().removeListener(timeListener);
                bound.unreadCountProperty().removeListener(unreadListener);
                bound = null;
            }
            if (empty || item == null) {
                setGraphic(null);
                return;
            }
            bound = item;
            avatar.setAvatar(item.getAvatar(), item.getName(), item.getId());
            nameLabel.setText(item.getName());
            previewLabel.setText(item.getLastPreview());
            timeLabel.setText(DateTimeFormatterUtil.formatSessionTime(item.getLastMsgTime()));
            updateUnread(item.getUnreadCount());

            item.lastPreviewProperty().addListener(previewListener);
            item.lastMsgTimeProperty().addListener(timeListener);
            item.unreadCountProperty().addListener(unreadListener);

            card.getStyleClass().remove("is-selected");
            if (store.getSelectedSession().get() == item || isSelected()) {
                card.getStyleClass().add("is-selected");
            }
            setGraphic(card);
        }

        private void updateUnread(int count) {
            boolean show = count > 0;
            unreadBadge.setManaged(show);
            unreadBadge.setVisible(show);
            if (show) {
                unreadBadge.setText(count > 99 ? "99+" : String.valueOf(count));
            }
        }
    }

    /**
     * 禁用消息列表行选中高亮，避免蓝色整行底色破坏气泡美感
     */
    private static class NoSelectionModel<T> extends MultipleSelectionModel<T> {
        @Override public javafx.collections.ObservableList<Integer> getSelectedIndices() { return javafx.collections.FXCollections.emptyObservableList(); }
        @Override public javafx.collections.ObservableList<T> getSelectedItems() { return javafx.collections.FXCollections.emptyObservableList(); }
        @Override public void selectIndices(int index, int... indices) {}
        @Override public void selectAll() {}
        @Override public void selectFirst() {}
        @Override public void selectLast() {}
        @Override public void clearAndSelect(int index) {}
        @Override public void select(int index) {}
        @Override public void select(T obj) {}
        @Override public void clearSelection(int index) {}
        @Override public void clearSelection() {}
        @Override public boolean isSelected(int index) { return false; }
        @Override public boolean isEmpty() { return true; }
        @Override public void selectPrevious() {}
        @Override public void selectNext() {}
    }
}
