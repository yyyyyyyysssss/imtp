package org.imtp.desktop.ui.components;

import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Bounds;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.*;
import javafx.scene.layout.*;
import javafx.stage.FileChooser;
import javafx.stage.Popup;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.MessageType;
import org.imtp.common.packet.MessageQuote;
import org.imtp.desktop.storage.AppSettingsStore;
import org.imtp.desktop.store.MessageItemModel;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 现代化三层结构输入区（彻底抛弃 RichTextArea 大坑）：
 * 1. 顶部引用预览条（Quote Bar）
 * 2. 中部待发送附件预览队列（支持选文件 / Ctrl+V 粘贴剪贴板截图 / 拖拽文件）
 * 3. 底部原生 TextArea（Enter 发送 / Shift+Enter 换行）+ 轻量 Unicode Emoji 面板 + 音视频通话按钮
 */
@Slf4j
public class MessageComposer extends VBox {

    private static final String[] QUICK_EMOJIS = {
            "😀", "😄", "😁", "😂", "🤣", "😊", "😇", "🙂",
            "😉", "😍", "🥰", "😘", "😋", "😜", "🤪", "🤔",
            "🤫", "🤭", "😏", "😌", "😴", "😷", "🤯", "🥳",
            "😎", "😭", "😤", "😡", "😱", "😳", "🥺", "🤝",
            "👍", "👎", "👏", "🙏", "💪", "👌", "✌️", "🎉",
            "❤️", "🧡", "💛", "💚", "💙", "💜", "🔥", "✨",
            "⭐", "💯", "🚀", "💡", "📌", "☕", "🍀", "🎵"
    };

    private final VBox card = new VBox(8);
    private final HBox quoteBar = new HBox(8);
    private final StackPane quoteThumbPane = new StackPane();
    private final ImageView quoteThumbView = new ImageView();
    private final StackPane quoteThumbPlayBadge = new StackPane();
    private final Label quoteLabel = new Label();
    private final FlowPane attachmentTray = new FlowPane(8, 8);
    private final TextArea inputArea = new TextArea();
    private final Button voiceCallBtn = new Button();
    private final Button videoCallBtn = new Button();

    private final ObservableList<File> pendingAttachments = FXCollections.observableArrayList();
    private MessageQuote activeQuote;

    private final BiConsumer<String, MessageQuote> onSendText;
    private final BiConsumer<List<File>, MessageQuote> onSendFiles;
    private final Consumer<Boolean> onStartCall; // true = video, false = voice

    private Popup emojiPopup;

    public MessageComposer(
            BiConsumer<String, MessageQuote> onSendText,
            BiConsumer<List<File>, MessageQuote> onSendFiles,
            Consumer<Boolean> onStartCall) {
        this.onSendText = onSendText;
        this.onSendFiles = onSendFiles;
        this.onStartCall = onStartCall;

        getStyleClass().add("ox-composer-wrap");
        card.getStyleClass().add("ox-composer-card");

        buildQuoteBar();
        buildAttachmentTray();
        buildToolbarAndInput();

        getChildren().add(card);
        setupDragAndDrop();
    }

    public void setCallButtonsVisible(boolean visible) {
        voiceCallBtn.setManaged(visible);
        voiceCallBtn.setVisible(visible);
        videoCallBtn.setManaged(visible);
        videoCallBtn.setVisible(visible);
    }

    public void setQuote(MessageItemModel target) {
        if (target == null) {
            clearQuote();
            return;
        }
        MessageQuote q = new MessageQuote();
        q.setId(target.getId());
        q.setSeq(target.getSeq() > 0 ? target.getSeq() : null);
        q.setType(target.getType() != null ? target.getType() : MessageType.TEXT);
        q.setName(target.getName());
        q.setContent(target.getContent());
        q.setSelf(target.isSelf());
        q.setContentMetadata(target.getMetadata());
        this.activeQuote = q;

        String preview = formatQuotePreview(q);
        quoteLabel.setText("回复 " + (q.getName() != null ? q.getName() : "消息") + "：" + preview);
        updateQuoteThumb(q, target.getLocalThumbnail());
        quoteBar.setManaged(true);
        quoteBar.setVisible(true);
        inputArea.requestFocus();
    }

