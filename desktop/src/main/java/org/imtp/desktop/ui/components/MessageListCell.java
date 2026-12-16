package org.imtp.desktop.ui.components;

import javafx.animation.Animation;
import javafx.animation.Interpolator;
import javafx.animation.RotateTransition;
import javafx.beans.binding.Bindings;
import javafx.beans.value.ChangeListener;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.*;
import javafx.scene.media.Media;
import javafx.scene.media.MediaPlayer;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.util.Duration;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.imtp.common.enums.CallStatus;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.enums.MessageType;
import org.imtp.common.packet.MessageMetadata;
import org.imtp.common.packet.MessageQuote;
import org.imtp.desktop.component.OKHttpClientHelper;
import org.imtp.desktop.enums.MessageStatus;
import org.imtp.desktop.media.LocalMediaProxy;
import org.imtp.desktop.media.MediaCache;
import org.imtp.desktop.store.ChatStore;
import org.imtp.desktop.store.MessageItemModel;
import org.imtp.desktop.ui.ThemeManager;
import org.imtp.desktop.util.DateTimeFormatterUtil;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * 高性能零泄漏聊天消息单元格：
 * - updateItem 100% 同步执行（绝不嵌套 Platform.runLater），确保 VirtualFlow 测高精确、滚动丝滑不跳动
 * - 固定复用节点槽位（Text / Image / Video / File / Voice / Call），零重建开销
 * - 切换复用前精准解绑旧 Item 的状态监听器，彻底根治内存泄漏
 * - 图片与视频尺寸基于 MessageMetadata 同步预计算，加载完成不抖动高度
 */
@Slf4j
public class MessageListCell extends ListCell<MessageItemModel> {

    private static final long TIME_GAP_MS = 5 * 60 * 1000L;
    private static final double IMG_MAX_W = 240;
    private static final double IMG_MAX_H = 220;
    private static final double VIDEO_MAX_H = 200;

    private static MediaPlayer activeVoicePlayer;
    private static String activeVoiceProxyUri;
    private static ContextMenu activeContextMenu;

    private final ListView<MessageItemModel> ownerListView;
    private final Consumer<MessageItemModel> onQuote;
    private final Consumer<MessageItemModel> onDelete;
    private final Consumer<MessageQuote> onJumpToQuote;
    private final javafx.beans.property.ObjectProperty<Long> highlightedMessageId;

    // 固定骨架节点
    private final VBox rootBox = new VBox(6);
    private final HBox timeDividerRow = new HBox();
    private final Label timePillLabel = new Label();
    private final HBox rowBox = new HBox(10);
    private final SmartAvatar avatarView = new SmartAvatar(38, false);
    private final VBox colBox = new VBox(4);
    private final Label senderLabel = new Label();
    private final HBox standaloneQuoteBox = new HBox(8);
    private final StackPane standaloneQuoteThumbPane = new StackPane();
    private final ImageView standaloneQuoteThumbView = new ImageView();
    private final StackPane standaloneQuotePlayBadge = new StackPane();
    private final Label standaloneQuoteAuthorLabel = new Label();
    private final Label standaloneQuoteContentLabel = new Label();
    private final HBox bubbleLineBox = new HBox(8);
    private final StackPane statusBox = new StackPane();
    private final FontIcon pendingIcon = new FontIcon(Feather.LOADER);
    private final RotateTransition pendingSpin = new RotateTransition(Duration.millis(950), pendingIcon);
    private final StackPane failedBadge = new StackPane();
    private final FontIcon failedIcon = new FontIcon(Feather.ALERT_CIRCLE);
    private final StackPane bubbleContainer = new StackPane();

    // 复用的 6 种消息槽位
    private final VBox textBubble = new VBox(6);
    private final HBox quoteBox = new HBox(8);
    private final StackPane quoteThumbPane = new StackPane();
    private final ImageView quoteThumbView = new ImageView();
    private final StackPane quotePlayBadge = new StackPane();
    private final Label quoteAuthorLabel = new Label();
    private final Label quoteContentLabel = new Label();
    private final Label textContentLabel = new Label();

    private final StackPane imageBubble = new StackPane();
    private final ImageView imageContentView = new ImageView();
    private final Rectangle imageClip = new Rectangle();
    private final Label imageFallbackLabel = new Label("图片加载中...");
    private final StackPane imagePendingOverlay = new StackPane();

    private final StackPane videoBubble = new StackPane();
    private final ImageView videoThumbView = new ImageView();
    private final Rectangle videoClip = new Rectangle();
    private final StackPane videoPlayBadge = new StackPane();
    private final Label videoDurationLabel = new Label();
    private final StackPane videoPendingOverlay = new StackPane();

    private final HBox fileBubble = new HBox(10);
    private final Label fileNameLabel = new Label();
    private final Label fileSizeLabel = new Label();

    private final HBox voiceBubble = new HBox(8);
    private final FontIcon voiceIcon = new FontIcon(Feather.VOLUME_2);
    private final Label voiceDurationLabel = new Label();

    private final HBox callBubble = new HBox(10);
    private final StackPane callIconBadge = new StackPane();
    private final FontIcon callIcon = new FontIcon(Feather.PHONE);
    private final Label callTitleLabel = new Label();
    private final Label callSubLabel = new Label();

    private final ContextMenu contextMenu = new ContextMenu();
    private final MenuItem copyMenuItem = new MenuItem("复制文本");
    private final MenuItem quoteMenuItem = new MenuItem("引用回复");
    private final MenuItem deleteMenuItem = new MenuItem("删除消息");

