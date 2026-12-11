package org.imtp.desktop.ui;

import atlantafx.base.theme.PrimerDark;
import atlantafx.base.theme.PrimerLight;
import javafx.application.Application;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.scene.Scene;

import java.net.URL;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.prefs.Preferences;

/**
 * 统一双主题管理器（Oxygen 浅色 & 深空暗黑），对齐 web-ui 视觉体系并持久化偏好。
 */
public final class ThemeManager {

    private static final String PREF_KEY = "oxygen_dark_mode";
    private static final Preferences PREFS = Preferences.userNodeForPackage(ThemeManager.class);
    private static final BooleanProperty DARK_MODE = new SimpleBooleanProperty(PREFS.getBoolean(PREF_KEY, false));
    private static final Set<Scene> TRACKED_SCENES = Collections.newSetFromMap(new WeakHashMap<>());

    private static final String BASE_CSS = resource("/css/oxygen-base.css");
    private static final String LIGHT_CSS = resource("/css/oxygen-light.css");
    private static final String DARK_CSS = resource("/css/oxygen-dark.css");

    private ThemeManager() {
    }

    public static void init() {
        applyGlobalUserAgent(DARK_MODE.get());
    }

    public static BooleanProperty darkModeProperty() {
        return DARK_MODE;
    }

    public static boolean isDark() {
        return DARK_MODE.get();
    }

    public static void toggle() {
        setDark(!DARK_MODE.get());
    }

    public static void setDark(boolean dark) {
        if (DARK_MODE.get() == dark) {
            return;
        }
        DARK_MODE.set(dark);
        PREFS.putBoolean(PREF_KEY, dark);
        applyGlobalUserAgent(dark);
        for (Scene scene : TRACKED_SCENES) {
            applyToScene(scene);
        }
    }

    public static void attach(Scene scene) {
        if (scene == null) {
            return;
        }
        TRACKED_SCENES.add(scene);
        applyToScene(scene);
    }

    private static void applyGlobalUserAgent(boolean dark) {
        Application.setUserAgentStylesheet(
                dark ? new PrimerDark().getUserAgentStylesheet()
                        : new PrimerLight().getUserAgentStylesheet());
    }

    private static void applyToScene(Scene scene) {
        scene.getStylesheets().removeAll(BASE_CSS, LIGHT_CSS, DARK_CSS);
        if (BASE_CSS != null) {
            scene.getStylesheets().add(BASE_CSS);
        }
        String themeCss = DARK_MODE.get() ? DARK_CSS : LIGHT_CSS;
        if (themeCss != null) {
            scene.getStylesheets().add(themeCss);
        }
        if (scene.getRoot() != null) {
            scene.getRoot().getStyleClass().removeAll("theme-light", "theme-dark");
            scene.getRoot().getStyleClass().add(DARK_MODE.get() ? "theme-dark" : "theme-light");
        }
    }

    private static String resource(String path) {
        URL url = ThemeManager.class.getResource(path);
        return url != null ? url.toExternalForm() : null;
    }
}
