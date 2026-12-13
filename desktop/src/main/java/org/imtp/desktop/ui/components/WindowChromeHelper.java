package org.imtp.desktop.ui.components;

import javafx.geometry.Rectangle2D;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Tooltip;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.stage.Screen;
import javafx.stage.Stage;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

/**
 * 现代无边框窗口拖拽、边缘缩放与右上角最小化/最大化/关闭按钮组
 */
public final class WindowChromeHelper {

    private static final int BORDER = 6;

    private WindowChromeHelper() {
    }

    public static void makeDraggable(Stage stage, Node dragArea) {
        final double[] state = new double[3]; // offsetX, offsetY, dragging(1/0)

        dragArea.setOnMousePressed(e -> {
            if (!e.isPrimaryButtonDown()) {
                state[2] = 0;
                return;
            }
            if (isInteractiveTarget(e.getTarget())) {
                state[2] = 0;
                return;
            }
            Scene sc = stage.getScene();
            if (sc != null && sc.getCursor() != null && sc.getCursor() != Cursor.DEFAULT) {
                state[2] = 0;
                return;
            }
            state[0] = e.getSceneX();
            state[1] = e.getSceneY();
            state[2] = 1;
        });

        dragArea.setOnMouseDragged(e -> {
            if (state[2] != 1 || !e.isPrimaryButtonDown()) {
                return;
            }
            if (isMaximized(stage)) {
                double ratio = stage.getWidth() > 0 ? e.getSceneX() / stage.getWidth() : 0.5;
                toggleMaximize(stage);
                state[0] = stage.getWidth() * ratio;
                state[1] = Math.min(24, e.getSceneY());
            }
            stage.setX(e.getScreenX() - state[0]);
            stage.setY(e.getScreenY() - state[1]);
        });

        dragArea.setOnMouseReleased(e -> state[2] = 0);

        dragArea.setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 2
                    && stage.isResizable() && !isInteractiveTarget(e.getTarget())) {
                toggleMaximize(stage);
            }
        });
    }

    private static boolean isInteractiveTarget(Object target) {
        if (!(target instanceof Node node)) {
            return false;
        }
        Node cur = node;
        while (cur != null) {
            if (cur instanceof javafx.scene.control.ButtonBase
                    || cur instanceof javafx.scene.control.TextInputControl
                    || cur instanceof javafx.scene.control.ScrollBar
                    || cur instanceof javafx.scene.control.Slider) {
                return true;
            }
            cur = cur.getParent();
        }
        return false;
    }

    public static void enableResize(Stage stage, Scene scene, double minW, double minH) {
        final Cursor[] activeCursor = {null};
        final double[] start = new double[6]; // mouseX, mouseY, x, y, w, h

        scene.addEventFilter(MouseEvent.MOUSE_MOVED, e -> {
            if (isMaximized(stage)) {
                if (scene.getCursor() != null) {
                    scene.setCursor(null);
                }
                return;
            }
            double x = e.getSceneX();
            double y = e.getSceneY();
            double w = scene.getWidth();
            double h = scene.getHeight();
            boolean left = x < BORDER;
            boolean right = x > w - BORDER;
            boolean top = y < BORDER;
            boolean bottom = y > h - BORDER;

            // 非边缘区域必须设为 null（而非 Cursor.DEFAULT），否则会覆盖子控件的 TEXT / HAND 等原生鼠标样式
            Cursor c = null;
            if (left && top) c = Cursor.NW_RESIZE;
            else if (left && bottom) c = Cursor.SW_RESIZE;
            else if (right && top) c = Cursor.NE_RESIZE;
            else if (right && bottom) c = Cursor.SE_RESIZE;
            else if (left) c = Cursor.W_RESIZE;
            else if (right) c = Cursor.E_RESIZE;
            else if (top) c = Cursor.N_RESIZE;
            else if (bottom) c = Cursor.S_RESIZE;
            if (scene.getCursor() != c) {
                scene.setCursor(c);
            }
        });

        scene.addEventFilter(MouseEvent.MOUSE_PRESSED, e -> {
            activeCursor[0] = scene.getCursor();
            if (activeCursor[0] != null && activeCursor[0] != Cursor.DEFAULT) {
                start[0] = e.getScreenX();
                start[1] = e.getScreenY();
                start[2] = stage.getX();
                start[3] = stage.getY();
                start[4] = stage.getWidth();
                start[5] = stage.getHeight();
            }
        });

        scene.addEventFilter(MouseEvent.MOUSE_DRAGGED, e -> {
            Cursor c = activeCursor[0];
            if (c == null || c == Cursor.DEFAULT || isMaximized(stage)) {
                return;
            }
            double dx = e.getScreenX() - start[0];
            double dy = e.getScreenY() - start[1];

            if (c == Cursor.E_RESIZE || c == Cursor.NE_RESIZE || c == Cursor.SE_RESIZE) {
                stage.setWidth(Math.max(minW, start[4] + dx));
            }
            if (c == Cursor.S_RESIZE || c == Cursor.SW_RESIZE || c == Cursor.SE_RESIZE) {
                stage.setHeight(Math.max(minH, start[5] + dy));
            }
            if (c == Cursor.W_RESIZE || c == Cursor.NW_RESIZE || c == Cursor.SW_RESIZE) {
                double newW = Math.max(minW, start[4] - dx);
                stage.setX(start[2] + (start[4] - newW));
                stage.setWidth(newW);
            }
            if (c == Cursor.N_RESIZE || c == Cursor.NW_RESIZE || c == Cursor.NE_RESIZE) {
                double newH = Math.max(minH, start[5] - dy);
                stage.setY(start[3] + (start[5] - newH));
                stage.setHeight(newH);
            }
        });
    }

    public static HBox createWindowControls(Stage stage, boolean showMaximize, Runnable onClose) {
        HBox box = new HBox();
        box.getStyleClass().add("ox-win-controls");

        Button minBtn = new Button();
        minBtn.getStyleClass().add("ox-win-btn");
        minBtn.setGraphic(new FontIcon(Feather.MINUS));
        minBtn.setTooltip(new Tooltip("最小化"));
        minBtn.setOnAction(e -> stage.setIconified(true));
        box.getChildren().add(minBtn);

        if (showMaximize) {
            Button maxBtn = new Button();
            maxBtn.getStyleClass().add("ox-win-btn");
            FontIcon maxIcon = new FontIcon(Feather.SQUARE);
            maxBtn.setGraphic(maxIcon);
            maxBtn.setTooltip(new Tooltip("最大化 / 还原"));
            maxBtn.setOnAction(e -> {
                toggleMaximize(stage);
                maxIcon.setIconCode(isMaximized(stage) ? Feather.COPY : Feather.SQUARE);
            });
            box.getChildren().add(maxBtn);
        }

        Button closeBtn = new Button();
        closeBtn.getStyleClass().addAll("ox-win-btn", "ox-win-btn-close");
        closeBtn.setGraphic(new FontIcon(Feather.X));
        closeBtn.setTooltip(new Tooltip("关闭"));
        closeBtn.setOnAction(e -> {
            if (onClose != null) {
                onClose.run();
            } else {
                stage.close();
            }
        });
        box.getChildren().add(closeBtn);
        return box;
    }

    public static void centerOnOwner(Stage popup, Stage owner, double popupWidth, double popupHeight) {
        if (popup == null) {
            return;
        }
        if (owner != null && owner.isShowing()) {
            double targetX = owner.getX() + (owner.getWidth() - popupWidth) / 2.0;
            double targetY = owner.getY() + (owner.getHeight() - popupHeight) / 2.0;
            Rectangle2D screen = Screen.getScreensForRectangle(
                            owner.getX(), owner.getY(), Math.max(1, owner.getWidth()), Math.max(1, owner.getHeight()))
                    .stream()
                    .findFirst()
                    .orElse(Screen.getPrimary())
                    .getVisualBounds();
            double clampedX = Math.max(screen.getMinX() + 12, Math.min(targetX, screen.getMaxX() - popupWidth - 12));
            double clampedY = Math.max(screen.getMinY() + 12, Math.min(targetY, screen.getMaxY() - popupHeight - 12));
            popup.setX(clampedX);
            popup.setY(clampedY);
        } else {
            popup.centerOnScreen();
        }
    }

    private static boolean isMaximized(Stage stage) {
        return Boolean.TRUE.equals(stage.getProperties().get("ox_maximized"));
    }

    private static void toggleMaximize(Stage stage) {
        if (isMaximized(stage)) {
            Rectangle2D prev = (Rectangle2D) stage.getProperties().get("ox_prev_bounds");
            stage.getProperties().put("ox_maximized", false);
            if (prev != null) {
                stage.setX(prev.getMinX());
                stage.setY(prev.getMinY());
                stage.setWidth(prev.getWidth());
                stage.setHeight(prev.getHeight());
            }
        } else {
            stage.getProperties().put("ox_prev_bounds",
                    new Rectangle2D(stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight()));
            stage.getProperties().put("ox_maximized", true);
            Rectangle2D bounds = Screen.getScreensForRectangle(stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight())
                    .stream().findFirst().orElse(Screen.getPrimary()).getVisualBounds();
            stage.setX(bounds.getMinX());
            stage.setY(bounds.getMinY());
            stage.setWidth(bounds.getWidth());
            stage.setHeight(bounds.getHeight());
        }
    }
}
