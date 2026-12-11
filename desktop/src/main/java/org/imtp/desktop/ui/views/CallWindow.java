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
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.Rectangle;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.CallStatus;
import org.imtp.common.enums.SignalingType;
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
 * Oxygen 双主题独立音视频通话浮窗（支持最小化悬浮胶囊、视频画中画切换、实时计时与真实音视频开关）
 */
@Slf4j
public class CallWindow {

    private static final int RING_TIMEOUT_SEC = 45;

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

    // UI 节点
    private final StackPane rootStack = new StackPane();
    private final BorderPane fullChrome = new BorderPane();
    private final HBox miniBar = new HBox(10);
    private final Label statusLabel = new Label();
    private final Label timerPill = new Label("00:00");
    private final Label miniStatusLabel = new Label();
    private final Label bannerLabel = new Label();
    private final VBox centerInfoBox = new VBox(10);
    private final Button acceptBtn = new Button();
    private final Button hangupBtn = new Button();
    private final Button micBtn = new Button();
    private final Button speakerBtn = new Button();
    private final Button camBtn = new Button();
    private final HBox toolsRow = new HBox(24);
    private final VBox acceptWrap = new VBox(6);

    // 视频节点
    private final ImageView remoteVideoView = new ImageView();
    private final ImageView localVideoView = new ImageView();
    private final StackPane videoLayer = new StackPane();
    private VideoFrameRenderer localRenderer;
    private VideoFrameRenderer remoteRenderer;

    public CallWindow(Stage owner, SessionModel session, boolean isVideo, boolean isInvite, Runnable onClosed) {
        this.session = session;
        this.isVideo = isVideo;
        this.isInvite = isInvite;
        this.onClosed = onClosed;

        this.stage = new Stage(StageStyle.TRANSPARENT);
        if (owner != null) {
            this.stage.initOwner(owner);
        }
        this.stage.setAlwaysOnTop(true);

        this.rtc = new DesktopWebRTCManager(isVideo, (sigType, content) ->
                ChatStore.getInstance().sendSignaling(session, sigType, content));

        buildUi();
        wireRtcCallbacks();

        Scene scene = new Scene(rootStack, isVideo ? 380 : 324, isVideo ? 600 : 480);
        scene.setFill(Color.TRANSPARENT);
        ThemeManager.attach(scene);
        stage.setScene(scene);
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
            timerPill.setVisible(true);
            if (isVideo) {
                centerInfoBox.setVisible(false);
                updateVideoLayout();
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
        rootStack.getStyleClass().add(isVideo ? "ox-call-window-video" : "ox-call-window-voice");

        if (isVideo) {
            buildVideoLayer();
            rootStack.getChildren().add(videoLayer);
        }

        buildFullChrome();
        buildMiniBar();
        miniBar.setVisible(false);
        miniBar.setManaged(false);

        rootStack.getChildren().addAll(fullChrome, miniBar);
    }

    private void buildVideoLayer() {
        remoteVideoView.setPreserveRatio(false);
        localVideoView.setPreserveRatio(false);
        localVideoView.setScaleX(-1); // 本地自拍镜像

        localVideoView.setOnMouseClicked(e -> {
            if (connected) {
                remoteLarge = !remoteLarge;
                updateVideoLayout();
            }
        });
        remoteVideoView.setOnMouseClicked(e -> {
            if (connected && !remoteLarge) {
                remoteLarge = true;
                updateVideoLayout();
            }
        });

        videoLayer.getChildren().addAll(remoteVideoView, localVideoView);
        updateVideoLayout();
    }

    private void updateVideoLayout() {
        if (!isVideo) return;
        double fullW = 380;
        double fullH = 600;
        double pipW = 108;
        double pipH = 152;

        ImageView large = remoteLarge ? remoteVideoView : localVideoView;
        ImageView small = remoteLarge ? localVideoView : remoteVideoView;

        large.setFitWidth(fullW);
        large.setFitHeight(fullH);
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
        // 顶栏
        Circle liveDot = new Circle(4, Color.web("#22C55E"));
        Label typeLabel = new Label(isVideo ? "视频通话" : "语音通话");
        typeLabel.setStyle("-fx-font-size: 12px; -fx-font-weight: 600; -fx-text-fill: " + (isVideo ? "#F8FAFC" : "-ox-text-secondary") + ";");
        HBox typePill = new HBox(6, liveDot, typeLabel);
        typePill.setAlignment(Pos.CENTER_LEFT);

        timerPill.setStyle("-fx-font-size: 13px; -fx-font-weight: 700; -fx-text-fill: " + (isVideo ? "#FFFFFF" : "-ox-text-primary") + ";");
        timerPill.setVisible(false);

        Button minBtn = new Button();
        minBtn.getStyleClass().add("ox-icon-btn");
        FontIcon minIcon = new FontIcon(Feather.MINIMIZE_2);
        minIcon.setIconSize(15);
        if (isVideo) minIcon.setIconColor(Color.WHITE);
        minBtn.setGraphic(minIcon);
        minBtn.setTooltip(new Tooltip("最小化悬浮条"));
        minBtn.setOnAction(e -> setMinimized(true));

        Region sp1 = new Region();
        Region sp2 = new Region();
        HBox.setHgrow(sp1, Priority.ALWAYS);
        HBox.setHgrow(sp2, Priority.ALWAYS);
        HBox topBar = new HBox(8, typePill, sp1, timerPill, sp2, minBtn);
        topBar.setAlignment(Pos.CENTER);
        topBar.setPadding(new Insets(14, 14, 10, 16));
        WindowChromeHelper.makeDraggable(stage, topBar);

        bannerLabel.setStyle("-fx-background-color: rgba(245, 158, 11, 0.2); -fx-text-fill: #F59E0B; " +
                "-fx-font-size: 12px; -fx-padding: 4px 12px; -fx-background-radius: 999px;");
        bannerLabel.setManaged(false);
        bannerLabel.setVisible(false);
        VBox topWrap = new VBox(6, topBar, bannerLabel);
        topWrap.setAlignment(Pos.CENTER);

        // 中央信息区
        SmartAvatar peerAvatar = new SmartAvatar(92, true);
        peerAvatar.setAvatar(session.getAvatar(), session.getName(), session.getId());

        Label nameLabel = new Label(session.getName() != null ? session.getName() : "联系人");
        nameLabel.setStyle("-fx-font-size: 19px; -fx-font-weight: 700; -fx-text-fill: " + (isVideo ? "#FFFFFF" : "-ox-text-primary") + ";");

        statusLabel.setText(isInvite ? "正在等待对方接受..." : (isVideo ? "邀请你进行视频通话" : "邀请你进行语音通话"));
        statusLabel.setStyle("-fx-font-size: 13px; -fx-text-fill: " + (isVideo ? "rgba(248,250,252,0.78)" : "-ox-text-secondary") + ";");

        centerInfoBox.setAlignment(Pos.CENTER);
        centerInfoBox.setPadding(new Insets(12, 20, 12, 20));
        centerInfoBox.getChildren().addAll(peerAvatar, nameLabel, statusLabel);

        // 底部控制区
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
                new VBox(6, micBtn, micLbl) {{ setAlignment(Pos.CENTER); }},
                new VBox(6, speakerBtn, spkLbl) {{ setAlignment(Pos.CENTER); }}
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
            toolsRow.getChildren().add(new VBox(6, camBtn, camLbl) {{ setAlignment(Pos.CENTER); }});
        }
        boolean showToolsNow = isInvite;
        toolsRow.setManaged(showToolsNow);
        toolsRow.setVisible(showToolsNow);

        FontIcon hangIcon = new FontIcon(Feather.PHONE_OFF);
        hangIcon.setIconSize(22);
        hangIcon.setIconColor(Color.WHITE);
        hangupBtn.getStyleClass().add("ox-call-round-btn-hangup");
        hangupBtn.setGraphic(hangIcon);
        hangupBtn.setOnAction(e -> hangUp(false));
        VBox hangupWrap = new VBox(6, hangupBtn, controlLabel(isInvite ? "取消" : "挂断"));
        hangupWrap.setAlignment(Pos.CENTER);

        FontIcon accIcon = new FontIcon(Feather.PHONE);
        accIcon.setIconSize(22);
        accIcon.setIconColor(Color.WHITE);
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
        dock.setAlignment(Pos.CENTER);
        dock.setPadding(new Insets(12, 20, 26, 20));

        fullChrome.setTop(topWrap);
        fullChrome.setCenter(centerInfoBox);
        fullChrome.setBottom(dock);
    }

