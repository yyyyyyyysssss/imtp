package org.imtp.desktop.ui.views;

import javafx.animation.Animation;
import javafx.animation.Interpolator;
import javafx.animation.PauseTransition;
import javafx.animation.RotateTransition;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.value.ChangeListener;
import javafx.collections.ListChangeListener;
import javafx.collections.transformation.FilteredList;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.input.Dragboard;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import javafx.util.Duration;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.packet.MessageQuote;
import org.imtp.desktop.store.ChatStore;
import org.imtp.desktop.store.MessageItemModel;
import org.imtp.desktop.store.SessionModel;
import org.imtp.desktop.ui.ThemeManager;
import org.imtp.desktop.ui.components.MessageComposer;
import org.imtp.desktop.ui.components.MessageListCell;
import org.imtp.desktop.ui.components.OxygenLogo;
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

    private final ListView<MessageItemModel> messageListView = new ListView<>();
    private final HBox topLoadingPill = new HBox(6);
    private final FontIcon topLoadingIcon = new FontIcon(Feather.LOADER);
    private final RotateTransition topLoadingSpin = new RotateTransition(Duration.millis(900), topLoadingIcon);
    private final Button scrollBottomBtn = new Button("回到底部");
    private final MessageComposer composer;

    private SessionModel boundSession;
    private ScrollBar verticalScrollBar;
    private ScrollBar sessionScrollBar;
    private boolean atBottom = true;
    private boolean restoringScroll = false;
    private boolean syncingSessionSelection = false;
    private int lastSyncedSessionIndex = -1;
    private int pendingNewCount = 0;
    private long scrollSnapToken = 0;
    private long lastAutoLoadMs = 0;
    private ContextMenu activeSessionMenu;
    private final ObjectProperty<Long> highlightedMessageId = new SimpleObjectProperty<>(null);
    private PauseTransition highlightClearTimer;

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
        sidebar.setMinWidth(250);
        sidebar.setPrefWidth(336);
        sidebar.setMaxWidth(460);

        buildRightStage();
        rightStage.setMinWidth(460);

        SplitPane splitPane = new SplitPane(sidebar, rightStage);
        splitPane.getStyleClass().add("ox-split-pane");
        SplitPane.setResizableWithParent(sidebar, false);
        splitPane.setDividerPositions(0.31);
        HBox.setHgrow(splitPane, Priority.ALWAYS);
        getChildren().add(splitPane);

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
            if (syncingSessionSelection || store.isReorderingSessions()) {
                return;
            }
            if (newS != null && newS != store.getSelectedSession().get()) {
                store.selectSession(newS);
            }
        });
        sessionListView.addEventFilter(ScrollEvent.SCROLL, e -> {
            if (e.getDeltaY() < 0) {
                ScrollBar sb = findSessionScrollBar();
                if (sb != null && sb.isVisible() && (sb.getMax() - sb.getValue()) <= 0.08) {
                    store.loadMoreSessions();
                }
            }
        });
        sessionListView.skinProperty().addListener((obs, o, n) -> hookSessionScrollBarIfNeeded());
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

        // 空状态（展示新版 Oxygen 极速纸翼 O 徽章）
        OxygenLogo brandLogo = new OxygenLogo(62, true);
        Label emptyTitle = new Label("Oxygen");
        emptyTitle.getStyleClass().add("ox-empty-title");
        Label emptyDesc = new Label("从左侧选择一个会话，或前往联系人发起新对话");
        emptyDesc.getStyleClass().add("ox-empty-desc");
        emptyStage.setAlignment(Pos.CENTER);
        emptyStage.getChildren().addAll(brandLogo, emptyTitle, emptyDesc);
        WindowChromeHelper.makeDraggable(stage, emptyStage);

        // 聊天房间顶栏
        roomTitleLabel.getStyleClass().add("ox-room-title");
        roomTagLabel.getStyleClass().add("ox-room-tag");
        HBox titleGroup = new HBox(8, roomTitleLabel, roomTagLabel);
        titleGroup.setAlignment(Pos.CENTER_LEFT);

        HBox roomHeader = new HBox(12, roomAvatar, titleGroup);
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
                this::handleDeleteMessage,
                this::jumpToQuotedMessage,
                highlightedMessageId
        ));

        topLoadingIcon.setIconSize(13);
        topLoadingIcon.getStyleClass().add("ox-status-pending-icon");
        topLoadingSpin.setByAngle(360);
        topLoadingSpin.setCycleCount(Animation.INDEFINITE);
        topLoadingSpin.setInterpolator(Interpolator.LINEAR);

        Label topLoadingLabel = new Label("正在加载更早消息...");
        topLoadingLabel.getStyleClass().add("ox-top-loading-text");
        topLoadingPill.getStyleClass().add("ox-top-loading-pill");
        topLoadingPill.setAlignment(Pos.CENTER);
        topLoadingPill.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        topLoadingPill.getChildren().addAll(topLoadingIcon, topLoadingLabel);
        topLoadingPill.setManaged(false);
        topLoadingPill.setVisible(false);
        StackPane.setAlignment(topLoadingPill, Pos.TOP_CENTER);
        StackPane.setMargin(topLoadingPill, new Insets(10, 0, 0, 0));

        // 触顶继续向上滚轮自动加载更早；历史窗口态触底继续向下滚轮自动加载更新
        messageListView.addEventFilter(ScrollEvent.SCROLL, e -> {
            if (restoringScroll) {
                return;
            }
            ScrollBar sb = findVerticalScrollBar();
            if (sb == null || !sb.isVisible()) {
                return;
            }
            if (e.getDeltaY() > 0 && sb.getValue() <= 0.03) {
                maybeAutoLoadMore();
            } else if (e.getDeltaY() < 0 && (sb.getMax() - sb.getValue()) <= 0.05) {
                maybeAutoLoadNewer();
            }
        });

        scrollBottomBtn.getStyleClass().add("ox-scroll-bottom-btn");
        scrollBottomBtn.setManaged(false);
        scrollBottomBtn.setVisible(false);
        FontIcon downIcon = new FontIcon(Feather.ARROW_DOWN);
        downIcon.setIconSize(13);
        scrollBottomBtn.setGraphic(downIcon);
        scrollBottomBtn.setOnAction(e -> scrollToBottom());
        StackPane.setAlignment(scrollBottomBtn, Pos.BOTTOM_RIGHT);
        StackPane.setMargin(scrollBottomBtn, new Insets(0, 20, 14, 0));

        StackPane listStack = new StackPane(messageListView, topLoadingPill, scrollBottomBtn);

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
        store.getSessions().addListener((ListChangeListener<SessionModel>) c -> {
            sessionCountLabel.setText(String.valueOf(store.getSessions().size()));
            Platform.runLater(this::syncSessionListSelection);
        });

        store.getSelectedSession().addListener((obs, oldS, newS) -> bindSession(newS));

        store.setOnMessageAppended((session, msg) -> {
            if (session != boundSession) {
                return;
            }
            if (session.isDetachedHistory() && !msg.isSelf()) {
                pendingNewCount++;
                updateScrollBottomBtn();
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
        hideTopLoadingPill();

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
        syncSessionListSelection();

        boolean isGroup = session.getDeliveryMethod() == DeliveryMethod.GROUP;
        roomAvatar.setAvatar(session.getAvatar(), session.getName(), session.getId());
        roomTitleLabel.setText(session.getName());
        roomTagLabel.setText(isGroup ? "群聊" : "私聊");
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

    private void syncSessionListSelection() {
        SessionModel current = store.getSelectedSession().get();
        int prevIdx = lastSyncedSessionIndex;
        syncingSessionSelection = true;
        try {
            if (current == null) {
                sessionListView.getSelectionModel().clearSelection();
                lastSyncedSessionIndex = -1;
            } else {
                int idx = filteredSessions.indexOf(current);
                if (idx >= 0) {
                    if (sessionListView.getSelectionModel().getSelectedIndex() != idx
                            || sessionListView.getSelectionModel().getSelectedItem() != current) {
                        sessionListView.getSelectionModel().select(idx);
                    }
                    // 若当前选中的会话刚从下方被置顶到第 0 行，跟随滚动到顶部
                    if (prevIdx > 0 && idx == 0) {
                        sessionListView.scrollTo(0);
                    }
                    lastSyncedSessionIndex = idx;
                } else {
                    sessionListView.getSelectionModel().clearSelection();
                    lastSyncedSessionIndex = -1;
                }
            }
            sessionListView.refresh();
        } finally {
            syncingSessionSelection = false;
        }
    }

    private ScrollBar findSessionScrollBar() {
        if (sessionScrollBar != null) {
            return sessionScrollBar;
        }
        for (Node n : sessionListView.lookupAll(".scroll-bar")) {
            if (n instanceof ScrollBar sb && sb.getOrientation() == Orientation.VERTICAL) {
                sessionScrollBar = sb;
                return sb;
            }
        }
        return null;
    }

    private void hookSessionScrollBarIfNeeded() {
        if (sessionScrollBar != null) {
            return;
        }
        Platform.runLater(() -> {
            ScrollBar sb = findSessionScrollBar();
            if (sb == null) {
                return;
            }
            sb.valueProperty().addListener((obs, oldV, newV) -> {
                if (sb.isVisible() && (sb.getMax() - newV.doubleValue()) <= 0.08) {
                    store.loadMoreSessions();
                }
            });
        });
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

                boolean nearTop = sb.isVisible() && v <= 0.03;
                if (nearTop) {
                    maybeAutoLoadMore();
                }
                boolean nearBottomTrigger = sb.isVisible() && (max - v) <= 0.05;
                if (nearBottomTrigger) {
                    maybeAutoLoadNewer();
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

    /**
     * 删除消息时锁定滚动位置，避免 ListView 移除元素后 VirtualFlow 重新测高导致滚动条乱跳或误触发触顶加载
     */
    private void handleDeleteMessage(MessageItemModel msg) {
        SessionModel targetSession = boundSession;
        if (targetSession == null || msg == null) {
            return;
        }
        final long token = ++scrollSnapToken;
        ScrollBar sb = findVerticalScrollBar();
        boolean wasAtBottom = atBottom || sb == null || !sb.isVisible();
        double savedVal = (sb != null && sb.isVisible()) ? sb.getValue() : 1.0;

        restoringScroll = true;
        store.deleteMessage(targetSession, msg);

        Runnable applyAnchor = () -> {
            if (boundSession != targetSession || token != scrollSnapToken) {
                return;
            }
            messageListView.layout();
            ScrollBar curSb = findVerticalScrollBar();
            if (curSb != null && curSb.isVisible()) {
                double targetVal = wasAtBottom
                        ? curSb.getMax()
                        : Math.max(curSb.getMin(), Math.min(curSb.getMax(), savedVal));
                curSb.setValue(targetVal);
                atBottom = wasAtBottom || (curSb.getMax() - targetVal) <= 0.03;
                targetSession.setHasSavedScroll(true);
                targetSession.setSavedScrollValue(targetVal);
                targetSession.setSavedAtBottom(atBottom);
            } else {
                atBottom = true;
                targetSession.setSavedAtBottom(true);
            }
            updateScrollBottomBtn();
        };

        Platform.runLater(() -> {
            applyAnchor.run();
            Platform.runLater(() -> {
                applyAnchor.run();
                if (boundSession == targetSession && token == scrollSnapToken) {
                    restoringScroll = false;
                }
            });
        });
    }

    private void maybeAutoLoadMore() {
        if (restoringScroll || boundSession == null || !boundSession.isHasMore() || boundSession.isLoadingMore()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastAutoLoadMs < 350) {
            return;
        }
        lastAutoLoadMs = now;
        triggerLoadMore();
    }

    private void triggerLoadMore() {
        if (boundSession == null || boundSession.isLoadingMore() || !boundSession.isHasMore()) {
            return;
        }
        showTopLoadingPill();
        SessionModel target = boundSession;
        store.loadMoreMessages(target, addedCount -> {
            hideTopLoadingPill();
            if (boundSession == target && addedCount > 0) {
                restoringScroll = true;
                messageListView.scrollTo(addedCount);
                Platform.runLater(() -> {
                    if (boundSession == target) {
                        messageListView.scrollTo(addedCount);
                        messageListView.layout();
                    }
                    restoringScroll = false;
                });
            }
        });
    }

    private void showTopLoadingPill() {
        topLoadingPill.setManaged(true);
        topLoadingPill.setVisible(true);
        if (topLoadingSpin.getStatus() != Animation.Status.RUNNING) {
            topLoadingSpin.play();
        }
    }

    private void hideTopLoadingPill() {
        topLoadingSpin.stop();
        topLoadingIcon.setRotate(0);
        topLoadingPill.setManaged(false);
        topLoadingPill.setVisible(false);
    }

    private void maybeAutoLoadNewer() {
        if (restoringScroll || boundSession == null
                || !boundSession.isDetachedHistory()
                || !boundSession.isHasNewer()
                || boundSession.isLoadingNewer()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastAutoLoadMs < 350) {
            return;
        }
        lastAutoLoadMs = now;
        SessionModel target = boundSession;
        store.loadNewerMessages(target, added -> {
            if (boundSession == target) {
                updateScrollBottomBtn();
            }
        });
    }

    private void jumpToQuotedMessage(MessageQuote quote) {
        SessionModel targetSession = boundSession;
        if (targetSession == null || quote == null) {
            return;
        }
        showTopLoadingPill();
        store.jumpToMessage(targetSession, quote, result -> {
            hideTopLoadingPill();
            if (boundSession != targetSession || result == null || !result.found() || result.index() < 0) {
                return;
            }
            int scrollIdx = Math.max(0, result.index() - 1);
            restoringScroll = true;
            atBottom = !result.detached() && result.index() >= targetSession.getMessages().size() - 1;
            messageListView.scrollTo(scrollIdx);
            if (result.messageId() != null) {
                flashMessageHighlight(result.messageId());
            }
            updateScrollBottomBtn();
            Platform.runLater(() -> {
                if (boundSession == targetSession) {
                    messageListView.scrollTo(scrollIdx);
                    messageListView.layout();
                }
                restoringScroll = false;
                updateScrollBottomBtn();
            });
        });
    }

    private void flashMessageHighlight(Long messageId) {
        if (messageId == null) {
            return;
        }
        if (highlightClearTimer != null) {
            highlightClearTimer.stop();
        }
        highlightedMessageId.set(messageId);
        messageListView.refresh();
        highlightClearTimer = new PauseTransition(Duration.millis(1600));
        highlightClearTimer.setOnFinished(e -> {
            highlightedMessageId.set(null);
            messageListView.refresh();
        });
        highlightClearTimer.play();
    }

    private void scrollToBottom() {
        if (boundSession == null) {
            return;
        }
        if (boundSession.isDetachedHistory()) {
            SessionModel target = boundSession;
            store.returnToLatestMessages(target, () -> {
                if (boundSession == target) {
                    snapToTrueBottom(target);
                }
            });
            return;
        }
        snapToTrueBottom(boundSession);
    }

    private void updateScrollBottomBtn() {
        boolean detached = boundSession != null && boundSession.isDetachedHistory();
        boolean show = detached || !atBottom || pendingNewCount > 0;
        scrollBottomBtn.setManaged(show);
        scrollBottomBtn.setVisible(show);
        if (pendingNewCount > 0) {
            String suffix = detached ? " 条新消息 · 回到最新" : " 条新消息";
            scrollBottomBtn.setText((pendingNewCount > 99 ? "99+" : pendingNewCount) + suffix);
        } else {
            scrollBottomBtn.setText(detached ? "回到最新消息" : "回到底部");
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

        private final ChangeListener<String> previewListener = (o, a, b) -> previewLabel.setText(toSingleLine(b));
        private final ChangeListener<Number> timeListener = (o, a, b) -> timeLabel.setText(DateTimeFormatterUtil.formatSessionTime(b.longValue()));
        private final ChangeListener<Number> unreadListener = (o, a, b) -> updateUnread(b.intValue());

        SessionListCell() {
            setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
            card.getStyleClass().add("ox-session-card");
            card.setAlignment(Pos.CENTER_LEFT);
            card.setMinWidth(0);
            card.prefWidthProperty().bind(Bindings.max(180.0, sessionListView.widthProperty().subtract(28)));
            card.maxWidthProperty().bind(Bindings.max(180.0, sessionListView.widthProperty().subtract(28)));

            nameLabel.getStyleClass().add("ox-session-name");
            nameLabel.setMinWidth(0);
            nameLabel.setMaxWidth(Double.MAX_VALUE);
            nameLabel.setTextOverrun(OverrunStyle.ELLIPSIS);
            HBox.setHgrow(nameLabel, Priority.ALWAYS);

            timeLabel.getStyleClass().add("ox-session-time");
            timeLabel.setMinWidth(Region.USE_PREF_SIZE);
            HBox.setHgrow(timeLabel, Priority.NEVER);

            HBox topRow = new HBox(8, nameLabel, timeLabel);
            topRow.setAlignment(Pos.CENTER_LEFT);
            topRow.setMinWidth(0);

            previewLabel.getStyleClass().add("ox-session-preview");
            previewLabel.setMinWidth(0);
            previewLabel.setMaxWidth(Double.MAX_VALUE);
            previewLabel.setTextOverrun(OverrunStyle.ELLIPSIS);
            HBox.setHgrow(previewLabel, Priority.ALWAYS);

            unreadBadge.getStyleClass().add("ox-badge-pill");
            unreadBadge.setMinWidth(Region.USE_PREF_SIZE);
            HBox.setHgrow(unreadBadge, Priority.NEVER);

            HBox bottomRow = new HBox(8, previewLabel, unreadBadge);
            bottomRow.setAlignment(Pos.CENTER_LEFT);
            bottomRow.setMinWidth(0);

            VBox body = new VBox(5, topRow, bottomRow);
            body.setAlignment(Pos.CENTER_LEFT);
            body.setMinWidth(0);
            HBox.setHgrow(body, Priority.ALWAYS);

            card.getChildren().addAll(avatar, body);

            FontIcon deleteIcon = new FontIcon(Feather.TRASH_2);
            deleteIcon.setIconSize(14);
            MenuItem deleteItem = new MenuItem("删除会话", deleteIcon);
            deleteItem.getStyleClass().addAll("ox-menu-item", "ox-menu-item-danger");
            deleteItem.setOnAction(e -> {
                if (bound != null) {
                    store.deleteSession(bound);
                }
            });
            ContextMenu menu = new ContextMenu(deleteItem);
            menu.getStyleClass().add("ox-context-menu");
            menu.setAutoHide(true);
            menu.setOnShowing(e -> {
                if (menu.getScene() != null) {
                    menu.getScene().setFill(Color.TRANSPARENT);
                    ThemeManager.attach(menu.getScene());
                    if (menu.getScene().getRoot() != null
                            && !menu.getScene().getRoot().getStyleClass().contains("ox-popup-root")) {
                        menu.getScene().getRoot().getStyleClass().add("ox-popup-root");
                    }
                }
            });
            // 右键仅弹出上下文菜单，彻底阻止 ListCell 默认的右键选中/切换会话行为
            addEventFilter(MouseEvent.MOUSE_PRESSED, e -> {
                if (e.getButton() == MouseButton.SECONDARY) {
                    e.consume();
                }
            });
            addEventFilter(MouseEvent.MOUSE_RELEASED, e -> {
                if (e.getButton() == MouseButton.SECONDARY && bound != null) {
                    e.consume();
                    if (activeSessionMenu != null && activeSessionMenu.isShowing()) {
                        activeSessionMenu.hide();
                    }
                    activeSessionMenu = menu;
                    menu.show(card, e.getScreenX(), e.getScreenY());
                }
            });
            card.setOnContextMenuRequested(e -> e.consume());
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
            previewLabel.setText(toSingleLine(item.getLastPreview()));
            timeLabel.setText(DateTimeFormatterUtil.formatSessionTime(item.getLastMsgTime()));
            updateUnread(item.getUnreadCount());

            item.lastPreviewProperty().addListener(previewListener);
            item.lastMsgTimeProperty().addListener(timeListener);
            item.unreadCountProperty().addListener(unreadListener);

            card.getStyleClass().remove("is-selected");
            if (store.getSelectedSession().get() == item) {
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

        private static String toSingleLine(String text) {
            if (text == null || text.isEmpty()) {
                return "";
            }
            return text.replaceAll("[\\r\\n]+", " ").trim();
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