    private MessageItemModel boundItem;
    private long mediaReqSeq = 0;
    private final ChangeListener<MessageStatus> statusListener = (obs, oldVal, newVal) -> updateStatusVisual(newVal);

    public MessageListCell(
            ListView<MessageItemModel> ownerListView,
            Consumer<MessageItemModel> onQuote,
            Consumer<MessageItemModel> onDelete,
            Consumer<MessageQuote> onJumpToQuote,
            javafx.beans.property.ObjectProperty<Long> highlightedMessageId) {
        this.ownerListView = ownerListView;
        this.onQuote = onQuote;
        this.onDelete = onDelete;
        this.onJumpToQuote = onJumpToQuote;
        this.highlightedMessageId = highlightedMessageId;

        setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
        setPadding(new Insets(4, 0, 4, 0));

        buildSkeleton();
        buildTextSlot();
        buildImageSlot();
        buildVideoSlot();
        buildFileSlot();
        buildVoiceSlot();
        buildCallSlot();
        buildContextMenu();
    }

    private void buildSkeleton() {
        timePillLabel.getStyleClass().add("ox-time-pill");
        timeDividerRow.setAlignment(Pos.CENTER);
        timeDividerRow.setPadding(new Insets(6, 0, 8, 0));
        timeDividerRow.getChildren().add(timePillLabel);
        timeDividerRow.setManaged(false);
        timeDividerRow.setVisible(false);

        senderLabel.getStyleClass().add("ox-msg-sender");
        senderLabel.setManaged(false);
        senderLabel.setVisible(false);

        pendingIcon.setIconSize(14);
        pendingIcon.getStyleClass().add("ox-status-pending-icon");
        pendingSpin.setByAngle(360);
        pendingSpin.setCycleCount(Animation.INDEFINITE);
        pendingSpin.setInterpolator(Interpolator.LINEAR);

        failedIcon.setIconSize(13);
        failedIcon.getStyleClass().add("ox-status-failed-icon");
        failedBadge.getStyleClass().add("ox-status-failed-badge");
        failedBadge.getChildren().add(failedIcon);
        failedBadge.setCursor(javafx.scene.Cursor.HAND);
        Tooltip.install(failedBadge, new Tooltip("发送失败，点击重发"));
        failedBadge.setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY && boundItem != null && boundItem.getStatus() == MessageStatus.FAILED) {
                e.consume();
                ChatStore.getInstance().resendFailedMessage(boundItem);
            }
        });

        statusBox.setAlignment(Pos.CENTER);
        statusBox.setMinWidth(22);
        statusBox.getChildren().addAll(pendingIcon, failedBadge);
        pendingIcon.setVisible(false);
        failedBadge.setVisible(false);

        bubbleLineBox.setAlignment(Pos.CENTER_LEFT);
        bubbleLineBox.getChildren().addAll(bubbleContainer, statusBox);

        configureQuoteWidget(
                standaloneQuoteBox,
                standaloneQuoteThumbPane,
                standaloneQuoteThumbView,
                standaloneQuotePlayBadge,
                standaloneQuoteAuthorLabel,
                standaloneQuoteContentLabel
        );
        standaloneQuoteBox.maxWidthProperty().bind(bubbleContainer.maxWidthProperty());

        colBox.getChildren().addAll(senderLabel, standaloneQuoteBox, bubbleLineBox);
        HBox.setHgrow(colBox, Priority.SOMETIMES);

        rowBox.setAlignment(Pos.TOP_LEFT);
        rowBox.setFillHeight(false);
        rowBox.getChildren().addAll(avatarView, colBox);

        rootBox.setFillWidth(true);
        rootBox.getChildren().addAll(timeDividerRow, rowBox);

        // 声明式限制气泡最大宽度为列表宽度的 66%，彻底避免累乘宽度漂移 Bug
        bubbleContainer.maxWidthProperty().bind(
                Bindings.max(180.0, ownerListView.widthProperty().subtract(130).multiply(0.72)));
    }

    private void buildTextSlot() {
        configureQuoteWidget(
                quoteBox,
                quoteThumbPane,
                quoteThumbView,
                quotePlayBadge,
                quoteAuthorLabel,
                quoteContentLabel
        );

        textContentLabel.setWrapText(true);
        textContentLabel.maxWidthProperty().bind(bubbleContainer.maxWidthProperty().subtract(28));

        textBubble.getChildren().addAll(quoteBox, textContentLabel);
        bubbleContainer.getChildren().add(textBubble);
    }

    private void configureQuoteWidget(
            HBox box,
            StackPane thumbPane,
            ImageView thumbView,
            StackPane playBadge,
            Label authorLabel,
            Label contentLabel) {
        thumbView.setFitWidth(38);
        thumbView.setFitHeight(38);
        thumbView.setPreserveRatio(false);
        thumbView.setSmooth(true);
        Rectangle thumbClip = new Rectangle(38, 38);
        thumbClip.setArcWidth(10);
        thumbClip.setArcHeight(10);
        thumbView.setClip(thumbClip);

        FontIcon playIcon = new FontIcon(Feather.PLAY);
        playIcon.setIconSize(13);
        playIcon.setIconColor(Color.WHITE);
        StackPane.setMargin(playIcon, new Insets(0, 0, 0, 1));
        playBadge.getChildren().add(playIcon);
        playBadge.setStyle("-fx-background-color: rgba(15, 23, 42, 0.48); -fx-background-radius: 5px;");
        playBadge.setVisible(false);

        thumbPane.setMinSize(38, 38);
        thumbPane.setPrefSize(38, 38);
        thumbPane.setMaxSize(38, 38);
        thumbPane.setStyle("-fx-background-color: #141923; -fx-background-radius: 5px; -fx-cursor: hand;");
        thumbPane.getChildren().addAll(thumbView, playBadge);
        thumbPane.setManaged(false);
        thumbPane.setVisible(false);
        Tooltip.install(thumbPane, new Tooltip("点击查看媒体"));

        thumbPane.setOnMouseClicked(e -> {
            if (e.getButton() != MouseButton.PRIMARY || e.getClickCount() != 1) {
                return;
            }
            MessageQuote q = boundItem != null && boundItem.getMetadata() != null
                    ? boundItem.getMetadata().getQuoteMessage()
                    : null;
            if (q == null || q.getContent() == null || q.getContent().isBlank()) {
                return;
            }
            e.consume();
            Stage owner = getScene() != null && getScene().getWindow() instanceof Stage s ? s : null;
            if (q.getType() == MessageType.IMAGE) {
                ImagePreviewDialog.show(owner, q.getContent());
            } else if (q.getType() == MessageType.VIDEO) {
                MessageMetadata meta = q.getContentMetadata();
                double w = meta != null && meta.getWidth() != null ? meta.getWidth() : 640;
                double h = meta != null && meta.getHeight() != null ? meta.getHeight() : 360;
                VideoPlayerStage.show(owner, q.getContent(), w, h);
            }
        });

        authorLabel.setMaxWidth(Double.MAX_VALUE);
        contentLabel.setWrapText(true);
        contentLabel.setMaxHeight(40);
        VBox textCol = new VBox(2, authorLabel, contentLabel);
        textCol.setAlignment(Pos.CENTER_LEFT);
        textCol.setMinWidth(0);
        HBox.setHgrow(textCol, Priority.ALWAYS);

        box.setAlignment(Pos.CENTER_LEFT);
        box.setStyle("-fx-cursor: hand;");
        box.getChildren().addAll(thumbPane, textCol);
        box.setManaged(false);
        box.setVisible(false);
        box.setOnMouseClicked(e -> {
            if (e.getButton() != MouseButton.PRIMARY || e.getClickCount() != 1) {
                return;
            }
            MessageQuote q = boundItem != null && boundItem.getMetadata() != null
                    ? boundItem.getMetadata().getQuoteMessage()
                    : null;
            if (q != null && onJumpToQuote != null) {
                e.consume();
                onJumpToQuote.accept(q);
            }
        });
    }

    private void buildImageSlot() {
        imageContentView.setPreserveRatio(false);
        imageContentView.setSmooth(true);
        imageClip.setArcWidth(18);
        imageClip.setArcHeight(18);
        imageContentView.setClip(imageClip);

        imageFallbackLabel.setStyle("-fx-text-fill: -ox-text-muted; -fx-font-size: 12px;");

        FontIcon imgSpinIcon = new FontIcon(Feather.UPLOAD_CLOUD);
        imgSpinIcon.setIconSize(13);
        imgSpinIcon.getStyleClass().add("ox-status-pending-icon");
        Label imgPendingText = new Label("上传中...");
        imgPendingText.getStyleClass().add("ox-media-pending-label");
        HBox imgPendingPill = new HBox(imgSpinIcon, imgPendingText);
        imgPendingPill.getStyleClass().add("ox-media-pending-pill");
        imgPendingPill.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        imagePendingOverlay.getChildren().add(imgPendingPill);
        imagePendingOverlay.getStyleClass().add("ox-media-pending-overlay");
        imagePendingOverlay.setVisible(false);

        imageBubble.setStyle("-fx-background-color: -ox-bg-pill; -fx-background-radius: 10px; " +
                "-fx-border-color: -ox-border; -fx-border-radius: 10px; -fx-cursor: hand;");
        imageBubble.getChildren().addAll(imageFallbackLabel, imageContentView, imagePendingOverlay);
        imageBubble.setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 1
                    && boundItem != null && boundItem.getStatus() != MessageStatus.PENDING) {
                Stage owner = getScene() != null && getScene().getWindow() instanceof Stage s ? s : null;
                ImagePreviewDialog.show(owner, boundItem.getContent());
            }
        });
        bubbleContainer.getChildren().add(imageBubble);
    }

    private void buildVideoSlot() {
        videoThumbView.setPreserveRatio(false);
        videoThumbView.setSmooth(true);
        videoClip.setArcWidth(18);
        videoClip.setArcHeight(18);
        videoThumbView.setClip(videoClip);

        FontIcon playIcon = new FontIcon(Feather.PLAY);
        playIcon.setIconSize(20);
        playIcon.getStyleClass().add("ox-video-play-icon");
        StackPane.setMargin(playIcon, new Insets(0, 0, 0, 2));
        videoPlayBadge.getChildren().add(playIcon);
        videoPlayBadge.getStyleClass().add("ox-video-play-badge");
        videoPlayBadge.setMaxSize(46, 46);
        videoPlayBadge.setMinSize(46, 46);

        videoDurationLabel.setStyle("-fx-background-color: rgba(15, 23, 42, 0.68); -fx-text-fill: #FFFFFF; " +
                "-fx-font-size: 11px; -fx-padding: 2px 6px; -fx-background-radius: 6px;");
        StackPane.setAlignment(videoDurationLabel, Pos.BOTTOM_RIGHT);
        StackPane.setMargin(videoDurationLabel, new Insets(0, 8, 8, 0));

        FontIcon vidSpinIcon = new FontIcon(Feather.UPLOAD_CLOUD);
        vidSpinIcon.setIconSize(13);
        vidSpinIcon.getStyleClass().add("ox-status-pending-icon");
        Label vidPendingText = new Label("上传中...");
        vidPendingText.getStyleClass().add("ox-media-pending-label");
        HBox vidPendingPill = new HBox(vidSpinIcon, vidPendingText);
        vidPendingPill.getStyleClass().add("ox-media-pending-pill");
        vidPendingPill.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        videoPendingOverlay.getChildren().add(vidPendingPill);
        videoPendingOverlay.getStyleClass().add("ox-media-pending-overlay");
        videoPendingOverlay.setVisible(false);

        videoBubble.setStyle("-fx-background-color: #141923; -fx-background-radius: 10px; -fx-cursor: hand;");
        videoBubble.getChildren().addAll(videoThumbView, videoPlayBadge, videoDurationLabel, videoPendingOverlay);
        videoBubble.setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 1
                    && boundItem != null && boundItem.getStatus() != MessageStatus.PENDING) {
                Stage owner = getScene() != null && getScene().getWindow() instanceof Stage s ? s : null;
                MessageMetadata meta = boundItem.getMetadata();
                double w = meta != null && meta.getWidth() != null ? meta.getWidth() : 640;
                double h = meta != null && meta.getHeight() != null ? meta.getHeight() : 360;
                VideoPlayerStage.show(owner, boundItem.getContent(), w, h);
            }
        });
        bubbleContainer.getChildren().add(videoBubble);
    }

    private void buildFileSlot() {
        StackPane iconBox = new StackPane();
        iconBox.getStyleClass().add("ox-file-icon-box");
        FontIcon fi = new FontIcon(Feather.FILE_TEXT);
        fi.setIconSize(19);
        fi.setIconColor(Color.web("#3B82F6"));
        iconBox.getChildren().add(fi);

        fileNameLabel.setStyle("-fx-font-size: 13.5px; -fx-font-weight: 600; -fx-text-fill: -ox-text-primary;");
        fileNameLabel.setMaxWidth(175);
        fileSizeLabel.setStyle("-fx-font-size: 11.5px; -fx-text-fill: -ox-text-muted;");

        VBox infoCol = new VBox(3, fileNameLabel, fileSizeLabel);
        infoCol.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(infoCol, Priority.ALWAYS);

        fileBubble.getStyleClass().add("ox-file-card");
        fileBubble.setAlignment(Pos.CENTER_LEFT);
        fileBubble.setMinWidth(220);
        fileBubble.setMaxWidth(260);
        fileBubble.getChildren().addAll(iconBox, infoCol);
        fileBubble.setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 1
                    && boundItem != null && boundItem.getContent() != null && boundItem.getContent().startsWith("http")) {
                downloadFile(boundItem);
            }
        });
        bubbleContainer.getChildren().add(fileBubble);
    }

    private void buildVoiceSlot() {
        voiceIcon.setIconSize(16);
        voiceBubble.setAlignment(Pos.CENTER_LEFT);
        voiceBubble.setMinWidth(88);
        voiceBubble.setStyle("-fx-cursor: hand;");
        voiceBubble.getChildren().addAll(voiceIcon, voiceDurationLabel);
        voiceBubble.setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 1
                    && boundItem != null && boundItem.getContent() != null) {
                playVoiceMessage(boundItem.getContent());
            }
        });
        bubbleContainer.getChildren().add(voiceBubble);
    }

    private void buildCallSlot() {
        callIcon.setIconSize(15);
        callIconBadge.getChildren().add(callIcon);

        callTitleLabel.setStyle("-fx-font-size: 13.5px; -fx-font-weight: 600;");
        callSubLabel.setStyle("-fx-font-size: 11.5px;");
        VBox callTextCol = new VBox(2, callTitleLabel, callSubLabel);
        callTextCol.setAlignment(Pos.CENTER_LEFT);

        callBubble.setAlignment(Pos.CENTER_LEFT);
        callBubble.setMinWidth(152);
        callBubble.getChildren().addAll(callIconBadge, callTextCol);
        bubbleContainer.getChildren().add(callBubble);
    }

    private void buildContextMenu() {
        contextMenu.getStyleClass().add("ox-context-menu");
        contextMenu.setAutoHide(true);

        FontIcon copyIcon = new FontIcon(Feather.COPY);
        copyIcon.setIconSize(14);
        copyMenuItem.setGraphic(copyIcon);
        copyMenuItem.getStyleClass().add("ox-menu-item");
        copyMenuItem.setOnAction(e -> {
            if (boundItem != null && boundItem.getContent() != null) {
                ClipboardContent cc = new ClipboardContent();
                cc.putString(boundItem.getContent());
                Clipboard.getSystemClipboard().setContent(cc);
            }
        });

        FontIcon quoteIcon = new FontIcon(Feather.CORNER_UP_LEFT);
        quoteIcon.setIconSize(14);
        quoteMenuItem.setGraphic(quoteIcon);
        quoteMenuItem.getStyleClass().add("ox-menu-item");
        quoteMenuItem.setOnAction(e -> {
            if (boundItem != null && onQuote != null) {
                onQuote.accept(boundItem);
            }
        });

        FontIcon deleteIcon = new FontIcon(Feather.TRASH_2);
        deleteIcon.setIconSize(14);
        deleteMenuItem.setGraphic(deleteIcon);
        deleteMenuItem.getStyleClass().addAll("ox-menu-item", "ox-menu-item-danger");
        deleteMenuItem.setOnAction(e -> {
            if (boundItem != null && onDelete != null) {
                onDelete.accept(boundItem);
            }
        });

        contextMenu.getItems().addAll(copyMenuItem, quoteMenuItem, new SeparatorMenuItem(), deleteMenuItem);
        contextMenu.setOnShowing(e -> {
            if (contextMenu.getScene() != null) {
                contextMenu.getScene().setFill(Color.TRANSPARENT);
                ThemeManager.attach(contextMenu.getScene());
                if (contextMenu.getScene().getRoot() != null
                        && !contextMenu.getScene().getRoot().getStyleClass().contains("ox-popup-root")) {
                    contextMenu.getScene().getRoot().getStyleClass().add("ox-popup-root");
                }
            }
        });

        bubbleContainer.setOnContextMenuRequested(e -> {
            if (boundItem == null) {
                return;
            }
            e.consume();
            if (activeContextMenu != null && activeContextMenu.isShowing()) {
                activeContextMenu.hide();
            }
            copyMenuItem.setVisible(boundItem.getType() == MessageType.TEXT);
            activeContextMenu = contextMenu;
            contextMenu.show(bubbleContainer, e.getScreenX(), e.getScreenY());
        });
    }

    @Override
    protected void updateItem(MessageItemModel item, boolean empty) {
        super.updateItem(item, empty);

        // 先解绑旧 Item 的监听器，彻底杜绝滚动内存泄漏
        if (this.boundItem != null) {
            this.boundItem.statusProperty().removeListener(statusListener);
            this.boundItem = null;
        }
        ++mediaReqSeq;

        if (empty || item == null) {
            pendingSpin.stop();
            pendingIcon.setVisible(false);
            failedBadge.setVisible(false);
            setGraphic(null);
            return;
        }

        this.boundItem = item;
        item.statusProperty().addListener(statusListener);

        // 1. 时间分割胶囊（5 分钟阈值）
        boolean showTime = shouldShowTimeDivider(item);
        timeDividerRow.setManaged(showTime);
        timeDividerRow.setVisible(showTime);
        if (showTime) {
            timePillLabel.setText(DateTimeFormatterUtil.formatChatTime(item.getTimestamp()));
        }

        // 2. 头像与左右对齐布局（同步更新节点顺序，不重建节点）
        boolean isSelf = item.isSelf();
        avatarView.setAvatar(item.getAvatar(), item.getName(), item.getSenderId() != null ? item.getSenderId() : item.getName());

        if (isSelf) {
            rowBox.setAlignment(Pos.TOP_RIGHT);
            colBox.setAlignment(Pos.TOP_RIGHT);
            bubbleLineBox.setAlignment(Pos.CENTER_RIGHT);
            if (rowBox.getChildren().get(0) != colBox) {
                rowBox.getChildren().setAll(colBox, avatarView);
            }
            if (bubbleLineBox.getChildren().get(0) != statusBox) {
                bubbleLineBox.getChildren().setAll(statusBox, bubbleContainer);
            }
            senderLabel.setManaged(false);
            senderLabel.setVisible(false);
        } else {
            rowBox.setAlignment(Pos.TOP_LEFT);
            colBox.setAlignment(Pos.TOP_LEFT);
            bubbleLineBox.setAlignment(Pos.CENTER_LEFT);
            if (rowBox.getChildren().get(0) != avatarView) {
                rowBox.getChildren().setAll(avatarView, colBox);
            }
            if (bubbleLineBox.getChildren().get(0) != bubbleContainer) {
                bubbleLineBox.getChildren().setAll(bubbleContainer, statusBox);
            }
            boolean showSender = item.getDeliveryMethod() == DeliveryMethod.GROUP
                    && item.getName() != null && !item.getName().isBlank();
            senderLabel.setManaged(showSender);
            senderLabel.setVisible(showSender);
            if (showSender) {
                senderLabel.setText(item.getName());
            }
        }

        // 3. 渲染具体消息槽位与非文本消息的独立引用条
        hideAllSlots();
        MessageType type = item.getType() != null ? item.getType() : MessageType.TEXT;
        MessageQuote topQuote = type != MessageType.TEXT && item.getMetadata() != null
                ? item.getMetadata().getQuoteMessage()
                : null;
        if (topQuote != null) {
            bindQuoteWidget(
                    item, topQuote, false, true,
                    standaloneQuoteBox, standaloneQuoteThumbPane, standaloneQuoteThumbView,
                    standaloneQuotePlayBadge, standaloneQuoteAuthorLabel, standaloneQuoteContentLabel
            );
        } else {
            standaloneQuoteBox.setManaged(false);
            standaloneQuoteBox.setVisible(false);
            standaloneQuoteThumbView.setImage(null);
        }

        switch (type) {
            case TEXT -> bindText(item, isSelf);
            case IMAGE -> bindImage(item);
            case VIDEO -> bindVideo(item);
            case FILE -> bindFile(item);
            case VOICE -> bindVoice(item, isSelf);
            case VOICE_CALL -> bindCall(item, isSelf, false);
            case VIDEO_CALL -> bindCall(item, isSelf, true);
            default -> bindText(item, isSelf);
        }

        // 4. 定位跳转闪烁高亮态
        bubbleContainer.getStyleClass().remove("ox-msg-highlighted");
        Long hlId = highlightedMessageId != null ? highlightedMessageId.get() : null;
        if (hlId != null && hlId.equals(item.getId())) {
            bubbleContainer.getStyleClass().add("ox-msg-highlighted");
        }

        // 5. 同步刷新发送状态
        updateStatusVisual(item.getStatus());

        setGraphic(rootBox);
    }

    private void hideAllSlots() {
        for (Node n : bubbleContainer.getChildren()) {
            n.setManaged(false);
            n.setVisible(false);
        }
    }

    private void showSlot(Node node) {
        node.setManaged(true);
        node.setVisible(true);
    }

    private void bindText(MessageItemModel item, boolean isSelf) {
        showSlot(textBubble);
        textBubble.getStyleClass().setAll(isSelf ? "ox-bubble-self" : "ox-bubble-other");
        textContentLabel.getStyleClass().setAll(isSelf ? "ox-bubble-text-self" : "ox-bubble-text-other");
        textContentLabel.setText(item.getContent() != null ? item.getContent() : "");

        MessageQuote q = item.getMetadata() != null ? item.getMetadata().getQuoteMessage() : null;
        if (q != null) {
            bindQuoteWidget(
                    item, q, isSelf, false,
                    quoteBox, quoteThumbPane, quoteThumbView,
                    quotePlayBadge, quoteAuthorLabel, quoteContentLabel
            );
        } else {
            quoteBox.setManaged(false);
            quoteBox.setVisible(false);
            quoteThumbView.setImage(null);
        }
    }

    private void bindQuoteWidget(
            MessageItemModel item,
            MessageQuote q,
            boolean isSelf,
            boolean standalone,
            HBox box,
            StackPane thumbPane,
            ImageView thumbView,
            StackPane playBadge,
            Label authorLabel,
            Label contentLabel) {
        box.setManaged(true);
        box.setVisible(true);
        if (standalone) {
            box.getStyleClass().setAll("ox-quote-standalone");
            authorLabel.getStyleClass().setAll("ox-quote-author");
            contentLabel.getStyleClass().setAll("ox-quote-text");
        } else {
            box.getStyleClass().setAll(isSelf ? "ox-quote-box-self" : "ox-quote-box");
            authorLabel.getStyleClass().setAll(isSelf ? "ox-quote-author-self" : "ox-quote-author");
            contentLabel.getStyleClass().setAll(isSelf ? "ox-quote-text-self" : "ox-quote-text");
        }
        authorLabel.setText(q.getName() != null && !q.getName().isBlank() ? q.getName() : "引用消息");
        contentLabel.setText(formatQuoteSummary(q));

        boolean isImg = q.getType() == MessageType.IMAGE && q.getContent() != null && !q.getContent().isBlank();
        boolean isVid = q.getType() == MessageType.VIDEO;
        if (!isImg && !isVid) {
            thumbPane.setManaged(false);
            thumbPane.setVisible(false);
            thumbView.setImage(null);
            return;
        }
        thumbPane.setManaged(true);
        thumbPane.setVisible(true);
        playBadge.setVisible(isVid);

        String thumbUrl = isImg
                ? q.getContent()
                : (q.getContentMetadata() != null ? q.getContentMetadata().getThumbnailUrl() : null);
        if (thumbUrl == null || thumbUrl.isBlank()) {
            thumbView.setImage(null);
            return;
        }
        final long token = mediaReqSeq;
        Image cached = MediaCache.getCached(thumbUrl, false, 38, 38);
        if (cached != null) {
            thumbView.setImage(cached);
        } else {
            thumbView.setImage(null);
            MediaCache.load(thumbUrl, false, 38, 38, img -> {
                if (token == mediaReqSeq && boundItem == item) {
                    thumbView.setImage(img);
                }
            }, null);
        }
    }

    private void bindImage(MessageItemModel item) {
        showSlot(imageBubble);
        MessageMetadata meta = item.getMetadata();
        double rawW = meta != null && meta.getWidth() != null ? meta.getWidth() : 160;
        double rawH = meta != null && meta.getHeight() != null ? meta.getHeight() : 120;
        double[] box = calcFitSize(rawW, rawH, IMG_MAX_W, IMG_MAX_H);

        imageBubble.setMinSize(box[0], box[1]);
        imageBubble.setPrefSize(box[0], box[1]);
        imageBubble.setMaxSize(box[0], box[1]);
        imageContentView.setFitWidth(box[0]);
        imageContentView.setFitHeight(box[1]);
        imageClip.setWidth(box[0]);
        imageClip.setHeight(box[1]);

        String url = item.getContent();
        final long token = mediaReqSeq;
        Image cached = MediaCache.getCached(url, false, box[0], box[1]);
        if (cached != null) {
            imageContentView.setImage(cached);
            imageContentView.setVisible(true);
            imageFallbackLabel.setVisible(false);
        } else {
            imageContentView.setImage(null);
            imageContentView.setVisible(false);
            imageFallbackLabel.setText("加载中...");
            imageFallbackLabel.setVisible(true);
            MediaCache.load(url, false, box[0], box[1], img -> {
                if (token == mediaReqSeq && boundItem == item) {
                    imageContentView.setImage(img);
                    imageContentView.setVisible(true);
                    imageFallbackLabel.setVisible(false);
                }
            }, () -> {
                if (token == mediaReqSeq && boundItem == item) {
                    imageFallbackLabel.setText("图片加载失败");
                    imageFallbackLabel.setVisible(true);
                }
            });
        }
    }

    private void bindVideo(MessageItemModel item) {
        showSlot(videoBubble);
        MessageMetadata meta = item.getMetadata();
        double rawW = meta != null && meta.getWidth() != null ? meta.getWidth() : 240;
        double rawH = meta != null && meta.getHeight() != null ? meta.getHeight() : 160;
        double maxW = rawW > rawH ? VIDEO_MAX_H * 1.45 : VIDEO_MAX_H * 0.72;
        double[] box = calcFitSize(rawW, rawH, maxW, VIDEO_MAX_H);

        videoBubble.setMinSize(box[0], box[1]);
        videoBubble.setPrefSize(box[0], box[1]);
        videoBubble.setMaxSize(box[0], box[1]);
        videoThumbView.setFitWidth(box[0]);
        videoThumbView.setFitHeight(box[1]);
        videoClip.setWidth(box[0]);
        videoClip.setHeight(box[1]);

        String dur = meta != null && meta.getDurationDesc() != null ? meta.getDurationDesc() : "";
        videoDurationLabel.setVisible(!dur.isEmpty());
        videoDurationLabel.setText(dur);

        String thumbUrl = meta != null ? meta.getThumbnailUrl() : null;
        if (item.getLocalThumbnail() != null && (thumbUrl == null || thumbUrl.isBlank())) {
            videoThumbView.setImage(item.getLocalThumbnail());
            return;
        }
        final long token = mediaReqSeq;
        Image cached = MediaCache.getCached(thumbUrl, false, box[0], box[1]);
        if (cached != null) {
            videoThumbView.setImage(cached);
        } else {
            videoThumbView.setImage(null);
            MediaCache.load(thumbUrl, false, box[0], box[1], img -> {
                if (token == mediaReqSeq && boundItem == item) {
                    videoThumbView.setImage(img);
                }
            }, null);
        }
    }

    private void bindFile(MessageItemModel item) {
        showSlot(fileBubble);
        MessageMetadata meta = item.getMetadata();
        fileNameLabel.setText(meta != null && meta.getName() != null ? meta.getName() : "未知文件");
        fileSizeLabel.setText(meta != null && meta.getSizeDesc() != null ? meta.getSizeDesc() : "点击下载");
    }

    private void bindVoice(MessageItemModel item, boolean isSelf) {
        showSlot(voiceBubble);
        voiceBubble.getStyleClass().setAll(isSelf ? "ox-bubble-self" : "ox-bubble-other");
        MessageMetadata meta = item.getMetadata();
        long sec = meta != null && meta.getDuration() != null ? meta.getDuration() : 1;
        voiceDurationLabel.setText(sec + "\"");
        voiceDurationLabel.getStyleClass().setAll(isSelf ? "ox-bubble-text-self" : "ox-bubble-text-other");
        voiceIcon.setIconColor(isSelf ? Color.WHITE : Color.web("#3B82F6"));
    }

    private void bindCall(MessageItemModel item, boolean isSelf, boolean isVideo) {
        showSlot(callBubble);
        callBubble.getStyleClass().setAll(isSelf ? "ox-call-bubble-self" : "ox-call-bubble-other");

        MessageMetadata meta = item.getMetadata();
        CallStatus cs = meta != null ? meta.getCallStatus() : CallStatus.COMPLETED;
        String dur = meta != null ? meta.getDurationDesc() : null;
        String typeLabel = isVideo ? "视频通话" : "语音通话";

        String title;
        Feather iconCode = isVideo ? Feather.VIDEO : Feather.PHONE;
        String badgeCls;
        String iconCls;

        if (cs == CallStatus.COMPLETED) {
            title = (dur != null && !dur.isBlank()) ? "通话时长 " + dur : "通话已结束";
            badgeCls = isSelf ? "ox-call-badge-self" : "ox-call-badge-other";
            iconCls = isSelf ? "ox-call-icon-self" : "ox-call-icon-accent";
        } else if (cs == CallStatus.CANCELLED) {
            title = isSelf ? "已取消" : "对方已取消";
            badgeCls = isSelf ? "ox-call-badge-self-cancelled" : "ox-call-badge-muted";
            iconCls = isSelf ? "ox-call-icon-self" : "ox-call-icon-muted";
        } else if (cs == CallStatus.REFUSED) {
            title = isSelf ? "对方已拒接" : "已拒接";
            iconCode = Feather.X_CIRCLE;
            badgeCls = isSelf ? "ox-call-badge-self-danger" : "ox-call-badge-danger";
            iconCls = isSelf ? "ox-call-icon-self" : "ox-call-icon-danger";
        } else if (cs == CallStatus.INTERRUPTED) {
            title = "通话中断";
            iconCode = Feather.WIFI_OFF;
            badgeCls = isSelf ? "ox-call-badge-self-danger" : "ox-call-badge-danger";
            iconCls = isSelf ? "ox-call-icon-self" : "ox-call-icon-danger";
        } else {
            title = typeLabel;
            badgeCls = isSelf ? "ox-call-badge-self" : "ox-call-badge-other";
            iconCls = isSelf ? "ox-call-icon-self" : "ox-call-icon-accent";
        }

        callIconBadge.getStyleClass().setAll(badgeCls);
        callIcon.setIconCode(iconCode);
        callIcon.setIconSize(16);
        callIcon.getStyleClass().setAll("ikonli-font-icon", iconCls);
        callTitleLabel.setText(title);
        callSubLabel.setText(typeLabel);

        if (isSelf) {
            callTitleLabel.setStyle("-fx-font-size: 13.5px; -fx-font-weight: 600; -fx-text-fill: #FFFFFF;");
            callSubLabel.setStyle("-fx-font-size: 11.5px; -fx-text-fill: rgba(255,255,255,0.82);");
        } else {
            callTitleLabel.setStyle("-fx-font-size: 13.5px; -fx-font-weight: 600; -fx-text-fill: -ox-bubble-other-text;");
            callSubLabel.setStyle("-fx-font-size: 11.5px; -fx-text-fill: -ox-text-secondary;");
        }
    }

    private void updateStatusVisual(MessageStatus st) {
        if (boundItem == null || !boundItem.isSelf()) {
            pendingSpin.stop();
            pendingIcon.setVisible(false);
            failedBadge.setVisible(false);
            imagePendingOverlay.setVisible(false);
            videoPendingOverlay.setVisible(false);
            return;
        }
        boolean isPending = st == MessageStatus.PENDING || st == MessageStatus.SENT;
        boolean isFailed = st == MessageStatus.FAILED;
        pendingIcon.setVisible(isPending);
        if (isPending) {
            if (pendingSpin.getStatus() != Animation.Status.RUNNING) {
                pendingSpin.play();
            }
        } else {
            pendingSpin.stop();
            pendingIcon.setRotate(0);
        }
        failedBadge.setVisible(isFailed);
        imagePendingOverlay.setVisible(boundItem.getType() == MessageType.IMAGE && st == MessageStatus.PENDING);
        videoPendingOverlay.setVisible(boundItem.getType() == MessageType.VIDEO && st == MessageStatus.PENDING);
        videoPlayBadge.setVisible(!(boundItem.getType() == MessageType.VIDEO && st == MessageStatus.PENDING));
    }

    private boolean shouldShowTimeDivider(MessageItemModel item) {
        int idx = getIndex();
        if (idx < 0 || item.getTimestamp() <= 0) {
            return false;
        }
        if (idx == 0) {
            return true;
        }
        var items = ownerListView.getItems();
        if (idx - 1 >= items.size()) {
            return false;
        }
        MessageItemModel prev = items.get(idx - 1);
        return prev == null || prev.getTimestamp() <= 0 || (item.getTimestamp() - prev.getTimestamp() > TIME_GAP_MS);
    }

    private static double[] calcFitSize(double w, double h, double maxW, double maxH) {
        if (w <= 0 || h <= 0) {
            return new double[]{160, 120};
        }
        double scale = Math.min(Math.min(maxW / w, maxH / h), 1.0);
        return new double[]{
                Math.max(56, Math.round(w * scale)),
                Math.max(56, Math.round(h * scale))
        };
    }

    private static String formatQuoteSummary(MessageQuote q) {
        if (q.getType() == null || q.getType() == MessageType.TEXT) {
            return q.getContent() != null ? q.getContent() : "";
        }
        return switch (q.getType()) {
            case IMAGE -> "[图片] 点击缩略图查看";
            case VIDEO -> "[视频]" + (q.getContentMetadata() != null && q.getContentMetadata().getDurationDesc() != null
                    ? " " + q.getContentMetadata().getDurationDesc() : "") + " 点击播放";
            case VOICE -> "[语音]";
            case FILE -> "[文件] " + (q.getContentMetadata() != null && q.getContentMetadata().getName() != null
                    ? q.getContentMetadata().getName() : "");
            case VOICE_CALL -> "[语音通话]";
            case VIDEO_CALL -> "[视频通话]";
            default -> "[消息]";
        };
    }

    private void playVoiceMessage(String url) {
        try {
            if (activeVoicePlayer != null) {
                activeVoicePlayer.stop();
                activeVoicePlayer.dispose();
                activeVoicePlayer = null;
            }
            if (activeVoiceProxyUri != null) {
                LocalMediaProxy.getInstance().unregister(activeVoiceProxyUri);
                activeVoiceProxyUri = null;
            }
            String playable = url;
            if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                playable = LocalMediaProxy.getInstance().register(url);
                activeVoiceProxyUri = playable;
            }
            Media media = new Media(playable);
            activeVoicePlayer = new MediaPlayer(media);
            activeVoicePlayer.setOnEndOfMedia(() -> {
                if (activeVoiceProxyUri != null) {
                    LocalMediaProxy.getInstance().unregister(activeVoiceProxyUri);
                    activeVoiceProxyUri = null;
                }
            });
            activeVoicePlayer.play();
        } catch (Exception e) {
            log.warn("Play voice failed: {}", e.getMessage());
        }
    }

    private void downloadFile(MessageItemModel item) {
        FileChooser chooser = new FileChooser();
        String suggested = item.getMetadata() != null && item.getMetadata().getName() != null
                ? item.getMetadata().getName()
                : "download.bin";
        chooser.setInitialFileName(suggested);
        File target = chooser.showSaveDialog(getScene() != null ? getScene().getWindow() : null);
        if (target == null) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                Request req = new Request.Builder().url(item.getContent()).get().build();
                try (Response resp = OKHttpClientHelper.getInstance().rawClient().newCall(req).execute()) {
                    ResponseBody body = resp.body();
                    if (resp.isSuccessful() && body != null) {
                        Files.write(target.toPath(), body.bytes());
                        log.info("Downloaded file to {}", target.getAbsolutePath());
                    }
                }
            } catch (Exception e) {
                log.error("Download file failed", e);
            }
        });
    }
}