    private String formatQuotePreview(MessageQuote q) {
        if (q.getType() == null || q.getType() == MessageType.TEXT) {
            return q.getContent() != null ? q.getContent() : "";
        }
        return switch (q.getType()) {
            case IMAGE -> "[图片]";
            case VIDEO -> "[视频]" + (q.getContentMetadata() != null && q.getContentMetadata().getDurationDesc() != null
                    ? " " + q.getContentMetadata().getDurationDesc() : "");
            case VOICE -> "[语音]";
            case FILE -> "[文件] " + (q.getContentMetadata() != null && q.getContentMetadata().getName() != null
                    ? q.getContentMetadata().getName() : "");
            case VOICE_CALL -> "[语音通话]";
            case VIDEO_CALL -> "[视频通话]";
            default -> "[消息]";
        };
    }

    private void updateQuoteThumb(MessageQuote q, Image localVideoThumb) {
        boolean isImg = q.getType() == MessageType.IMAGE && q.getContent() != null && !q.getContent().isBlank();
        boolean isVid = q.getType() == MessageType.VIDEO;
        if (!isImg && !isVid) {
            quoteThumbPane.setManaged(false);
            quoteThumbPane.setVisible(false);
            quoteThumbView.setImage(null);
            return;
        }
        quoteThumbPane.setManaged(true);
        quoteThumbPane.setVisible(true);
        quoteThumbPlayBadge.setVisible(isVid);
        String url = isImg
                ? q.getContent()
                : (q.getContentMetadata() != null ? q.getContentMetadata().getThumbnailUrl() : null);
        if (isVid && localVideoThumb != null && (url == null || url.isBlank())) {
            quoteThumbView.setImage(localVideoThumb);
            return;
        }
        if (url != null && !url.isBlank()) {
            Image cached = org.imtp.desktop.media.MediaCache.getCached(url, false, 32, 32);
            if (cached != null) {
                quoteThumbView.setImage(cached);
            } else {
                quoteThumbView.setImage(null);
                org.imtp.desktop.media.MediaCache.load(url, false, 32, 32, img -> {
                    if (activeQuote == q) {
                        quoteThumbView.setImage(img);
                    }
                }, null);
            }
        } else {
            quoteThumbView.setImage(null);
        }
    }

    public void clearQuote() {
        this.activeQuote = null;
        quoteThumbView.setImage(null);
        quoteThumbPane.setManaged(false);
        quoteThumbPane.setVisible(false);
        quoteBar.setManaged(false);
        quoteBar.setVisible(false);
    }

    public void addAttachmentFiles(List<File> files) {
        if (files == null || files.isEmpty()) {
            return;
        }
        for (File f : files) {
            if (f != null && f.exists() && f.isFile() && !pendingAttachments.contains(f)) {
                pendingAttachments.add(f);
            }
        }
        javafx.application.Platform.runLater(() -> {
            inputArea.requestFocus();
            inputArea.positionCaret(inputArea.getLength());
        });
    }

    private void buildQuoteBar() {
        quoteBar.getStyleClass().add("ox-quote-box");
        quoteBar.setAlignment(Pos.CENTER_LEFT);

        quoteThumbView.setFitWidth(30);
        quoteThumbView.setFitHeight(30);
        quoteThumbView.setPreserveRatio(false);
        quoteThumbView.setSmooth(true);
        javafx.scene.shape.Rectangle thumbClip = new javafx.scene.shape.Rectangle(30, 30);
        thumbClip.setArcWidth(8);
        thumbClip.setArcHeight(8);
        quoteThumbView.setClip(thumbClip);

        FontIcon playIcon = new FontIcon(Feather.PLAY);
        playIcon.setIconSize(11);
        playIcon.setIconColor(javafx.scene.paint.Color.WHITE);
        quoteThumbPlayBadge.getChildren().add(playIcon);
        quoteThumbPlayBadge.setStyle("-fx-background-color: rgba(15, 23, 42, 0.45); -fx-background-radius: 4px;");
        quoteThumbPlayBadge.setVisible(false);

        quoteThumbPane.setMinSize(30, 30);
        quoteThumbPane.setPrefSize(30, 30);
        quoteThumbPane.setMaxSize(30, 30);
        quoteThumbPane.setStyle("-fx-background-color: #141923; -fx-background-radius: 4px;");
        quoteThumbPane.getChildren().addAll(quoteThumbView, quoteThumbPlayBadge);
        quoteThumbPane.setManaged(false);
        quoteThumbPane.setVisible(false);

        quoteLabel.setStyle("-fx-font-size: 12px; -fx-text-fill: -ox-text-secondary;");
        quoteLabel.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(quoteLabel, Priority.ALWAYS);

        Button closeBtn = new Button();
        closeBtn.getStyleClass().add("ox-icon-btn");
        closeBtn.setGraphic(new FontIcon(Feather.X));
        closeBtn.setMinSize(22, 22);
        closeBtn.setPrefSize(22, 22);
        closeBtn.setOnAction(e -> clearQuote());

        quoteBar.getChildren().addAll(quoteThumbPane, quoteLabel, closeBtn);
        quoteBar.setManaged(false);
        quoteBar.setVisible(false);
        card.getChildren().add(quoteBar);
    }

