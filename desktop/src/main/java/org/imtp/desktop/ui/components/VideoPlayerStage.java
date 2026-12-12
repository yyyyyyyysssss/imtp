package org.imtp.desktop.ui.components;

import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.geometry.Bounds;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.*;
import javafx.scene.media.Media;
import javafx.scene.media.MediaPlayer;
import javafx.scene.media.MediaView;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Rectangle;
import javafx.stage.FileChooser;
import javafx.stage.Modality;
import javafx.stage.Popup;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.imtp.desktop.component.OKHttpClientHelper;
import org.imtp.desktop.media.MediaCache;
import org.imtp.desktop.media.VideoMetadataExtractor;
import org.imtp.desktop.ui.ThemeManager;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CompletableFuture;

/**
 * Oxygen 双主题原生 JavaFX 视频播放弹窗（零额外依赖）：
 * - 浅色 / 深空暗黑双主题完整适配，按钮与图标高对比清晰呈现
 * - 内置本地磁盘缓存优先播放（已缓存视频秒开且拖动零缓冲）
 * - 支持：点击进度条任意位置直达 & 拖拽微调、播完一键重播、快进/快退 ±5s、0.5x~2.0x 倍速、
 *   单曲循环、点击音量图标弹出竖向音量条（支持点击/拖拽调节与一键静音）、最大化/自由缩放、本地保存与全局快捷键
 */
@Slf4j
public final class VideoPlayerStage {

    private static final double SHADOW_PAD = 16;
    private static final double[] PLAYBACK_RATES = {0.5, 0.75, 1.0, 1.25, 1.5, 2.0};
    private static final double VOL_TRACK_H = 104;

    private VideoPlayerStage() {
    }

