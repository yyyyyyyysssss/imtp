package org.imtp.desktop.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.prefs.Preferences;

/**
 * 桌面端偏好配置持久化中心（原子写入 settings.json，支持实时订阅变更并自动迁移旧版 Preferences）
 */
@Slf4j
public final class AppSettingsStore {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private static final List<Consumer<AppSettings>> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile AppSettings current;

    private AppSettingsStore() {
    }

    public static AppSettings get() {
        AppSettings s = current;
        if (s != null) {
            return s;
        }
        synchronized (AppSettingsStore.class) {
            if (current == null) {
                current = loadOrMigrate();
            }
            return current;
        }
    }

    public static void update(Consumer<AppSettings> mutator) {
        if (mutator == null) {
            return;
        }
        AppSettings snapshot;
        synchronized (AppSettingsStore.class) {
            AppSettings s = get();
            mutator.accept(s);
            saveAtomically(s);
            snapshot = s;
        }
        for (Consumer<AppSettings> listener : LISTENERS) {
            try {
                listener.accept(snapshot);
            } catch (Exception e) {
                log.debug("Settings listener error: {}", e.getMessage());
            }
        }
    }

    public static void addListener(Consumer<AppSettings> listener) {
        if (listener != null) {
            LISTENERS.add(listener);
        }
    }

    public static void removeListener(Consumer<AppSettings> listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    private static AppSettings loadOrMigrate() {
        Path file = AppPaths.getSettingsFile();
        if (Files.exists(file)) {
            try {
                AppSettings loaded = MAPPER.readValue(file.toFile(), AppSettings.class);
                if (loaded != null) {
                    normalize(loaded);
                    return loaded;
                }
            } catch (Exception e) {
                log.warn("Failed to parse settings.json, recreating defaults: {}", e.getMessage());
            }
        }

        // 首次迁移旧版 java.util.prefs.Preferences 中的主题与记住账号设置
        AppSettings defaults = new AppSettings();
        try {
            Preferences themePrefs = Preferences.userRoot().node("org/imtp/desktop/ui");
            defaults.setDarkMode(themePrefs.getBoolean("oxygen_dark_mode", false));
        } catch (Exception ignored) {
        }
        try {
            Preferences loginPrefs = Preferences.userRoot().node("org/imtp/desktop/ui/views");
            defaults.setRememberUsername(loginPrefs.getBoolean("oxygen_remember_username", true));
            defaults.setLastUsername(loginPrefs.get("oxygen_last_username", ""));
        } catch (Exception ignored) {
        }
        normalize(defaults);
        saveAtomically(defaults);
        return defaults;
    }

    private static void normalize(AppSettings s) {
        if (s.getMaxCacheSizeMb() < 128) {
            s.setMaxCacheSizeMb(256);
        }
        if (s.getWindowWidth() < 940) {
            s.setWindowWidth(1160);
        }
        if (s.getWindowHeight() < 640) {
            s.setWindowHeight(740);
        }
        if (s.getLastUsername() == null) {
            s.setLastUsername("");
        }
        if (s.getCustomDataDir() == null) {
            s.setCustomDataDir("");
        }
        if (s.getCustomCacheDir() == null) {
            s.setCustomCacheDir("");
        }
    }

    private static void saveAtomically(AppSettings settings) {
        Path file = AppPaths.getSettingsFile();
        Path tmp = file.resolveSibling("settings." + UUID.randomUUID() + ".tmp");
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            MAPPER.writeValue(tmp.toFile(), settings);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            log.warn("Failed to save settings.json: {}", e.getMessage());
            try {
                Files.deleteIfExists(tmp);
            } catch (Exception ignored) {
            }
        }
    }
}
