package org.imtp.desktop.ui.components;

import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Group;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.MouseButton;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.stage.FileChooser;
import javafx.stage.Modality;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;
import lombok.extern.slf4j.Slf4j;
import org.imtp.desktop.media.MediaCache;
import org.imtp.desktop.ui.ThemeManager;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;

/**
 * 全功能双主题图片查看器（纯 JavaFX，无外部依赖）：
 * - 任何尺寸图片（含 4K 大图、超长竖屏截图）初始打开均完整适配窗口显示，不裁切
 * - 支持鼠标滚轮缩放、1:1 原图 / 适应窗口切换、左右 90° 旋转、水平镜像翻转
 * - 支持窗口拖拽、边缘拉伸、窗口最大化/还原、双击缩放、复制图片到剪贴板、另存为
 */
@Slf4j
public final class ImagePreviewDialog {

    private static final double SHADOW_PAD = 16;
    private static final double CARD_W = 860;
    private static final double CARD_H = 640;
    private static final double ABS_MIN_SCALE = 0.04;
    private static final double ABS_MAX_SCALE = 6.0;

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
        stage.setResizable(true);

        ImageView imageView = new ImageView();
        imageView.setPreserveRatio(true);
        imageView.setSmooth(true);

        // 双层 Group：内层承载旋转/翻转，外层提供旋转后的精确包围盒供 StackPane 居中与 ScrollPane 滚动
        Group transformGroup = new Group(imageView);
        Group layoutGroup = new Group(transformGroup);

        Label loading = new Label("加载高清图片中...");
        loading.setStyle("-fx-text-fill: -ox-text-secondary; -fx-font-size: 13px;");

        Label toastLabel = new Label();
        toastLabel.setStyle("-fx-background-color: rgba(15, 23, 42, 0.78); -fx-text-fill: #FFFFFF; " +
                "-fx-font-size: 12px; -fx-padding: 6px 14px; -fx-background-radius: 999px;");
        toastLabel.setVisible(false);
        toastLabel.setManaged(false);
        StackPane.setAlignment(toastLabel, Pos.BOTTOM_CENTER);
        StackPane.setMargin(toastLabel, new Insets(0, 0, 22, 0));

        StackPane canvasPane = new StackPane(loading, layoutGroup);
        canvasPane.setAlignment(Pos.CENTER);
        canvasPane.setPadding(new Insets(16));
        canvasPane.setStyle("-fx-background-color: transparent;");

        ScrollPane scrollPane = new ScrollPane(canvasPane);
        scrollPane.getStyleClass().add("ox-preview-scroll");
        scrollPane.setPannable(true);

        // 将 canvasPane 最小宽高绑定到 ScrollPane 真实视口尺寸：图片小于视口时严格居中，大于视口时平滑滚动
        scrollPane.viewportBoundsProperty().addListener((obs, oldB, newB) -> {
            if (newB != null && newB.getWidth() > 0 && newB.getHeight() > 0) {
                canvasPane.setMinWidth(newB.getWidth());
                canvasPane.setMinHeight(newB.getHeight());
            }
        });

        StackPane centerStack = new StackPane(scrollPane, toastLabel);

        Label zoomPill = new Label("100%");
        zoomPill.getStyleClass().add("ox-preview-zoom-pill");

        Label sizeMetaLabel = new Label();
        sizeMetaLabel.setStyle("-fx-font-size: 11.5px; -fx-text-fill: -ox-text-muted;");

        final double[] currentScale = {1.0};
        final int[] rotationDeg = {0};
        final boolean[] flippedH = {false};
        final boolean[] manualZoomed = {false};
        final boolean[] maximized = {false};
        final Rectangle2D[] prevBounds = {null};
        final Image[] loadedImage = {null};

        final PauseTransition toastTimer = new PauseTransition(Duration.millis(1500));
        toastTimer.setOnFinished(e -> {
            toastLabel.setVisible(false);
            toastLabel.setManaged(false);
        });
        java.util.function.Consumer<String> notifyToast = msg -> {
            toastLabel.setText(msg);
            toastLabel.setManaged(true);
            toastLabel.setVisible(true);
            toastTimer.playFromStart();
        };

