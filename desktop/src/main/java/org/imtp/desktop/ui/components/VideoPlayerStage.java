package org.imtp.desktop.ui.components;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Slider;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.media.Media;
import javafx.scene.media.MediaPlayer;
import javafx.scene.media.MediaView;
import javafx.scene.paint.Color;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;
import lombok.extern.slf4j.Slf4j;
import org.imtp.desktop.media.VideoMetadataExtractor;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

/**
 * 现代原生 JavaFX MediaPlayer 视频播放弹窗（关闭时彻底释放 MediaPlayer 资源）
 */
@Slf4j
public final class VideoPlayerStage {

    private VideoPlayerStage() {
    }

    public static void show(Stage owner, String videoUrl, double videoW, double videoH) {
        if (videoUrl == null || videoUrl.isBlank()) {
            return;
        }
        Stage stage = new Stage(StageStyle.TRANSPARENT);
        if (owner != null) {
            stage.initOwner(owner);
        }
        stage.initModality(Modality.APPLICATION_MODAL);

        double stageW = 720;
        double stageH = 480;
        if (videoW > 0 && videoH > 0) {
            double ratio = videoW / videoH;
            if (ratio < 0.8) {
                stageW = 420;
                stageH = 620;
            }
        }

        Label statusLabel = new Label("正在缓冲视频...");
        statusLabel.setStyle("-fx-text-fill: rgba(255,255,255,0.82); -fx-font-size: 13px;");

        MediaView mediaView = new MediaView();
        mediaView.setPreserveRatio(true);
        mediaView.setFitWidth(stageW - 24);
        mediaView.setFitHeight(stageH - 110);

        StackPane videoWrap = new StackPane(mediaView, statusLabel);
        videoWrap.setStyle("-fx-background-color: #05070B;");

        FontIcon playIcon = new FontIcon(Feather.PAUSE);
        playIcon.setIconSize(16);
        playIcon.setIconColor(Color.WHITE);
        Button playBtn = new Button();
        playBtn.setGraphic(playIcon);
        playBtn.setStyle("-fx-background-color: rgba(255,255,255,0.14); -fx-background-radius: 8px; -fx-min-width: 34px; -fx-min-height: 34px; -fx-cursor: hand;");

        Slider slider = new Slider(0, 100, 0);
        HBox.setHgrow(slider, Priority.ALWAYS);

        Label timeLabel = new Label("00:00 / 00:00");
        timeLabel.setStyle("-fx-text-fill: rgba(255,255,255,0.82); -fx-font-size: 12px;");

        HBox controls = new HBox(12, playBtn, slider, timeLabel);
        controls.setAlignment(Pos.CENTER);
        controls.setPadding(new Insets(10, 16, 12, 16));
        controls.setStyle("-fx-background-color: rgba(15, 23, 42, 0.88); -fx-background-radius: 0 0 14px 14px;");

        Label title = new Label("视频播放");
        title.setStyle("-fx-text-fill: #F8FAFC; -fx-font-size: 13.5px; -fx-font-weight: 600;");
        HBox spacer = new HBox();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        Button closeBtn = new Button();
        FontIcon xIcon = new FontIcon(Feather.X);
        xIcon.setIconSize(16);
        xIcon.setIconColor(Color.WHITE);
        closeBtn.setGraphic(xIcon);
        closeBtn.setStyle("-fx-background-color: transparent; -fx-cursor: hand;");

        HBox header = new HBox(10, title, spacer, closeBtn);
        header.setAlignment(Pos.CENTER_LEFT);
        header.setPadding(new Insets(10, 14, 10, 16));
        header.setStyle("-fx-background-color: rgba(15, 23, 42, 0.88); -fx-background-radius: 14px 14px 0 0;");
        WindowChromeHelper.makeDraggable(stage, header);

        BorderPane root = new BorderPane();
        root.setTop(header);
        root.setCenter(videoWrap);
        root.setBottom(controls);
        root.setStyle("-fx-background-color: #05070B; -fx-background-radius: 14px; " +
                "-fx-border-color: rgba(255,255,255,0.14); -fx-border-radius: 14px;");

        final MediaPlayer[] playerHolder = new MediaPlayer[1];
        Runnable disposeAndClose = () -> {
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

        try {
            Media media = new Media(videoUrl);
            MediaPlayer player = new MediaPlayer(media);
            playerHolder[0] = player;
            mediaView.setMediaPlayer(player);

            final boolean[] seeking = {false};
            player.setOnReady(() -> {
                statusLabel.setVisible(false);
                Duration total = player.getTotalDuration();
                double totalSec = total != null && !total.isUnknown() ? total.toSeconds() : 0;
                slider.setMax(Math.max(1, totalSec));
                timeLabel.setText("00:00 / " + VideoMetadataExtractor.formatDuration(Math.round(totalSec)));
                player.play();
            });
            player.setOnError(() -> {
                log.error("Video player error: {}", player.getError());
                statusLabel.setVisible(true);
                statusLabel.setText("无法播放该视频格式");
            });
            player.currentTimeProperty().addListener((obs, oldT, newT) -> {
                if (!seeking[0] && newT != null) {
                    slider.setValue(newT.toSeconds());
                    Duration total = player.getTotalDuration();
                    long totalSec = total != null && !total.isUnknown() ? Math.round(total.toSeconds()) : 0;
                    timeLabel.setText(VideoMetadataExtractor.formatDuration(Math.round(newT.toSeconds()))
                            + " / " + VideoMetadataExtractor.formatDuration(totalSec));
                }
            });
            player.setOnEndOfMedia(() -> playIcon.setIconCode(Feather.ROTATE_CCW));

            slider.setOnMousePressed(e -> seeking[0] = true);
            slider.setOnMouseReleased(e -> {
                seeking[0] = false;
                player.seek(Duration.seconds(slider.getValue()));
            });

            playBtn.setOnAction(e -> {
                MediaPlayer.Status st = player.getStatus();
                if (st == MediaPlayer.Status.PLAYING) {
                    player.pause();
                    playIcon.setIconCode(Feather.PLAY);
                } else {
                    if (player.getTotalDuration() != null
                            && player.getCurrentTime().greaterThanOrEqualTo(player.getTotalDuration().subtract(Duration.millis(200)))) {
                        player.seek(Duration.ZERO);
                    }
                    player.play();
                    playIcon.setIconCode(Feather.PAUSE);
                }
            });
        } catch (Exception e) {
            log.error("Open video failed: {}", videoUrl, e);
            statusLabel.setText("视频地址无效或不支持该格式");
        }

        Scene scene = new Scene(root, stageW, stageH);
        scene.setFill(Color.TRANSPARENT);
        scene.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                disposeAndClose.run();
            }
        });
        stage.setScene(scene);
        stage.show();
    }
}
