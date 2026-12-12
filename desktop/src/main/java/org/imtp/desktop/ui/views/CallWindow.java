package org.imtp.desktop.ui.views;

import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tooltip;
import javafx.scene.image.ImageView;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Rectangle;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.CallStatus;
import org.imtp.desktop.media.CallRingtone;
import org.imtp.desktop.media.VideoMetadataExtractor;
import org.imtp.desktop.store.ChatStore;
import org.imtp.desktop.store.SessionModel;
import org.imtp.desktop.ui.ThemeManager;
import org.imtp.desktop.ui.components.SmartAvatar;
import org.imtp.desktop.ui.components.WindowChromeHelper;
import org.imtp.desktop.webrtc.DesktopWebRTCManager;
import org.imtp.desktop.webrtc.VideoFrameRenderer;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Oxygen 双主题独立音视频通话浮窗：
 * - 外层 ox-transparent-stage-root 留出 20px 透明阴影区，彻底消除四角灰块与阴影裁切
 * - 语音通话 / 未接通视频通话最小化为精致圆角悬浮胶囊（256×62），videoLayer 严格 setManaged(false) 不撑爆布局
 * - 已接通视频通话最小化为精致圆角竖屏画中画悬浮卡片（168×232），继续实时观看对方视频并支持一键展开/挂断
 */
@Slf4j
public class CallWindow {

    private static final int RING_TIMEOUT_SEC = 45;
    private static final double SHADOW_PAD = 20;
    private static final double VOICE_W = 324;
    private static final double VOICE_H = 480;
    private static final double VIDEO_W = 380;
    private static final double VIDEO_H = 600;
    private static final double MINI_PILL_W = 256;
    private static final double MINI_PILL_H = 62;
    private static final double MINI_VID_W = 168;
    private static final double MINI_VID_H = 232;

    private final Stage ownerStage;
    private final Stage stage;
    private final SessionModel session;
    private final boolean isVideo;
    private final boolean isInvite;
    private final Runnable onClosed;

    private final DesktopWebRTCManager rtc;
    private final CallRingtone ringtone = new CallRingtone();
    private final AtomicBoolean finished = new AtomicBoolean(false);

    private volatile boolean connected = false;
    private volatile boolean connecting = false;
    private long elapsedSeconds = 0;
    private boolean minimized = false;
    private boolean micMuted = false;
    private boolean speakerMuted = false;
    private boolean cameraOff = false;
    private boolean remoteLarge = true;

    private Timeline timerTimeline;
    private Timeline ringTimeoutTimeline;

    // 外层透明阴影包装 + 内层圆角卡片
    private final StackPane sceneRoot = new StackPane();
    private final StackPane cardPane = new StackPane();
    private final BorderPane fullChrome = new BorderPane();
    private final HBox miniPillBar = new HBox(10);
    private final BorderPane miniVideoOverlay = new BorderPane();

    private final Label statusLabel = new Label();
    private final Label timerPill = new Label("00:00");
    private final Label miniStatusLabel = new Label();
    private final Label miniVideoTimerLabel = new Label("00:00");
    private final Label bannerLabel = new Label();
    private final VBox centerInfoBox = new VBox(10);
    private final Button acceptBtn = new Button();
    private final Button hangupBtn = new Button();
    private final Button micBtn = new Button();
    private final Button speakerBtn = new Button();
    private final Button camBtn = new Button();
    private final HBox toolsRow = new HBox(24);
    private final VBox acceptWrap = new VBox(6);
    private final Label hangupTextLabel = new Label();

    // 视频节点与圆角裁切
    private final ImageView remoteVideoView = new ImageView();
    private final ImageView localVideoView = new ImageView();
    private final StackPane videoLayer = new StackPane();
    private final Rectangle videoOuterClip = new Rectangle();
    private VideoFrameRenderer localRenderer;
    private VideoFrameRenderer remoteRenderer;