        // 精准计算适应当前视口的完整缩放比（不受 0.25 下限钳制，保证超大图/超长图初始也能完整展示）
        java.util.function.Supplier<Double> calcFitScale = () -> {
            Image img = loadedImage[0];
            if (img == null || img.getWidth() <= 0 || img.getHeight() <= 0) {
                return 1.0;
            }
            boolean swapped = Math.abs(rotationDeg[0] % 180) == 90;
            double effW = swapped ? img.getHeight() : img.getWidth();
            double effH = swapped ? img.getWidth() : img.getHeight();

            double vpW = scrollPane.getViewportBounds() != null && scrollPane.getViewportBounds().getWidth() > 40
                    ? scrollPane.getViewportBounds().getWidth() - 36
                    : CARD_W - 44;
            double vpH = scrollPane.getViewportBounds() != null && scrollPane.getViewportBounds().getHeight() > 40
                    ? scrollPane.getViewportBounds().getHeight() - 36
                    : CARD_H - 96;
            double fit = Math.min(vpW / effW, vpH / effH);
            return Math.max(ABS_MIN_SCALE, Math.min(fit, 1.0));
        };

        java.util.function.Supplier<Double> calcDynamicMinScale = () ->
                Math.max(ABS_MIN_SCALE, Math.min(0.15, calcFitScale.get() * 0.5));

        Runnable applyTransform = () -> {
            Image img = loadedImage[0];
            if (img == null) {
                return;
            }
            double scale = currentScale[0];
            imageView.setFitWidth(img.getWidth() * scale);
            imageView.setFitHeight(img.getHeight() * scale);
            imageView.setScaleX(flippedH[0] ? -1 : 1);
            transformGroup.setRotate(rotationDeg[0]);
            zoomPill.setText(Math.round(scale * 100) + "%");
        };

        Runnable fitToWindow = () -> {
            if (loadedImage[0] == null) {
                return;
            }
            manualZoomed[0] = false;
            currentScale[0] = calcFitScale.get();
            applyTransform.run();
            scrollPane.setHvalue(0.5);
            scrollPane.setVvalue(0.5);
        };

        // 视口尺寸变化（初始布局完成 / 拖拽缩放 / 最大化）时自动重算完整适应尺寸
        scrollPane.viewportBoundsProperty().addListener((obs, oldB, newB) -> {
            if (!manualZoomed[0] && loadedImage[0] != null && newB != null && newB.getWidth() > 40 && newB.getHeight() > 40) {
                fitToWindow.run();
            }
        });

        // 鼠标滚轮平滑缩放（动态下限支持把超大图继续缩小）
        scrollPane.addEventFilter(ScrollEvent.SCROLL, event -> {
            if (loadedImage[0] == null || event.getDeltaY() == 0) {
                return;
            }
            event.consume();
            manualZoomed[0] = true;
            double minS = calcDynamicMinScale.get();
            double factor = event.getDeltaY() > 0 ? 1.14 : (1.0 / 1.14);
            double next = Math.max(minS, Math.min(ABS_MAX_SCALE, currentScale[0] * factor));
            if (Math.abs(next - currentScale[0]) > 0.0005) {
                currentScale[0] = next;
                applyTransform.run();
            }
        });