    public static void show(Stage owner, String videoUrl, double videoW, double videoH) {
        if (videoUrl == null || videoUrl.isBlank()) {
            return;
        }
        Stage stage = new Stage(StageStyle.TRANSPARENT);
        if (owner != null && owner.isShowing()) {
            stage.initOwner(owner);
        }
        stage.initModality(Modality.APPLICATION_MODAL);

        double cardW = 760;
        double cardH = 520;
        if (videoW > 0 && videoH > 0) {
            double ratio = videoW / videoH;
            if (ratio < 0.8) {
                cardW = 460;
                cardH = 660;
            }
        }

        boolean fromLocalCache = MediaCache.getCachedVideoFile(videoUrl) != null;
        String playableUri = MediaCache.resolvePlayableVideoUri(videoUrl);

        final MediaPlayer[] playerHolder = new MediaPlayer[1];
        final boolean[] maximized = {false};
        final double[] restoreBounds = new double[4];
        final int[] rateIdx = {2}; // 1.0x
        final boolean[] looping = {false};
        final boolean[] ended = {false};
        final boolean[] seeking = {false};
        final double[] totalDurationSec = {0.0};
        final double[] currentProgress = {0.0}; // 0.0 ~ 1.0
        final double[] volumeValue = {0.85};
        final double[] lastNonZeroVolume = {0.85};

        // 透明阴影外层容器（保持圆角与阴影无裁切）
        StackPane stageRoot = new StackPane();
        stageRoot.getStyleClass().add("ox-transparent-stage-root");
        stageRoot.setPadding(new Insets(SHADOW_PAD));

        BorderPane card = new BorderPane();
        card.getStyleClass().add("ox-preview-root");

        // ==================== 中央视频画布（严格裁切 + 解除反馈死循环，绝不遮挡底栏） ====================
        MediaView mediaView = new MediaView();
        mediaView.setPreserveRatio(true);
        mediaView.setManaged(false); // 关键：脱离 BorderPane 首选尺寸反馈环，缩放/还原永不撑破底栏

        Label statusLabel = new Label("正在缓冲视频...");
        statusLabel.getStyleClass().add("ox-media-pending-label");
        HBox statusPill = new HBox(statusLabel);
        statusPill.getStyleClass().add("ox-media-pending-pill");
        statusPill.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        statusPill.setMouseTransparent(true);

        FontIcon centerPlayIcon = new FontIcon(Feather.PLAY);
        centerPlayIcon.setIconSize(24);
        centerPlayIcon.getStyleClass().add("ox-video-play-icon");
        StackPane.setMargin(centerPlayIcon, new Insets(0, 0, 0, 3));
        StackPane centerPlayOverlay = new StackPane(centerPlayIcon);
        centerPlayOverlay.getStyleClass().add("ox-video-play-badge");
        centerPlayOverlay.setMinSize(58, 58);
        centerPlayOverlay.setMaxSize(58, 58);
        centerPlayOverlay.setVisible(false);
        centerPlayOverlay.setMouseTransparent(true);

        StackPane videoWrap = new StackPane(mediaView, centerPlayOverlay, statusPill);
        videoWrap.getStyleClass().add("ox-video-stage-canvas");
        videoWrap.setMinSize(0, 0);
        Rectangle videoClip = new Rectangle();
        videoClip.widthProperty().bind(videoWrap.widthProperty());
        videoClip.heightProperty().bind(videoWrap.heightProperty());
        videoWrap.setClip(videoClip);

        Runnable layoutMediaView = () -> {
            double vw = videoWrap.getWidth();
            double vh = videoWrap.getHeight();
            if (vw <= 1 || vh <= 1) {
                return;
            }
            mediaView.setFitWidth(vw);
            mediaView.setFitHeight(vh);
            Bounds b = mediaView.getLayoutBounds();
            double x = Math.max(0, (vw - b.getWidth()) / 2.0);
            double y = Math.max(0, (vh - b.getHeight()) / 2.0);
            mediaView.relocate(x, y);
        };
        videoWrap.widthProperty().addListener((o, a, b) -> layoutMediaView.run());
        videoWrap.heightProperty().addListener((o, a, b) -> layoutMediaView.run());
        mediaView.layoutBoundsProperty().addListener((o, a, b) -> layoutMediaView.run());

        // ==================== 顶部标题工具栏 ====================
        Label titleLabel = new Label("视频播放");
        titleLabel.getStyleClass().add("ox-preview-title");

        Label cacheBadge = new Label("本地缓存");
        cacheBadge.getStyleClass().add("ox-room-tag");
        cacheBadge.setManaged(fromLocalCache);
        cacheBadge.setVisible(fromLocalCache);

        Region topSpacer = new Region();
        HBox.setHgrow(topSpacer, Priority.ALWAYS);

        Button saveBtn = iconBtn(Feather.DOWNLOAD, "保存视频到本地");
        FontIcon maxIcon = new FontIcon(Feather.MAXIMIZE_2);
        maxIcon.setIconSize(15);
        Button maxBtn = new Button();
        maxBtn.getStyleClass().add("ox-preview-btn");
        maxBtn.setGraphic(maxIcon);
        maxBtn.setTooltip(new Tooltip("最大化 / 还原"));

        Button closeBtn = iconBtn(Feather.X, "关闭 (Esc)");
        closeBtn.getStyleClass().add("ox-preview-btn-close");

        HBox header = new HBox(8, titleLabel, cacheBadge, topSpacer, saveBtn, maxBtn, closeBtn);
        header.getStyleClass().add("ox-preview-bar");
        header.setAlignment(Pos.CENTER_LEFT);
        WindowChromeHelper.makeDraggable(stage, header);

        // ==================== 自定义可点击/可拖拽进度条 ====================
        Pane progressBar = new Pane();
        progressBar.getStyleClass().add("ox-video-progress-hit");
        progressBar.setMinHeight(18);
        progressBar.setPrefHeight(18);
        progressBar.setMaxWidth(Double.MAX_VALUE);

        Rectangle trackBg = new Rectangle();
        trackBg.setHeight(4);
        trackBg.setArcWidth(4);
        trackBg.setArcHeight(4);
        trackBg.getStyleClass().add("ox-video-track-bg");
        trackBg.setMouseTransparent(true);

        Rectangle trackFill = new Rectangle();
        trackFill.setHeight(4);
        trackFill.setArcWidth(4);
        trackFill.setArcHeight(4);
        trackFill.getStyleClass().add("ox-video-track-fill");
        trackFill.setMouseTransparent(true);

        Circle trackThumb = new Circle(6);
        trackThumb.getStyleClass().add("ox-video-track-thumb");
        trackThumb.setMouseTransparent(true);

        progressBar.getChildren().addAll(trackBg, trackFill, trackThumb);

        Runnable renderProgressBar = () -> {
            double w = progressBar.getWidth();
            double cy = progressBar.getHeight() / 2.0;
            if (w <= 1) {
                return;
            }
            double ratio = Math.max(0.0, Math.min(1.0, currentProgress[0]));
            trackBg.setX(0);
            trackBg.setY(cy - 2);
            trackBg.setWidth(w);

            double fillW = w * ratio;
            trackFill.setX(0);
            trackFill.setY(cy - 2);
            trackFill.setWidth(fillW);

            trackThumb.setCenterX(Math.max(6, Math.min(w - 6, fillW)));
            trackThumb.setCenterY(cy);
        };
        progressBar.widthProperty().addListener((o, a, b) -> renderProgressBar.run());
        progressBar.heightProperty().addListener((o, a, b) -> renderProgressBar.run());

        // ==================== 底部控制按钮行（紧凑清爽，不放内联音量滑块） ====================
        FontIcon playIcon = new FontIcon(Feather.PAUSE);
        playIcon.setIconSize(15);
        Button playBtn = new Button();
        playBtn.getStyleClass().add("ox-preview-btn");
        playBtn.setGraphic(playIcon);
        playBtn.setTooltip(new Tooltip("播放 / 暂停 (Space)"));

        Button rewindBtn = iconBtn(Feather.REWIND, "快退 5 秒 (←)");
        Button forwardBtn = iconBtn(Feather.FAST_FORWARD, "快进 5 秒 (→)");

        Label timeLabel = new Label("00:00 / 00:00");
        timeLabel.getStyleClass().add("ox-video-time-label");

        Region bottomSpacer = new Region();
        HBox.setHgrow(bottomSpacer, Priority.ALWAYS);

        Button rateBtn = new Button("1.0×");
        rateBtn.getStyleClass().add("ox-video-rate-btn");
        rateBtn.setTooltip(new Tooltip("切换播放倍速"));

        FontIcon loopIcon = new FontIcon(Feather.REPEAT);
        loopIcon.setIconSize(14);
        Button loopBtn = new Button();
        loopBtn.getStyleClass().add("ox-preview-btn");
        loopBtn.setGraphic(loopIcon);
        loopBtn.setTooltip(new Tooltip("单曲循环"));

        FontIcon volIcon = new FontIcon(Feather.VOLUME_2);
        volIcon.setIconSize(15);
        Button volumeBtn = new Button();
        volumeBtn.getStyleClass().add("ox-preview-btn");
        volumeBtn.setGraphic(volIcon);
        volumeBtn.setTooltip(new Tooltip("调节音量 (点击弹出音量条 / M 静音)"));

        HBox controlButtons = new HBox(8,
                playBtn, rewindBtn, forwardBtn, timeLabel,
                bottomSpacer,
                rateBtn, loopBtn, volumeBtn);
        controlButtons.setAlignment(Pos.CENTER_LEFT);

        VBox controlsBar = new VBox(6, progressBar, controlButtons);
        controlsBar.getStyleClass().add("ox-video-controls-bar");

        // ==================== 弹出式竖向音量调节浮层（点击声音图标显示，支持点击直达与拖拽） ====================
        Popup volumePopup = new Popup();
        volumePopup.setAutoHide(true);

        Label volPercentLabel = new Label("85%");
        volPercentLabel.getStyleClass().add("ox-volume-percent");

        Pane volTrackPane = new Pane();
        volTrackPane.getStyleClass().add("ox-video-progress-hit");
        volTrackPane.setMinSize(22, VOL_TRACK_H);
        volTrackPane.setPrefSize(22, VOL_TRACK_H);
        volTrackPane.setMaxSize(22, VOL_TRACK_H);

        Rectangle volBg = new Rectangle(9, 0, 4, VOL_TRACK_H);
        volBg.setArcWidth(4);
        volBg.setArcHeight(4);
        volBg.getStyleClass().add("ox-video-track-bg");
        volBg.setMouseTransparent(true);

        Rectangle volFill = new Rectangle(9, 0, 4, VOL_TRACK_H);
        volFill.setArcWidth(4);
        volFill.setArcHeight(4);
        volFill.getStyleClass().add("ox-video-track-fill");
        volFill.setMouseTransparent(true);

        Circle volThumb = new Circle(11, 0, 6);
        volThumb.getStyleClass().add("ox-video-track-thumb");
        volThumb.setMouseTransparent(true);

        volTrackPane.getChildren().addAll(volBg, volFill, volThumb);

        FontIcon popupMuteIcon = new FontIcon(Feather.VOLUME_2);
        popupMuteIcon.setIconSize(14);
        Button popupMuteBtn = new Button();
        popupMuteBtn.getStyleClass().add("ox-preview-btn");
        popupMuteBtn.setGraphic(popupMuteIcon);
        popupMuteBtn.setTooltip(new Tooltip("静音 / 取消静音 (M)"));

        VBox volPopupCard = new VBox(8, volPercentLabel, volTrackPane, popupMuteBtn);
        volPopupCard.getStyleClass().add("ox-volume-popup-card");
        volPopupCard.setAlignment(Pos.CENTER);

        StackPane volPopupWrap = new StackPane(volPopupCard);
        volPopupWrap.getStyleClass().add("ox-transparent-stage-root");
        volPopupWrap.setPadding(new Insets(12));
        volumePopup.getContent().add(volPopupWrap);

        Runnable syncVolumeUi = () -> {
            MediaPlayer player = playerHolder[0];
            boolean muted = player != null ? (player.isMute() || player.getVolume() <= 0.005) : volumeValue[0] <= 0.005;
            double effective = muted ? 0.0 : volumeValue[0];

            volPercentLabel.setText(Math.round(effective * 100) + "%");
            double fillH = VOL_TRACK_H * effective;
            double topY = VOL_TRACK_H - fillH;
            volFill.setY(topY);
            volFill.setHeight(fillH);
            volThumb.setCenterY(Math.max(6, Math.min(VOL_TRACK_H - 6, topY)));

            Feather iconCode = muted ? Feather.VOLUME_X : (effective < 0.5 ? Feather.VOLUME_1 : Feather.VOLUME_2);
            volIcon.setIconCode(iconCode);
            popupMuteIcon.setIconCode(iconCode);
        };

        java.util.function.DoubleConsumer setVolumeLevel = level -> {
            double clamped = Math.max(0.0, Math.min(1.0, level));
            volumeValue[0] = clamped;
            if (clamped > 0.01) {
                lastNonZeroVolume[0] = clamped;
            }
            MediaPlayer player = playerHolder[0];
            if (player != null) {
                player.setMute(clamped <= 0.005);
                player.setVolume(clamped);
            }
            syncVolumeUi.run();
        };

        volTrackPane.setOnMousePressed(e -> {
            if (e.getButton() != MouseButton.PRIMARY) return;
            e.consume();
            double ratio = 1.0 - (e.getY() / VOL_TRACK_H);
            setVolumeLevel.accept(ratio);
        });
        volTrackPane.setOnMouseDragged(e -> {
            if (!e.isPrimaryButtonDown()) return;
            e.consume();
            double ratio = 1.0 - (e.getY() / VOL_TRACK_H);
            setVolumeLevel.accept(ratio);
        });

        Runnable toggleMute = () -> {
            MediaPlayer player = playerHolder[0];
            boolean currentlyMuted = (player != null && player.isMute()) || volumeValue[0] <= 0.005;
            if (currentlyMuted) {
                double restore = lastNonZeroVolume[0] > 0.05 ? lastNonZeroVolume[0] : 0.8;
                setVolumeLevel.accept(restore);
            } else {
                lastNonZeroVolume[0] = volumeValue[0];
                setVolumeLevel.accept(0.0);
            }
        };
        popupMuteBtn.setOnAction(e -> toggleMute.run());
        syncVolumeUi.run();

        volumeBtn.setOnAction(e -> {
            if (volumePopup.isShowing()) {
                volumePopup.hide();
                return;
            }
            syncVolumeUi.run();
            Bounds b = volumeBtn.localToScreen(volumeBtn.getBoundsInLocal());
            if (b != null) {
                double popupW = 72; // 48px 卡片 + 左右各 12px 阴影留白
                double popupH = 210;
                volumePopup.show(volumeBtn, b.getMinX() + (b.getWidth() - popupW) / 2.0, b.getMinY() - popupH + 4);
                if (volumePopup.getScene() != null) {
                    volumePopup.getScene().setFill(Color.TRANSPARENT);
                    ThemeManager.attach(volumePopup.getScene());
                    if (volumePopup.getScene().getRoot() != null
                            && !volumePopup.getScene().getRoot().getStyleClass().contains("ox-transparent-stage-root")) {
                        volumePopup.getScene().getRoot().getStyleClass().add("ox-transparent-stage-root");
                    }
                }
            }
        });

        // ==================== 最大化 / 还原 ====================
        Runnable toggleMaximize = () -> {
            if (volumePopup.isShowing()) {
                volumePopup.hide();
            }
            if (!maximized[0]) {
                restoreBounds[0] = stage.getX();
                restoreBounds[1] = stage.getY();
                restoreBounds[2] = stage.getWidth();
                restoreBounds[3] = stage.getHeight();
                Rectangle2D vb = Screen.getScreensForRectangle(stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight())
                        .stream().findFirst().orElse(Screen.getPrimary()).getVisualBounds();
                stageRoot.setPadding(Insets.EMPTY);
                card.getStyleClass().add("is-maximized");
                stage.getProperties().put("ox_maximized", true);
                stage.setX(vb.getMinX());
                stage.setY(vb.getMinY());
                stage.setWidth(vb.getWidth());
                stage.setHeight(vb.getHeight());
                maxIcon.setIconCode(Feather.MINIMIZE_2);
                maximized[0] = true;
            } else {
                card.getStyleClass().remove("is-maximized");
                stageRoot.setPadding(new Insets(SHADOW_PAD));
                stage.getProperties().put("ox_maximized", false);
                stage.setX(restoreBounds[0]);
                stage.setY(restoreBounds[1]);
                stage.setWidth(restoreBounds[2]);
                stage.setHeight(restoreBounds[3]);
                maxIcon.setIconCode(Feather.MAXIMIZE_2);
                maximized[0] = false;
            }
            Platform.runLater(layoutMediaView);
        };
        maxBtn.setOnAction(e -> toggleMaximize.run());
        header.setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 2
                    && (e.getTarget() == header || e.getTarget() == topSpacer)) {
                toggleMaximize.run();
            }
        });

        // ==================== 播放 / 暂停 / 重播 / 进度跳转 ====================
        Runnable updateTimeLabelFromProgress = () -> {
            double total = totalDurationSec[0];
            double cur = total * currentProgress[0];
            timeLabel.setText(VideoMetadataExtractor.formatDuration(Math.round(cur))
                    + " / " + VideoMetadataExtractor.formatDuration(Math.round(total)));
        };

        Runnable togglePlay = () -> {
            MediaPlayer player = playerHolder[0];
            if (player == null) {
                return;
            }
            Duration total = player.getTotalDuration();
            boolean nearEnd = ended[0]
                    || (total != null && !total.isUnknown() && total.toMillis() > 0
                    && player.getCurrentTime().greaterThanOrEqualTo(total.subtract(Duration.millis(250))));

            if (nearEnd) {
                ended[0] = false;
                currentProgress[0] = 0.0;
                renderProgressBar.run();
                updateTimeLabelFromProgress.run();
                player.seek(Duration.ZERO);
                player.play();
                playIcon.setIconCode(Feather.PAUSE);
                centerPlayIcon.setIconCode(Feather.PLAY);
                centerPlayOverlay.setVisible(false);
                return;
            }

            if (player.getStatus() == MediaPlayer.Status.PLAYING) {
                player.pause();
                playIcon.setIconCode(Feather.PLAY);
                centerPlayIcon.setIconCode(Feather.PLAY);
                centerPlayOverlay.setVisible(true);
            } else {
                player.play();
                playIcon.setIconCode(Feather.PAUSE);
                centerPlayIcon.setIconCode(Feather.PLAY);
                centerPlayOverlay.setVisible(false);
            }
        };

        java.util.function.DoubleConsumer seekToRatio = ratio -> {
            MediaPlayer player = playerHolder[0];
            double clamped = Math.max(0.0, Math.min(1.0, ratio));
            currentProgress[0] = clamped;
            renderProgressBar.run();
            updateTimeLabelFromProgress.run();
            if (player != null && totalDurationSec[0] > 0) {
                if (ended[0] && clamped < 0.99) {
                    ended[0] = false;
                    playIcon.setIconCode(Feather.PLAY);
                    centerPlayIcon.setIconCode(Feather.PLAY);
                }
                player.seek(Duration.seconds(clamped * totalDurationSec[0]));
            }
        };

        progressBar.setOnMousePressed(e -> {
            if (e.getButton() != MouseButton.PRIMARY || totalDurationSec[0] <= 0) {
                return;
            }
            e.consume();
            seeking[0] = true;
            double ratio = e.getX() / Math.max(1.0, progressBar.getWidth());
            seekToRatio.accept(ratio);
        });
        progressBar.setOnMouseDragged(e -> {
            if (!e.isPrimaryButtonDown() || totalDurationSec[0] <= 0) {
                return;
            }
            e.consume();
            double ratio = Math.max(0.0, Math.min(1.0, e.getX() / Math.max(1.0, progressBar.getWidth())));
            currentProgress[0] = ratio;
            renderProgressBar.run();
            updateTimeLabelFromProgress.run();
        });
        progressBar.setOnMouseReleased(e -> {
            if (!seeking[0]) {
                return;
            }
            e.consume();
            double ratio = e.getX() / Math.max(1.0, progressBar.getWidth());
            seekToRatio.accept(ratio);
            seeking[0] = false;
        });

        Runnable seekRelativeBack = () -> {
            MediaPlayer player = playerHolder[0];
            if (player != null && totalDurationSec[0] > 0) {
                double cur = player.getCurrentTime() != null ? player.getCurrentTime().toSeconds() : 0;
                seekToRatio.accept((cur - 5.0) / totalDurationSec[0]);
            }
        };
        Runnable seekRelativeFwd = () -> {
            MediaPlayer player = playerHolder[0];
            if (player != null && totalDurationSec[0] > 0) {
                double cur = player.getCurrentTime() != null ? player.getCurrentTime().toSeconds() : 0;
                seekToRatio.accept((cur + 5.0) / totalDurationSec[0]);
            }
        };

        playBtn.setOnAction(e -> togglePlay.run());
        rewindBtn.setOnAction(e -> seekRelativeBack.run());
        forwardBtn.setOnAction(e -> seekRelativeFwd.run());

        rateBtn.setOnAction(e -> {
            rateIdx[0] = (rateIdx[0] + 1) % PLAYBACK_RATES.length;
            double rate = PLAYBACK_RATES[rateIdx[0]];
            rateBtn.setText(formatRate(rate));
            if (playerHolder[0] != null) {
                playerHolder[0].setRate(rate);
            }
        });

        loopBtn.setOnAction(e -> {
            looping[0] = !looping[0];
            loopBtn.getStyleClass().remove("is-active");
            if (looping[0]) {
                loopBtn.getStyleClass().add("is-active");
            }
        });

        saveBtn.setOnAction(e -> saveVideo(stage, videoUrl, statusPill, statusLabel));

        // 区分单击（播放/暂停）与双击（最大化/还原），防止双击最大化误暂停播放
        PauseTransition singleClickTimer = new PauseTransition(Duration.millis(210));
        singleClickTimer.setOnFinished(ev -> togglePlay.run());
        videoWrap.setOnMouseClicked(e -> {
            if (e.getButton() != MouseButton.PRIMARY) {
                return;
            }
            if (e.getClickCount() == 2) {
                singleClickTimer.stop();
                toggleMaximize.run();
            } else if (e.getClickCount() == 1) {
                singleClickTimer.playFromStart();
            }
        });

        Runnable disposeAndClose = () -> {
            singleClickTimer.stop();
            if (volumePopup.isShowing()) {
                volumePopup.hide();
            }
            if (playerHolder[0] != null) {
                try {
                    playerHolder[0].stop();
                    playerHolder[0].dispose();
                } catch (Exception ignored) {
                }
                playerHolder[0] = null;
            }
            stage.close();
        };
        closeBtn.setOnAction(e -> disposeAndClose.run());
        stage.setOnCloseRequest(e -> disposeAndClose.run());

        // ==================== 初始化 MediaPlayer ====================
        try {
            Media media = new Media(playableUri);
            MediaPlayer player = new MediaPlayer(media);
            playerHolder[0] = player;
            player.setVolume(volumeValue[0]);
            mediaView.setMediaPlayer(player);

            media.widthProperty().addListener((o, a, b) -> Platform.runLater(layoutMediaView));
            media.heightProperty().addListener((o, a, b) -> Platform.runLater(layoutMediaView));

            player.setOnReady(() -> {
                statusPill.setVisible(false);
                Duration total = player.getTotalDuration();
                totalDurationSec[0] = total != null && !total.isUnknown() ? Math.max(0.1, total.toSeconds()) : 0.0;
                currentProgress[0] = 0.0;
                renderProgressBar.run();
                updateTimeLabelFromProgress.run();
                player.setVolume(volumeValue[0]);
                player.setRate(PLAYBACK_RATES[rateIdx[0]]);
                player.play();
                playIcon.setIconCode(Feather.PAUSE);
                centerPlayIcon.setIconCode(Feather.PLAY);
                centerPlayOverlay.setVisible(false);
                Platform.runLater(layoutMediaView);
            });
            player.statusProperty().addListener((obs, oldSt, newSt) -> {
                if (newSt == MediaPlayer.Status.STALLED) {
                    statusLabel.setText("正在缓冲...");
                    statusPill.setVisible(true);
                } else if (newSt == MediaPlayer.Status.PLAYING) {
                    statusPill.setVisible(false);
                }
            });
            player.setOnError(() -> {
                log.error("Video player error: {}", player.getError());
                statusLabel.setText("无法播放该视频格式");
                statusPill.setVisible(true);
            });
            player.currentTimeProperty().addListener((obs, oldT, newT) -> {
                if (!seeking[0] && newT != null && totalDurationSec[0] > 0) {
                    currentProgress[0] = Math.max(0.0, Math.min(1.0, newT.toSeconds() / totalDurationSec[0]));
                    renderProgressBar.run();
                    updateTimeLabelFromProgress.run();
                }
            });
            player.setOnEndOfMedia(() -> {
                if (looping[0]) {
                    ended[0] = false;
                    player.seek(Duration.ZERO);
                    player.play();
                } else {
                    ended[0] = true;
                    player.pause(); // 关键：避免 MediaPlayer 在 EOF 停留在 PLAYING 状态导致重播按钮失效
                    currentProgress[0] = 1.0;
                    renderProgressBar.run();
                    updateTimeLabelFromProgress.run();
                    playIcon.setIconCode(Feather.ROTATE_CCW);
                    centerPlayIcon.setIconCode(Feather.ROTATE_CCW);
                    centerPlayOverlay.setVisible(true);
                }
            });
        } catch (Exception e) {
            log.error("Open video failed: {}", videoUrl, e);
            statusLabel.setText("视频地址无效或不支持该格式");
            statusPill.setVisible(true);
        }

        card.setTop(header);
        card.setCenter(videoWrap);
        card.setBottom(controlsBar);
        stageRoot.getChildren().add(card);

        double initW = cardW + SHADOW_PAD * 2;
        double initH = cardH + SHADOW_PAD * 2;
        Scene scene = new Scene(stageRoot, initW, initH);
        scene.setFill(Color.TRANSPARENT);
        ThemeManager.attach(scene);
        WindowChromeHelper.enableResize(stage, scene, 460, 360);

        // 使用 EventFilter 拦截快捷键，避免按钮获焦时 Space 双重触发
        scene.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                e.consume();
                if (volumePopup.isShowing()) {
                    volumePopup.hide();
                } else if (maximized[0]) {
                    toggleMaximize.run();
                } else {
                    disposeAndClose.run();
                }
            } else if (e.getCode() == KeyCode.SPACE) {
                e.consume();
                togglePlay.run();
            } else if (e.getCode() == KeyCode.LEFT) {
                e.consume();
                seekRelativeBack.run();
            } else if (e.getCode() == KeyCode.RIGHT) {
                e.consume();
                seekRelativeFwd.run();
            } else if (e.getCode() == KeyCode.M) {
                e.consume();
                toggleMute.run();
            } else if (e.getCode() == KeyCode.UP) {
                e.consume();
                setVolumeLevel.accept(volumeValue[0] + 0.1);
            } else if (e.getCode() == KeyCode.DOWN) {
                e.consume();
                setVolumeLevel.accept(volumeValue[0] - 0.1);
            }
        });

        stage.setScene(scene);
        WindowChromeHelper.centerOnOwner(stage, owner, initW, initH);
        stage.show();
        Platform.runLater(() -> {
            layoutMediaView.run();
            renderProgressBar.run();
        });
    }

    private static void saveVideo(Stage stage, String videoUrl, HBox statusPill, Label statusLabel) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("保存视频");
        chooser.setInitialFileName("oxygen-video-" + System.currentTimeMillis() + ".mp4");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("MP4 视频", "*.mp4"));
        File target = chooser.showSaveDialog(stage);
        if (target == null) {
            return;
        }
        Path cached = MediaCache.getCachedVideoFile(videoUrl);
        CompletableFuture.runAsync(() -> {
            try {
                if (cached != null && Files.exists(cached)) {
                    Files.copy(cached, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Request req = new Request.Builder().url(videoUrl).get().build();
                    try (Response resp = OKHttpClientHelper.getInstance().rawClient().newCall(req).execute()) {
                        ResponseBody body = resp.body();
                        if (resp.isSuccessful() && body != null) {
                            try (var in = body.byteStream()) {
                                Files.copy(in, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                            }
                        } else {
                            throw new RuntimeException("HTTP " + resp.code());
                        }
                    }
                }
                showToast(statusPill, statusLabel, "已保存至 " + target.getName());
            } catch (Exception ex) {
                log.error("Save video failed", ex);
                showToast(statusPill, statusLabel, "保存视频失败");
            }
        });
    }

    private static void showToast(HBox statusPill, Label statusLabel, String text) {
        Platform.runLater(() -> {
            statusLabel.setText(text);
            statusPill.setVisible(true);
            PauseTransition hide = new PauseTransition(Duration.millis(1700));
            hide.setOnFinished(ev -> statusPill.setVisible(false));
            hide.play();
        });
    }

    private static Button iconBtn(Feather code, String tip) {
        Button btn = new Button();
        btn.getStyleClass().add("ox-preview-btn");
        FontIcon icon = new FontIcon(code);
        icon.setIconSize(15);
        btn.setGraphic(icon);
        btn.setTooltip(new Tooltip(tip));
        return btn;
    }

    private static String formatRate(double rate) {
        if (Math.abs(rate - Math.round(rate)) < 0.01) {
            return String.format("%.1f×", rate);
        }
        return rate + "×";
    }
}