    public CallWindow(Stage owner, SessionModel session, boolean isVideo, boolean isInvite, Runnable onClosed) {
        this.ownerStage = owner;
        this.session = session;
        this.isVideo = isVideo;
        this.isInvite = isInvite;
        this.onClosed = onClosed;

        this.stage = new Stage(StageStyle.TRANSPARENT);
        if (owner != null && owner.isShowing()) {
            this.stage.initOwner(owner);
        }
        this.stage.setAlwaysOnTop(true);

        this.rtc = new DesktopWebRTCManager(isVideo, (sigType, content) ->
                ChatStore.getInstance().sendSignaling(session, sigType, content));

        buildUi();
        wireRtcCallbacks();

        double cardW = isVideo ? VIDEO_W : VOICE_W;
        double cardH = isVideo ? VIDEO_H : VOICE_H;
        double stageW = cardW + SHADOW_PAD * 2;
        double stageH = cardH + SHADOW_PAD * 2;

        Scene scene = new Scene(sceneRoot, stageW, stageH);
        scene.setFill(Color.TRANSPARENT);
        ThemeManager.attach(scene);
        stage.setScene(scene);
        WindowChromeHelper.centerOnOwner(stage, ownerStage, stageW, stageH);
        stage.setOnCloseRequest(e -> hangUp(false));
    }

    public SessionModel getSession() {
        return session;
    }

    public void show() {
        stage.show();
        ringtone.start(!isInvite);
        if (isInvite) {
            rtc.sendPreOffer();
            ringTimeoutTimeline = new Timeline(new KeyFrame(Duration.seconds(RING_TIMEOUT_SEC), e -> {
                if (!finished.get() && !connected && !connecting) {
                    statusLabel.setText("对方暂时无人接听");
                    hangUp(false);
                }
            }));
            ringTimeoutTimeline.play();
        }
    }

    public void onReceiveOffer(String sdp) {
        if (finished.get()) return;
        stopRingtoneAndTimeout();
        connecting = true;
        statusLabel.setText("正在建立安全通话连接...");
        miniStatusLabel.setText("连接中...");
        rtc.receiveOffer(sdp).exceptionally(err -> {
            log.error("receiveOffer failed", err);
            Platform.runLater(() -> hangUp(true));
            return null;
        });
    }

    public void onReceiveAnswer(String sdp) {
        if (finished.get()) return;
        rtc.receiveAnswer(sdp);
    }

    public void onReceiveCandidate(String candidateJson) {
        if (finished.get()) return;
        rtc.receiveCandidate(candidateJson);
    }

    public void onReceiveBusy() {
        if (!finished.compareAndSet(false, true)) return;
        stopRingtoneAndTimeout();
        stopTimer();
        rtc.destroy();
        closeStage();
    }

    public void onReceiveClose() {
        if (!finished.compareAndSet(false, true)) return;
        stopRingtoneAndTimeout();
        stopTimer();
        if (isInvite) {
            CallStatus cs = connected ? CallStatus.COMPLETED : CallStatus.REFUSED;
            ChatStore.getInstance().sendCallRecordMessage(
                    session, isVideo, cs, elapsedSeconds, VideoMetadataExtractor.formatDuration(elapsedSeconds));
        }
        rtc.destroy();
        closeStage();
    }

    private void acceptCall() {
        if (finished.get() || connecting || connected) return;
        stopRingtoneAndTimeout();
        connecting = true;
        acceptBtn.setDisable(true);
        statusLabel.setText("正在连接音视频...");
        miniStatusLabel.setText("连接中...");
        rtc.sendOffer().exceptionally(err -> {
            log.error("sendOffer failed", err);
            Platform.runLater(() -> hangUp(true));
            return null;
        });
    }

    public void hangUp(boolean interrupted) {
        if (!finished.compareAndSet(false, true)) return;
        stopRingtoneAndTimeout();
        stopTimer();
        if (isInvite) {
            CallStatus cs = interrupted
                    ? CallStatus.INTERRUPTED
                    : (connected ? CallStatus.COMPLETED : CallStatus.CANCELLED);
            ChatStore.getInstance().sendCallRecordMessage(
                    session, isVideo, cs, elapsedSeconds, VideoMetadataExtractor.formatDuration(elapsedSeconds));
        }
        rtc.closeAndNotify();
        closeStage();
    }