        // 双击图片在 适应窗口 与 放大之间切换
        imageView.setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 2 && loadedImage[0] != null) {
                double fit = calcFitScale.get();
                if (!manualZoomed[0] || Math.abs(currentScale[0] - fit) < 0.03) {
                    manualZoomed[0] = true;
                    currentScale[0] = Math.min(ABS_MAX_SCALE, fit < 0.6 ? Math.min(1.0, fit * 2.0) : fit * 1.8);
                    applyTransform.run();
                } else {
                    fitToWindow.run();
                }
            }
        });

        Button zoomOut = previewBtn(Feather.ZOOM_OUT, "缩小 (-)", false, () -> {
            manualZoomed[0] = true;
            currentScale[0] = Math.max(calcDynamicMinScale.get(), currentScale[0] / 1.2);
            applyTransform.run();
        });
        Button zoomIn = previewBtn(Feather.ZOOM_IN, "放大 (+)", false, () -> {
            manualZoomed[0] = true;
            currentScale[0] = Math.min(ABS_MAX_SCALE, currentScale[0] * 1.2);
            applyTransform.run();
        });
        Button oneToOne = previewBtn(Feather.CROSSHAIR, "1:1 原始大小", false, () -> {
            manualZoomed[0] = true;
            currentScale[0] = 1.0;
            applyTransform.run();
            notifyToast.accept("1:1 原始尺寸");
        });
        Button fitBtn = previewBtn(Feather.MINIMIZE, "适应窗口 (0)", false, () -> {
            fitToWindow.run();
            notifyToast.accept("已适应窗口");
        });

        Button rotateLeft = previewBtn(Feather.ROTATE_CCW, "向左旋转 90° (L)", false, () -> {
            rotationDeg[0] = (rotationDeg[0] - 90) % 360;
            if (!manualZoomed[0]) {
                currentScale[0] = calcFitScale.get();
            }
            applyTransform.run();
        });
        Button rotateRight = previewBtn(Feather.ROTATE_CW, "向右旋转 90° (R)", false, () -> {
            rotationDeg[0] = (rotationDeg[0] + 90) % 360;
            if (!manualZoomed[0]) {
                currentScale[0] = calcFitScale.get();
            }
            applyTransform.run();
        });
        Button flipBtn = previewBtn(Feather.REPEAT, "水平镜像翻转", false, () -> {
            flippedH[0] = !flippedH[0];
            applyTransform.run();
        });

        Button copyBtn = previewBtn(Feather.COPY, "复制图片", false, () -> {
            if (loadedImage[0] != null) {
                ClipboardContent cc = new ClipboardContent();
                cc.putImage(loadedImage[0]);
                Clipboard.getSystemClipboard().setContent(cc);
                notifyToast.accept("图片已复制到剪贴板");
            }
        });
        Button saveBtn = previewBtn(Feather.DOWNLOAD, "另存为图片", false, () -> {
            if (saveImage(stage, loadedImage[0])) {
                notifyToast.accept("图片已保存");
            }
        });

        StackPane stageRoot = new StackPane();
        stageRoot.getStyleClass().add("ox-transparent-stage-root");
        stageRoot.setPadding(new Insets(SHADOW_PAD));

        BorderPane card = new BorderPane();
        card.getStyleClass().add("ox-preview-root");

        FontIcon maxIcon = new FontIcon(Feather.MAXIMIZE_2);
        maxIcon.setIconSize(15);
        Button maxBtn = new Button();
        maxBtn.getStyleClass().add("ox-preview-btn");
        maxBtn.setGraphic(maxIcon);
        maxBtn.setTooltip(new Tooltip("最大化 / 还原"));

        Runnable toggleMax = () -> {
            if (maximized[0]) {
                maximized[0] = false;
                stageRoot.setPadding(new Insets(SHADOW_PAD));
                card.getStyleClass().remove("is-maximized");
                maxIcon.setIconCode(Feather.MAXIMIZE_2);
                if (prevBounds[0] != null) {
                    stage.setX(prevBounds[0].getMinX());
                    stage.setY(prevBounds[0].getMinY());
                    stage.setWidth(prevBounds[0].getWidth());
                    stage.setHeight(prevBounds[0].getHeight());
                }
            } else {
                prevBounds[0] = new Rectangle2D(stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight());
                maximized[0] = true;
                stageRoot.setPadding(Insets.EMPTY);
                if (!card.getStyleClass().contains("is-maximized")) {
                    card.getStyleClass().add("is-maximized");
                }
                maxIcon.setIconCode(Feather.MINIMIZE_2);
                Rectangle2D screen = Screen.getScreensForRectangle(stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight())
                        .stream().findFirst().orElse(Screen.getPrimary()).getVisualBounds();
                stage.setX(screen.getMinX());
                stage.setY(screen.getMinY());
                stage.setWidth(screen.getWidth());
                stage.setHeight(screen.getHeight());
            }
        };
        maxBtn.setOnAction(e -> toggleMax.run());

        Button close = previewBtn(Feather.X, "关闭 (ESC)", true, stage::close);

        Label title = new Label("图片预览");
        title.getStyleClass().add("ox-preview-title");

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox toolbar = new HBox(7,
                title, sizeMetaLabel, spacer,
                zoomOut, zoomPill, zoomIn, oneToOne, fitBtn,
                divider(),
                rotateLeft, rotateRight, flipBtn,
                divider(),
                copyBtn, saveBtn,
                divider(),
                maxBtn, close
        );
        toolbar.getStyleClass().add("ox-preview-bar");
        toolbar.setAlignment(Pos.CENTER_LEFT);
        WindowChromeHelper.makeDraggable(stage, toolbar);
        toolbar.setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 2
                    && (e.getTarget() == toolbar || e.getTarget() == spacer)) {
                toggleMax.run();
            }
        });

        card.setTop(toolbar);
        card.setCenter(centerStack);
        stageRoot.getChildren().add(card);

        double initW = CARD_W + SHADOW_PAD * 2;
        double initH = CARD_H + SHADOW_PAD * 2;
        Scene scene = new Scene(stageRoot, initW, initH);
        scene.setFill(Color.TRANSPARENT);
        ThemeManager.attach(scene);
        WindowChromeHelper.enableResize(stage, scene, 560, 420);

        scene.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                stage.close();
            } else if (e.getCode() == KeyCode.PLUS || e.getCode() == KeyCode.EQUALS || e.getCode() == KeyCode.ADD) {
                zoomIn.fire();
            } else if (e.getCode() == KeyCode.MINUS || e.getCode() == KeyCode.SUBTRACT) {
                zoomOut.fire();
            } else if (e.getCode() == KeyCode.DIGIT0 || e.getCode() == KeyCode.NUMPAD0) {
                fitBtn.fire();
            } else if (e.getCode() == KeyCode.R) {
                rotateRight.fire();
            } else if (e.getCode() == KeyCode.L) {
                rotateLeft.fire();
            }
        });

        stage.setScene(scene);
        WindowChromeHelper.centerOnOwner(stage, owner, initW, initH);
        stage.show();

        // 在 stage.show() 之后再加载并适配，保证 viewportBounds 已就绪
        MediaCache.load(imageUrl, false, 1800, 1800, img -> {
            loadedImage[0] = img;
            loading.setVisible(false);
            sizeMetaLabel.setText(Math.round(img.getWidth()) + " × " + Math.round(img.getHeight()));
            imageView.setImage(img);
            Platform.runLater(fitToWindow);
        }, () -> loading.setText("图片加载失败"));
    }

    private static Region divider() {
        Region r = new Region();
        r.getStyleClass().add("ox-preview-sep");
        return r;
    }

    private static Button previewBtn(Feather icon, String tip, boolean isClose, Runnable action) {
        Button b = new Button();
        b.getStyleClass().add("ox-preview-btn");
        if (isClose) {
            b.getStyleClass().add("ox-preview-btn-close");
        }
        FontIcon fi = new FontIcon(icon);
        fi.setIconSize(15);
        b.setGraphic(fi);
        b.setTooltip(new Tooltip(tip));
        b.setOnAction(e -> action.run());
        return b;
    }

    private static boolean saveImage(Stage stage, Image img) {
        if (img == null) {
            return false;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("保存图片");
        chooser.setInitialFileName("oxygen-image.png");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("PNG 图片", "*.png"));
        File file = chooser.showSaveDialog(stage);
        if (file == null) {
            return false;
        }
        try {
            BufferedImage bi = SwingFXUtils.fromFXImage(img, null);
            if (bi != null) {
                ImageIO.write(bi, "png", file);
                return true;
            }
        } catch (Exception e) {
            log.error("Save preview image failed", e);
        }
        return false;
    }
}