    private void buildAttachmentTray() {
        attachmentTray.setManaged(false);
        attachmentTray.setVisible(false);
        attachmentTray.setPadding(new Insets(2, 0, 2, 0));

        pendingAttachments.addListener((ListChangeListener<File>) c -> rebuildAttachmentChips());
        card.getChildren().add(attachmentTray);
    }

    private void rebuildAttachmentChips() {
        attachmentTray.getChildren().clear();
        boolean has = !pendingAttachments.isEmpty();
        attachmentTray.setManaged(has);
        attachmentTray.setVisible(has);
        for (File f : pendingAttachments) {
            HBox chip = new HBox(7);
            chip.getStyleClass().add("ox-attachment-chip");
            chip.setAlignment(Pos.CENTER_LEFT);

            if (isImageFile(f)) {
                ImageView thumb = new ImageView(new Image(f.toURI().toString(), 48, 48, true, true, true));
                thumb.setFitWidth(32);
                thumb.setFitHeight(32);
                thumb.setPreserveRatio(true);
                chip.getChildren().add(thumb);
            } else {
                FontIcon icon = new FontIcon(Feather.PAPERCLIP);
                icon.setIconSize(15);
                chip.getChildren().add(icon);
            }

            Label name = new Label(f.getName());
            name.setMaxWidth(130);
            name.setStyle("-fx-font-size: 12px; -fx-text-fill: -ox-text-primary;");

            Button remove = new Button();
            remove.setGraphic(new FontIcon(Feather.X));
            remove.setStyle("-fx-background-color: transparent; -fx-padding: 2px; -fx-cursor: hand;");
            remove.setOnAction(e -> pendingAttachments.remove(f));

            chip.getChildren().addAll(name, remove);
            attachmentTray.getChildren().add(chip);
        }
    }