    private void buildMiniBar() {
        miniBar.setAlignment(Pos.CENTER_LEFT);
        miniBar.setPadding(new Insets(0, 10, 0, 12));
        WindowChromeHelper.makeDraggable(stage, miniBar);

        SmartAvatar av = new SmartAvatar(36, true);
        av.setAvatar(session.getAvatar(), session.getName(), session.getId());

        Label name = new Label(session.getName() != null ? session.getName() : "通话中");
        name.setStyle("-fx-font-size: 13px; -fx-font-weight: 700; -fx-text-fill: -ox-text-primary;");
        name.setMaxWidth(92);

        miniStatusLabel.setText(isInvite ? "呼叫中" : "来电");
        miniStatusLabel.setStyle("-fx-font-size: 11.5px; -fx-text-fill: -ox-text-secondary;");
        VBox info = new VBox(2, name, miniStatusLabel);
        info.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(info, Priority.ALWAYS);

        Button expandBtn = new Button();
        expandBtn.getStyleClass().add("ox-icon-btn");
        expandBtn.setGraphic(new FontIcon(Feather.MAXIMIZE_2));
        expandBtn.setOnAction(e -> setMinimized(false));

        Button miniHang = new Button();
        miniHang.setStyle("-fx-background-color: #EF4444; -fx-background-radius: 999px; " +
                "-fx-min-width: 30px; -fx-min-height: 30px; -fx-cursor: hand;");
        FontIcon hi = new FontIcon(Feather.PHONE_OFF);
        hi.setIconSize(13);
        hi.setIconColor(Color.WHITE);
        miniHang.setGraphic(hi);
        miniHang.setOnAction(e -> hangUp(false));

        miniBar.getChildren().addAll(av, info, expandBtn, miniHang);
    }

    private void setMinimized(boolean mini) {
        this.minimized = mini;
        fullChrome.setVisible(!mini);
        fullChrome.setManaged(!mini);
        if (isVideo) {
            videoLayer.setVisible(!mini);
        }
        miniBar.setVisible(mini);
        miniBar.setManaged(mini);
        rootStack.getStyleClass().setAll(mini ? "ox-call-window-voice" : (isVideo ? "ox-call-window-video" : "ox-call-window-voice"));
        if (mini) {
            stage.setWidth(246);
            stage.setHeight(60);
        } else {
            stage.setWidth(isVideo ? 380 : 324);
            stage.setHeight(isVideo ? 600 : 480);
        }
    }

    private Label controlLabel(String text) {
        Label l = new Label(text);
        l.setStyle("-fx-font-size: 11.5px; -fx-text-fill: " + (isVideo ? "rgba(248,250,252,0.84)" : "-ox-text-secondary") + ";");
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
