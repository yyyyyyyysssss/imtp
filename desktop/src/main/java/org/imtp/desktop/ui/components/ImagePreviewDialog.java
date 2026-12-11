package org.imtp.desktop.ui.components;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import org.imtp.desktop.media.MediaCache;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

/**
 * 轻量暗幕图片大图预览窗口（支持缩放与 ESC 关闭）
 */
public final class ImagePreviewDialog {

    private ImagePreviewDialog() {
    }

    public static void show(Stage owner, String imageUrl) {
        if (imageUrl == null || imageUrl.isBlank()) {
            return;
        }
        Stage stage = new Stage(StageStyle.TRANSPARENT);
        if (owner != null) {
            stage.initOwner(owner);
        }
        stage.initModality(Modality.APPLICATION_MODAL);

        ImageView imageView = new ImageView();
        imageView.setPreserveRatio(true);
        imageView.setSmooth(true);
        imageView.setFitWidth(760);
        imageView.setFitHeight(560);

        Label loading = new Label("加载高清图片中...");
        loading.setStyle("-fx-text-fill: rgba(255,255,255,0.8); -fx-font-size: 13px;");

        StackPane centerStack = new StackPane(loading, imageView);
        centerStack.setStyle("-fx-background-color: transparent;");
        centerStack.setAlignment(Pos.CENTER);

        ScrollPane scrollPane = new ScrollPane(centerStack);
        scrollPane.setFitToWidth(true);
        scrollPane.setFitToHeight(true);
        scrollPane.setStyle("-fx-background: transparent; -fx-background-color: transparent;");

        final double[] scale = {1.0};
        Button zoomIn = iconAction(Feather.ZOOM_IN, () -> {
            scale[0] = Math.min(3.0, scale[0] + 0.25);
            imageView.setScaleX(scale[0]);
            imageView.setScaleY(scale[0]);
        });
        Button zoomOut = iconAction(Feather.ZOOM_OUT, () -> {
            scale[0] = Math.max(0.4, scale[0] - 0.25);
            imageView.setScaleX(scale[0]);
            imageView.setScaleY(scale[0]);
        });
        Button reset = iconAction(Feather.REFRESH_CW, () -> {
            scale[0] = 1.0;
            imageView.setScaleX(1.0);
            imageView.setScaleY(1.0);
        });
        Button close = iconAction(Feather.X, stage::close);

        HBox toolbar = new HBox(10, zoomOut, zoomIn, reset, close);
        toolbar.setAlignment(Pos.CENTER_RIGHT);
        toolbar.setPadding(new Insets(12, 16, 12, 16));
        toolbar.setStyle("-fx-background-color: rgba(15, 23, 42, 0.72); -fx-background-radius: 14px 14px 0 0;");

        BorderPane root = new BorderPane();
        root.setTop(toolbar);
        root.setCenter(scrollPane);
        root.setStyle("-fx-background-color: rgba(11, 15, 24, 0.94); -fx-background-radius: 14px; " +
                "-fx-border-color: rgba(255,255,255,0.14); -fx-border-radius: 14px;");

        WindowChromeHelper.makeDraggable(stage, toolbar);

        Scene scene = new Scene(root, 860, 640);
        scene.setFill(Color.TRANSPARENT);
        scene.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                stage.close();
            }
        });
        stage.setScene(scene);

        // 加载原图（目标 1600px 以内）
        MediaCache.load(imageUrl, false, 1600, 1200, img -> {
            loading.setVisible(false);
            imageView.setImage(img);
        }, () -> loading.setText("图片加载失败"));

        stage.show();
    }

    private static Button iconAction(Feather icon, Runnable action) {
        Button b = new Button();
        FontIcon fi = new FontIcon(icon);
        fi.setIconSize(16);
        fi.setIconColor(Color.WHITE);
        b.setGraphic(fi);
        b.setStyle("-fx-background-color: rgba(255,255,255,0.12); -fx-background-radius: 8px; " +
                "-fx-min-width: 34px; -fx-min-height: 34px; -fx-cursor: hand;");
        b.setOnAction(e -> action.run());
        return b;
    }
}