    private void buildToolbarAndInput() {
        HBox toolbar = new HBox(4);
        toolbar.setAlignment(Pos.CENTER_LEFT);

        Button emojiBtn = toolIconBtn(Feather.SMILE, "表情");
        emojiBtn.setOnAction(e -> toggleEmojiPopup(emojiBtn));

        Button imageBtn = toolIconBtn(Feather.IMAGE, "发送图片 / 视频");
        imageBtn.setOnAction(e -> pickFiles(true));

        Button fileBtn = toolIconBtn(Feather.FOLDER, "发送文件");
        fileBtn.setOnAction(e -> pickFiles(false));

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        voiceCallBtn.getStyleClass().add("ox-icon-btn");
        voiceCallBtn.setGraphic(new FontIcon(Feather.PHONE));
        voiceCallBtn.setTooltip(new Tooltip("发起语音通话"));
        voiceCallBtn.setOnAction(e -> {
            if (onStartCall != null) {
                onStartCall.accept(false);
            }
        });

        videoCallBtn.getStyleClass().add("ox-icon-btn");
        videoCallBtn.setGraphic(new FontIcon(Feather.VIDEO));
        videoCallBtn.setTooltip(new Tooltip("发起视频通话"));
        videoCallBtn.setOnAction(e -> {
            if (onStartCall != null) {
                onStartCall.accept(true);
            }
        });

        toolbar.getChildren().addAll(emojiBtn, imageBtn, fileBtn, spacer, voiceCallBtn, videoCallBtn);

        inputArea.getStyleClass().add("ox-composer-textarea");
        inputArea.setPromptText("输入消息... (Enter 发送，Shift+Enter 换行，支持粘贴截图或拖拽文件)");
        inputArea.setWrapText(true);
        inputArea.setPrefRowCount(2);
        inputArea.setMinHeight(46);
        inputArea.setMaxHeight(120);

        // 根据行数自动平滑调整输入框高度，并同步聚焦外框高亮与光标闪烁
        inputArea.focusedProperty().addListener((obs, wasFocused, isFocused) -> {
            card.getStyleClass().remove("is-focused");
            if (isFocused) {
                card.getStyleClass().add("is-focused");
                ensureCaretVisible();
            }
        });
        inputArea.addEventHandler(MouseEvent.MOUSE_PRESSED, e -> {
            if (!inputArea.isFocused()) {
                inputArea.requestFocus();
            }
            ensureCaretVisible();
        });
        // 点击输入卡片空白区域也自动聚焦到输入框并显示光标
        card.addEventHandler(MouseEvent.MOUSE_PRESSED, e -> {
            if (e.getTarget() == card) {
                inputArea.requestFocus();
                inputArea.positionCaret(inputArea.getLength());
                ensureCaretVisible();
            }
        });
        inputArea.textProperty().addListener((obs, oldText, newText) -> {
            int lines = newText == null ? 1 : Math.min(5, Math.max(2, newText.split("\n", -1).length));
            inputArea.setPrefRowCount(lines);
        });

        // 拦截 Enter / Ctrl+Enter 发送（实时联动设置项）、Ctrl+V 粘贴剪贴板截图
        inputArea.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ENTER) {
                boolean ctrlMode = AppSettingsStore.get().isSendWithCtrlEnter();
                boolean shouldSend = ctrlMode
                        ? (event.isControlDown() || event.isShortcutDown())
                        : (!event.isShiftDown() && !event.isControlDown() && !event.isShortcutDown());
                if (shouldSend) {
                    event.consume();
                    triggerSend();
                    return;
                }
            }
            if (event.getCode() == KeyCode.V && (event.isControlDown() || event.isShortcutDown())) {
                if (tryPasteClipboardMedia()) {
                    event.consume();
                }
            }
        });

        Button sendBtn = new Button("发送");
        sendBtn.getStyleClass().add("ox-send-btn");
        FontIcon sendIcon = new FontIcon(Feather.SEND);
        sendIcon.setIconSize(13);
        sendIcon.setIconColor(javafx.scene.paint.Color.WHITE);
        sendBtn.setGraphic(sendIcon);
        sendBtn.setGraphicTextGap(6);
        sendBtn.setOnAction(e -> triggerSend());

        Label hintLabel = new Label();
        hintLabel.setStyle("-fx-font-size: 11px; -fx-text-fill: -ox-text-muted;");
        Runnable syncHint = () -> {
            boolean ctrlMode = AppSettingsStore.get().isSendWithCtrlEnter();
            hintLabel.setText(ctrlMode ? "Ctrl+Enter 发送 · Enter 换行" : "Enter 发送 · Shift+Enter 换行");
            inputArea.setPromptText(ctrlMode
                    ? "输入消息... (Ctrl+Enter 发送，支持粘贴截图或拖拽文件)"
                    : "输入消息... (Enter 发送，Shift+Enter 换行，支持粘贴截图或拖拽文件)");
        };
        syncHint.run();
        AppSettingsStore.addListener(s -> javafx.application.Platform.runLater(syncHint));
        Region bottomSpacer = new Region();
        HBox.setHgrow(bottomSpacer, Priority.ALWAYS);

        HBox footer = new HBox(8, hintLabel, bottomSpacer, sendBtn);
        footer.setAlignment(Pos.CENTER_RIGHT);

        card.getChildren().addAll(toolbar, inputArea, footer);
    }

    private void triggerSend() {
        String text = inputArea.getText() != null ? inputArea.getText().trim() : "";
        List<File> files = new ArrayList<>(pendingAttachments);
        MessageQuote quote = this.activeQuote;

        if (text.isEmpty() && files.isEmpty()) {
            return;
        }
        inputArea.clear();
        pendingAttachments.clear();
        clearQuote();

        if (!files.isEmpty() && onSendFiles != null) {
            onSendFiles.accept(files, text.isEmpty() ? quote : null);
        }
        if (!text.isEmpty() && onSendText != null) {
            onSendText.accept(text, quote);
        }
        javafx.application.Platform.runLater(() -> {
            inputArea.requestFocus();
            inputArea.positionCaret(0);
        });
    }

    private boolean tryPasteClipboardMedia() {
        Clipboard cb = Clipboard.getSystemClipboard();
        if (cb.hasFiles() && !cb.getFiles().isEmpty()) {
            addAttachmentFiles(cb.getFiles());
            return true;
        }
        if (cb.hasImage()) {
            Image img = cb.getImage();
            if (img != null) {
                try {
                    File tmp = File.createTempFile("imtp-paste-" + UUID.randomUUID().toString().substring(0, 8), ".png");
                    tmp.deleteOnExit();
                    BufferedImage bi = SwingFXUtils.fromFXImage(img, null);
                    ImageIO.write(bi, "png", tmp);
                    pendingAttachments.add(tmp);
                    return true;
                } catch (Exception e) {
                    log.warn("Paste clipboard image failed", e);
                }
            }
        }
        return false;
    }

    private void setupDragAndDrop() {
        setOnDragOver(event -> {
            if (event.getDragboard().hasFiles()) {
                event.acceptTransferModes(TransferMode.COPY);
            }
            event.consume();
        });
        setOnDragDropped(event -> {
            Dragboard db = event.getDragboard();
            boolean ok = false;
            if (db.hasFiles()) {
                addAttachmentFiles(db.getFiles());
                ok = true;
            }
            event.setDropCompleted(ok);
            event.consume();
        });
    }

    private void pickFiles(boolean mediaOnly) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(mediaOnly ? "选择图片或视频" : "选择文件");
        if (mediaOnly) {
            chooser.getExtensionFilters().add(
                    new FileChooser.ExtensionFilter("图片与视频", "*.png", "*.jpg", "*.jpeg", "*.gif", "*.webp", "*.mp4", "*.mov"));
        }
        List<File> files = chooser.showOpenMultipleDialog(getScene() != null ? getScene().getWindow() : null);
        addAttachmentFiles(files);
    }

    private void toggleEmojiPopup(Button anchor) {
        if (emojiPopup != null && emojiPopup.isShowing()) {
            emojiPopup.hide();
            return;
        }
        if (emojiPopup == null) {
            emojiPopup = new Popup();
            emojiPopup.setAutoHide(true);

            GridPane grid = new GridPane();
            grid.setHgap(4);
            grid.setVgap(4);
            grid.setPadding(new Insets(10));
            grid.setStyle("-fx-background-color: -ox-bg-surface; -fx-border-color: -ox-border-strong; " +
                    "-fx-border-radius: 14px; -fx-background-radius: 14px; " +
                    "-fx-effect: dropshadow(gaussian, rgba(15,23,42,0.18), 18, 0, 0, 6);");

            int cols = 8;
            for (int i = 0; i < QUICK_EMOJIS.length; i++) {
                String emoji = QUICK_EMOJIS[i];
                Button b = new Button(emoji);
                b.setStyle("-fx-background-color: transparent; -fx-font-size: 18px; -fx-min-width: 34px; " +
                        "-fx-min-height: 34px; -fx-background-radius: 8px; -fx-cursor: hand;");
                b.setOnMouseEntered(e -> b.setStyle("-fx-background-color: -ox-bg-surface-hover; -fx-font-size: 18px; " +
                        "-fx-min-width: 34px; -fx-min-height: 34px; -fx-background-radius: 8px; -fx-cursor: hand;"));
                b.setOnMouseExited(e -> b.setStyle("-fx-background-color: transparent; -fx-font-size: 18px; " +
                        "-fx-min-width: 34px; -fx-min-height: 34px; -fx-background-radius: 8px; -fx-cursor: hand;"));
                b.setOnAction(e -> {
                    inputArea.insertText(inputArea.getCaretPosition(), emoji);
                    emojiPopup.hide();
                    inputArea.requestFocus();
                });
                grid.add(b, i % cols, i / cols);
            }
            emojiPopup.getContent().add(grid);
        }
        Bounds bounds = anchor.localToScreen(anchor.getBoundsInLocal());
        if (bounds != null) {
            emojiPopup.show(anchor, bounds.getMinX(), bounds.getMinY() - 285);
        }
    }

    private void ensureCaretVisible() {
        if (inputArea.getSkin() instanceof javafx.scene.control.skin.TextInputControlSkin<?> skin) {
            skin.setCaretAnimating(true);
        }
        javafx.application.Platform.runLater(() -> {
            if (inputArea.isFocused()) {
                if (inputArea.getLength() == 0) {
                    inputArea.positionCaret(0);
                }
                if (inputArea.getSkin() instanceof javafx.scene.control.skin.TextInputControlSkin<?> skin) {
                    skin.setCaretAnimating(true);
                }
            }
        });
    }

    private Button toolIconBtn(Feather icon, String tip) {
        Button b = new Button();
        b.getStyleClass().add("ox-icon-btn");
        b.setGraphic(new FontIcon(icon));
        b.setTooltip(new Tooltip(tip));
        return b;
    }

    private static boolean isImageFile(File f) {
        String name = f.getName().toLowerCase();
        return name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".jpeg")
                || name.endsWith(".gif") || name.endsWith(".webp");
    }
}