    private void wireRtcCallbacks() {
        if (isVideo) {
            localRenderer = new VideoFrameRenderer(localVideoView);
            remoteRenderer = new VideoFrameRenderer(remoteVideoView);
            rtc.setVideoSinks(localRenderer, remoteRenderer);
        }

        rtc.setOnConnected(() -> Platform.runLater(() -> {
            if (finished.get() || connected) return;
            connected = true;
            connecting = false;
            stopRingtoneAndTimeout();
            acceptWrap.setManaged(false);
            acceptWrap.setVisible(false);
            toolsRow.setManaged(true);
            toolsRow.setVisible(true);
            hangupTextLabel.setText("挂断");
            timerPill.setVisible(true);
            if (isVideo) {
                centerInfoBox.setVisible(false);
                applyWindowModeLayout();
            }
            startTimer();
        }));

        rtc.setOnReconnecting(reconnecting -> Platform.runLater(() -> {
            bannerLabel.setText("网络波动，正在尝试恢复连接...");
            bannerLabel.setManaged(reconnecting);
            bannerLabel.setVisible(reconnecting);
        }));

        rtc.setOnDisconnected(reason -> Platform.runLater(() -> hangUp(true)));

        rtc.setOnPeerControlState((peerAudio, peerVideo) -> Platform.runLater(() -> {
            if (peerAudio != null && !peerAudio) {
                bannerLabel.setText("对方已关闭麦克风");
                bannerLabel.setManaged(true);
                bannerLabel.setVisible(true);
            } else if (peerAudio != null) {
                bannerLabel.setManaged(false);
                bannerLabel.setVisible(false);
            }
        }));
    }

    private void buildUi() {
        sceneRoot.getStyleClass().add("ox-transparent-stage-root");
        sceneRoot.setPadding(new Insets(SHADOW_PAD));

        cardPane.getStyleClass().add("ox-call-card");

        if (isVideo) {
            buildVideoLayer();
            cardPane.getChildren().add(videoLayer);
        }

        buildFullChrome();
        buildMiniPillBar();
        buildMiniVideoOverlay();

        cardPane.getChildren().addAll(fullChrome, miniPillBar, miniVideoOverlay);
        sceneRoot.getChildren().add(cardPane);
        applyWindowModeLayout();
    }

    private void buildVideoLayer() {
        remoteVideoView.setPreserveRatio(false);
        localVideoView.setPreserveRatio(false);
        localVideoView.setScaleX(-1); // 本地自拍镜像

        localVideoView.setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY && connected && !minimized) {
                remoteLarge = !remoteLarge;
                updateVideoLayout();
            }
        });
        remoteVideoView.setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY && connected && !minimized && !remoteLarge) {
                remoteLarge = true;
                updateVideoLayout();
            }
        });

        videoOuterClip.widthProperty().bind(videoLayer.widthProperty());
        videoOuterClip.heightProperty().bind(videoLayer.heightProperty());
        videoLayer.setClip(videoOuterClip);

        videoLayer.getChildren().addAll(remoteVideoView, localVideoView);
    }

    private void updateVideoLayout() {
        if (!isVideo) return;

        if (minimized && connected) {
            // 最小化视频画中画卡片模式：满铺对方视频，隐藏本地小窗
            videoOuterClip.setArcWidth(36);
            videoOuterClip.setArcHeight(36);

            remoteVideoView.setFitWidth(MINI_VID_W);
            remoteVideoView.setFitHeight(MINI_VID_H);
            remoteVideoView.setClip(null);
            StackPane.setAlignment(remoteVideoView, Pos.CENTER);
            StackPane.setMargin(remoteVideoView, Insets.EMPTY);
            remoteVideoView.setVisible(true);

            localVideoView.setVisible(false);
            return;
        }

        // 完整视频通话模式
        videoOuterClip.setArcWidth(44);
        videoOuterClip.setArcHeight(44);

        double pipW = 108;
        double pipH = 152;
        ImageView large = remoteLarge ? remoteVideoView : localVideoView;
        ImageView small = remoteLarge ? localVideoView : remoteVideoView;

        large.setFitWidth(VIDEO_W);
        large.setFitHeight(VIDEO_H);
        large.setClip(null);
        StackPane.setAlignment(large, Pos.CENTER);
        StackPane.setMargin(large, Insets.EMPTY);
        large.setVisible(connected);

        small.setFitWidth(pipW);
        small.setFitHeight(pipH);
        Rectangle pipClip = new Rectangle(pipW, pipH);
        pipClip.setArcWidth(20);
        pipClip.setArcHeight(20);
        small.setClip(pipClip);
        StackPane.setAlignment(small, Pos.TOP_RIGHT);
        StackPane.setMargin(small, new Insets(58, 14, 0, 0));
        small.setVisible(connected && !(small == localVideoView && cameraOff));
        small.toFront();
    }

    private void buildFullChrome() {
        Circle liveDot = new Circle(4, Color.web("#22C55E"));
        Label typeLabel = new Label(isVideo ? "视频通话" : "语音通话");
        typeLabel.getStyleClass().add("ox-call-type-text");
        HBox typePill = new HBox(6, liveDot, typeLabel);
        typePill.getStyleClass().add("ox-call-type-pill");
        typePill.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);

        timerPill.getStyleClass().add("ox-call-timer-pill");
        timerPill.setVisible(false);

        Button minBtn = new Button();
        minBtn.getStyleClass().add("ox-call-top-btn");
        FontIcon minIcon = new FontIcon(Feather.MINIMIZE_2);
        minIcon.setIconSize(15);
        minBtn.setGraphic(minIcon);
        minBtn.setTooltip(new Tooltip("最小化悬浮窗口"));
        minBtn.setOnAction(e -> setMinimized(true));

        Region sp1 = new Region();
        Region sp2 = new Region();
        HBox.setHgrow(sp1, Priority.ALWAYS);
        HBox.setHgrow(sp2, Priority.ALWAYS);
        HBox topBar = new HBox(8, typePill, sp1, timerPill, sp2, minBtn);
        topBar.setAlignment(Pos.CENTER);
        topBar.setPadding(new Insets(14, 14, 10, 14));
        WindowChromeHelper.makeDraggable(stage, topBar);

        bannerLabel.setStyle("-fx-background-color: rgba(245, 158, 11, 0.18); -fx-text-fill: #D97706; " +
                "-fx-font-size: 12px; -fx-padding: 4px 12px; -fx-background-radius: 999px;");
        bannerLabel.setManaged(false);
        bannerLabel.setVisible(false);
        VBox topWrap = new VBox(6, topBar, bannerLabel);
        topWrap.setAlignment(Pos.CENTER);

        SmartAvatar peerAvatar = new SmartAvatar(92, true);
        peerAvatar.setAvatar(session.getAvatar(), session.getName(), session.getId());

        Label nameLabel = new Label(session.getName() != null ? session.getName() : "联系人");
        nameLabel.getStyleClass().add("ox-call-peer-name");

        statusLabel.setText(isInvite ? "正在等待对方接受..." : (isVideo ? "邀请你进行视频通话" : "邀请你进行语音通话"));
        statusLabel.getStyleClass().add("ox-call-status-text");

        centerInfoBox.setAlignment(Pos.CENTER);
        centerInfoBox.setPadding(new Insets(12, 20, 12, 20));
        centerInfoBox.getChildren().addAll(peerAvatar, nameLabel, statusLabel);
        WindowChromeHelper.makeDraggable(stage, centerInfoBox);

        FontIcon micIcon = new FontIcon(Feather.MIC);
        micIcon.setIconSize(20);
        micBtn.getStyleClass().add("ox-call-round-btn");
        micBtn.setGraphic(micIcon);
        Label micLbl = controlLabel("麦克风");
        micBtn.setOnAction(e -> {
            micMuted = !micMuted;
            rtc.setAudioEnabled(!micMuted);
            micIcon.setIconCode(micMuted ? Feather.MIC_OFF : Feather.MIC);
            micLbl.setText(micMuted ? "已静音" : "麦克风");
            toggleBtnStyle(micBtn, micMuted);
        });

        FontIcon spkIcon = new FontIcon(Feather.VOLUME_2);
        spkIcon.setIconSize(20);
        speakerBtn.getStyleClass().add("ox-call-round-btn");
        speakerBtn.setGraphic(spkIcon);
        Label spkLbl = controlLabel("扬声器");
        speakerBtn.setOnAction(e -> {
            speakerMuted = !speakerMuted;
            rtc.setSpeakerMuted(speakerMuted);
            spkIcon.setIconCode(speakerMuted ? Feather.VOLUME_X : Feather.VOLUME_2);
            spkLbl.setText(speakerMuted ? "已静音" : "扬声器");
            toggleBtnStyle(speakerBtn, speakerMuted);
        });

        toolsRow.setAlignment(Pos.CENTER);
        toolsRow.getChildren().addAll(
                centeredActionCol(micBtn, micLbl),
                centeredActionCol(speakerBtn, spkLbl)
        );

        if (isVideo) {
            FontIcon camIcon = new FontIcon(Feather.VIDEO);
            camIcon.setIconSize(20);
            camBtn.getStyleClass().add("ox-call-round-btn");
            camBtn.setGraphic(camIcon);
            Label camLbl = controlLabel("摄像头");
            camBtn.setOnAction(e -> {
                cameraOff = !cameraOff;
                rtc.setVideoEnabled(!cameraOff);
                camIcon.setIconCode(cameraOff ? Feather.VIDEO_OFF : Feather.VIDEO);
                camLbl.setText(cameraOff ? "已关闭" : "摄像头");
                toggleBtnStyle(camBtn, cameraOff);
                updateVideoLayout();
            });
            toolsRow.getChildren().add(centeredActionCol(camBtn, camLbl));
        }
        boolean showToolsNow = isInvite;
        toolsRow.setManaged(showToolsNow);
        toolsRow.setVisible(showToolsNow);

        FontIcon hangIcon = new FontIcon(Feather.PHONE_OFF);
        hangIcon.setIconSize(22);
        hangupBtn.getStyleClass().add("ox-call-round-btn-hangup");
        hangupBtn.setGraphic(hangIcon);
        hangupBtn.setOnAction(e -> hangUp(false));
        hangupTextLabel.setText(isInvite ? "取消" : "拒绝");
        hangupTextLabel.getStyleClass().add("ox-call-btn-label");
        VBox hangupWrap = centeredActionCol(hangupBtn, hangupTextLabel);

        FontIcon accIcon = new FontIcon(Feather.PHONE);
        accIcon.setIconSize(22);
        acceptBtn.getStyleClass().add("ox-call-round-btn-accept");
        acceptBtn.setGraphic(accIcon);
        acceptBtn.setOnAction(e -> acceptCall());
        acceptWrap.setAlignment(Pos.CENTER);
        acceptWrap.getChildren().setAll(acceptBtn, controlLabel("接听"));
        acceptWrap.setManaged(!isInvite);
        acceptWrap.setVisible(!isInvite);

        HBox primaryRow = new HBox(42, hangupWrap, acceptWrap);
        primaryRow.setAlignment(Pos.CENTER);

        VBox dock = new VBox(16, toolsRow, primaryRow);
        dock.getStyleClass().add("ox-call-dock");

        fullChrome.setTop(topWrap);
        fullChrome.setCenter(centerInfoBox);
        fullChrome.setBottom(dock);
    }

    /**
     * 语音通话 / 未接通视频通话的精致悬浮胶囊
     */
    private void buildMiniPillBar() {
        miniPillBar.setAlignment(Pos.CENTER_LEFT);
        miniPillBar.setPadding(new Insets(0, 12, 0, 12));
        WindowChromeHelper.makeDraggable(stage, miniPillBar);

        SmartAvatar av = new SmartAvatar(36, true);
        av.setAvatar(session.getAvatar(), session.getName(), session.getId());

        Label name = new Label(session.getName() != null ? session.getName() : "通话中");
        name.setStyle("-fx-font-size: 13px; -fx-font-weight: 700; -fx-text-fill: -ox-text-primary;");
        name.setMaxWidth(96);

        Circle miniDot = new Circle(3.5, Color.web("#22C55E"));
        miniStatusLabel.setText(isInvite ? (isVideo ? "视频呼叫中" : "语音呼叫中") : (isVideo ? "视频来电" : "语音来电"));
        miniStatusLabel.setStyle("-fx-font-size: 11.5px; -fx-text-fill: -ox-text-secondary;");
        HBox miniSub = new HBox(5, miniDot, miniStatusLabel);
        miniSub.setAlignment(Pos.CENTER_LEFT);

        VBox info = new VBox(2, name, miniSub);
        info.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(info, Priority.ALWAYS);

        Button expandBtn = new Button();
        expandBtn.getStyleClass().add("ox-call-mini-expand");
        FontIcon expIcon = new FontIcon(Feather.MAXIMIZE_2);
        expIcon.setIconSize(14);
        expandBtn.setGraphic(expIcon);
        expandBtn.setTooltip(new Tooltip("展开通话窗口"));
        expandBtn.setOnAction(e -> setMinimized(false));

        Button miniHang = new Button();
        miniHang.getStyleClass().add("ox-call-mini-hangup");
        FontIcon hi = new FontIcon(Feather.PHONE_OFF);
        hi.setIconSize(14);
        miniHang.setGraphic(hi);
        miniHang.setTooltip(new Tooltip("挂断"));
        miniHang.setOnAction(e -> hangUp(false));

        miniPillBar.getChildren().addAll(av, info, expandBtn, miniHang);
    }

    /**
     * 已接通视频通话的精致竖屏画中画悬浮层（继续看视频 + 快捷展开/挂断）
     */
    private void buildMiniVideoOverlay() {
        WindowChromeHelper.makeDraggable(stage, miniVideoOverlay);

        Circle dot = new Circle(3.5, Color.web("#22C55E"));
        miniVideoTimerLabel.setStyle("-fx-font-size: 11.5px; -fx-font-weight: 600; -fx-text-fill: #FFFFFF;");
        HBox timerBox = new HBox(5, dot, miniVideoTimerLabel);
        timerBox.setAlignment(Pos.CENTER_LEFT);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Button expandBtn = new Button();
        expandBtn.getStyleClass().add("ox-call-mini-video-expand");
        FontIcon expIcon = new FontIcon(Feather.MAXIMIZE_2);
        expIcon.setIconSize(13);
        expandBtn.setGraphic(expIcon);
        expandBtn.setTooltip(new Tooltip("展开视频窗口"));
        expandBtn.setOnAction(e -> setMinimized(false));

        Button hangBtn = new Button();
        hangBtn.getStyleClass().add("ox-call-mini-hangup");
        hangBtn.setMinSize(28, 28);
        hangBtn.setMaxSize(28, 28);
        FontIcon hi = new FontIcon(Feather.PHONE_OFF);
        hi.setIconSize(13);
        hangBtn.setGraphic(hi);
        hangBtn.setTooltip(new Tooltip("挂断"));
        hangBtn.setOnAction(e -> hangUp(false));

        HBox bottomBar = new HBox(6, timerBox, spacer, expandBtn, hangBtn);
        bottomBar.getStyleClass().add("ox-call-mini-video-bar");
        bottomBar.setAlignment(Pos.CENTER_LEFT);

        miniVideoOverlay.setBottom(bottomBar);
    }

    private void setMinimized(boolean mini) {
        if (this.minimized == mini) {
            return;
        }
        this.minimized = mini;
        applyWindowModeLayout();
    }

    /**
     * 统一同步全屏/最小化胶囊/最小化视频画中画三种视图的可见性、managed 状态、卡片样式与窗口尺寸
     */
    private void applyWindowModeLayout() {
        boolean miniVideoCard = minimized && isVideo && connected;
        boolean miniPill = minimized && !miniVideoCard;
        boolean fullMode = !minimized;

        fullChrome.setVisible(fullMode);
        fullChrome.setManaged(fullMode);

        miniPillBar.setVisible(miniPill);
        miniPillBar.setManaged(miniPill);

        miniVideoOverlay.setVisible(miniVideoCard);
        miniVideoOverlay.setManaged(miniVideoCard);

        if (isVideo) {
            boolean showVideo = (fullMode && connected) || miniVideoCard;
            videoLayer.setVisible(showVideo);
            videoLayer.setManaged(showVideo);
            if (showVideo) {
                updateVideoLayout();
            }
        }

        cardPane.getStyleClass().removeAll("is-mini", "is-mini-video", "is-video-live");
        double targetW;
        double targetH;
        if (miniVideoCard) {
            cardPane.getStyleClass().add("is-mini-video");
            targetW = MINI_VID_W;
            targetH = MINI_VID_H;
        } else if (miniPill) {
            cardPane.getStyleClass().add("is-mini");
            targetW = MINI_PILL_W;
            targetH = MINI_PILL_H;
        } else {
            if (isVideo && connected) {
                cardPane.getStyleClass().add("is-video-live");
            }
            targetW = isVideo ? VIDEO_W : VOICE_W;
            targetH = isVideo ? VIDEO_H : VOICE_H;
        }

        cardPane.setMinSize(targetW, targetH);
        cardPane.setPrefSize(targetW, targetH);
        cardPane.setMaxSize(targetW, targetH);

        if (stage.getScene() != null) {
            stage.setWidth(targetW + SHADOW_PAD * 2);
            stage.setHeight(targetH + SHADOW_PAD * 2);
        }
    }

    private VBox centeredActionCol(Button btn, Label label) {
        VBox box = new VBox(6, btn, label);
        box.setAlignment(Pos.CENTER);
        return box;
    }

    private Label controlLabel(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("ox-call-btn-label");
        return l;
    }

    private void toggleBtnStyle(Button btn, boolean toggled) {
        btn.getStyleClass().remove("is-toggled");
        if (toggled) {
            btn.getStyleClass().add("is-toggled");
        }
    }

    private void startTimer() {
        elapsedSeconds = 0;
        timerTimeline = new Timeline(new KeyFrame(Duration.seconds(1), e -> {
            elapsedSeconds++;
            String formatted = VideoMetadataExtractor.formatDuration(elapsedSeconds);
            timerPill.setText(formatted);
            statusLabel.setText(formatted);
            miniStatusLabel.setText(formatted);
            miniVideoTimerLabel.setText(formatted);
        }));
        timerTimeline.setCycleCount(Timeline.INDEFINITE);
        timerTimeline.play();
    }

    private void stopTimer() {
        if (timerTimeline != null) {
            timerTimeline.stop();
            timerTimeline = null;
        }
    }

    private void stopRingtoneAndTimeout() {
        ringtone.stop();
        if (ringTimeoutTimeline != null) {
            ringTimeoutTimeline.stop();
            ringTimeoutTimeline = null;
        }
    }

    private void closeStage() {
        Platform.runLater(() -> {
            if (localRenderer != null) localRenderer.clear();
            if (remoteRenderer != null) remoteRenderer.clear();
            stage.close();
            if (onClosed != null) {
                onClosed.run();
            }
        });
    }
}
