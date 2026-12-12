package org.imtp.desktop.storage;

import lombok.extern.slf4j.Slf4j;

import java.awt.Desktop;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 跨平台标准应用目录管理器（兼容 Windows / macOS / Linux + 绿色便携模式 + 用户自定义覆盖）：
 * - Windows：
 *   - 配置与 SQLite 数据：%APPDATA%\OxygenIM\config 与 %APPDATA%\OxygenIM\data
 *   - 媒体/视频缓存：%LOCALAPPDATA%\OxygenIM\cache
 * - macOS：
 *   - 配置与 SQLite 数据：~/Library/Application Support/OxygenIM/{config,data}
 *   - 媒体/视频缓存：~/Library/Caches/OxygenIM
 * - Linux（严格遵循 XDG Base Directory Specification）：
 *   - 配置：$XDG_CONFIG_HOME/oxygen-im（默认 ~/.config/oxygen-im）
 *   - 数据：$XDG_DATA_HOME/oxygen-im/data（默认 ~/.local/share/oxygen-im/data）
 *   - 缓存：$XDG_CACHE_HOME/oxygen-im（默认 ~/.cache/oxygen-im）
 * - 绿色便携版：若程序同级目录存在 portable.flag 且可写，则自动将 config/data/cache 置于程序目录内。
 */
@Slf4j
public final class AppPaths {

    private static final String OS_NAME = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    private static final boolean IS_WINDOWS = OS_NAME.contains("win");
    private static final boolean IS_MAC = OS_NAME.contains("mac");

    private static final Path PORTABLE_ROOT = detectPortableRoot();

    private AppPaths() {
    }

    public static boolean isPortableMode() {
        return PORTABLE_ROOT != null;
    }

    /**
     * 轻量引导配置目录（始终保持固定位置，存放 settings.json）
     */
    public static Path getConfigDir() {
        Path dir;
        if (PORTABLE_ROOT != null) {
            dir = PORTABLE_ROOT.resolve("config");
        } else if (IS_WINDOWS) {
            dir = resolveWinRoaming().resolve("OxygenIM").resolve("config");
        } else if (IS_MAC) {
            dir = userHome().resolve("Library").resolve("Application Support").resolve("OxygenIM").resolve("config");
        } else {
            dir = resolveXdg("XDG_CONFIG_HOME", ".config").resolve("oxygen-im");
        }
        return ensureDir(dir);
    }

    public static Path getSettingsFile() {
        return getConfigDir().resolve("settings.json");
    }

    /**
     * 默认 SQLite 数据目录（与 cache 严格隔离，防止清理工具误删）
     */
    public static Path getDefaultDataDir() {
        Path dir;
        if (PORTABLE_ROOT != null) {
            dir = PORTABLE_ROOT.resolve("data");
        } else if (IS_WINDOWS) {
            dir = resolveWinRoaming().resolve("OxygenIM").resolve("data");
        } else if (IS_MAC) {
            dir = userHome().resolve("Library").resolve("Application Support").resolve("OxygenIM").resolve("data");
        } else {
            dir = resolveXdg("XDG_DATA_HOME", ".local/share").resolve("oxygen-im").resolve("data");
        }
        return ensureDir(dir);
    }

    /**
     * 当前生效的 SQLite 数据目录（优先使用用户在设置中指定的自定义路径）
     */
    public static Path getDataDir() {
        String custom = AppSettingsStore.get().getCustomDataDir();
        if (custom != null && !custom.isBlank()) {
            try {
                Path p = Path.of(custom.trim());
                Files.createDirectories(p);
                if (Files.isWritable(p)) {
                    return p;
                }
            } catch (Exception e) {
                log.warn("Custom data dir {} unavailable, falling back to default: {}", custom, e.getMessage());
            }
        }
        return getDefaultDataDir();
    }

    public static Path getUserDatabaseFile(long userId) {
        return getDataDir().resolve("u_" + userId + ".db");
    }

    /**
     * 默认图片/视频缓存目录
     */
    public static Path getDefaultCacheDir() {
        Path dir;
        if (PORTABLE_ROOT != null) {
            dir = PORTABLE_ROOT.resolve("cache");
        } else if (IS_WINDOWS) {
            dir = resolveWinLocal().resolve("OxygenIM").resolve("cache");
        } else if (IS_MAC) {
            dir = userHome().resolve("Library").resolve("Caches").resolve("OxygenIM");
        } else {
            dir = resolveXdg("XDG_CACHE_HOME", ".cache").resolve("oxygen-im");
        }
        return ensureDir(dir);
    }

    /**
     * 当前生效的缓存根目录（优先使用用户在设置中指定的自定义路径）
     */
    public static Path getCacheDir() {
        String custom = AppSettingsStore.get().getCustomCacheDir();
        if (custom != null && !custom.isBlank()) {
            try {
                Path p = Path.of(custom.trim());
                Files.createDirectories(p);
                if (Files.isWritable(p)) {
                    return p;
                }
            } catch (Exception e) {
                log.warn("Custom cache dir {} unavailable, falling back to default: {}", custom, e.getMessage());
            }
        }
        return getDefaultCacheDir();
    }

    public static Path getMediaCacheDir() {
        return ensureDir(getCacheDir().resolve("media"));
    }

    public static Path getVideoCacheDir() {
        return ensureDir(getCacheDir().resolve("video"));
    }

    /**
     * 跨平台在系统文件管理器中打开指定目录（Windows 资源管理器 / macOS Finder / Linux xdg-open）
     */
    public static void openInFileManager(Path dir) {
        if (dir == null) {
            return;
        }
        Path target = ensureDir(dir);
        Thread.ofVirtual().name("oxygen-open-dir").start(() -> {
            try {
                if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                    Desktop.getDesktop().open(target.toFile());
                    return;
                }
            } catch (Exception e) {
                log.debug("Desktop.open fallback triggered: {}", e.getMessage());
            }
            try {
                ProcessBuilder pb;
                if (IS_WINDOWS) {
                    pb = new ProcessBuilder("explorer.exe", target.toAbsolutePath().toString());
                } else if (IS_MAC) {
                    pb = new ProcessBuilder("open", target.toAbsolutePath().toString());
                } else {
                    pb = new ProcessBuilder("xdg-open", target.toAbsolutePath().toString());
                }
                pb.start();
            } catch (Exception ex) {
                log.warn("Failed to open directory {}: {}", target, ex.getMessage());
            }
        });
    }

    public static long calculateDirectorySize(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return 0L;
        }
        AtomicLong total = new AtomicLong(0L);
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) {
                        total.addAndGet(attrs.size());
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception ignored) {
        }
        return total.get();
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format(Locale.ROOT, "%.1f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024) {
            return String.format(Locale.ROOT, "%.1f MB", mb);
        }
        return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0);
    }

    private static Path detectPortableRoot() {
        try {
            Path codeDir = Path.of(AppPaths.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path parent = Files.isDirectory(codeDir) ? codeDir : codeDir.getParent();
            if (parent != null) {
                Path flag = parent.resolve("portable.flag");
                if (Files.exists(flag) && Files.isWritable(parent)) {
                    return parent;
                }
                // jpackage app-image 中 jar 位于 app/ 子目录，兼容检测上层根目录
                Path grandParent = parent.getParent();
                if (grandParent != null && Files.exists(grandParent.resolve("portable.flag"))
                        && Files.isWritable(grandParent)) {
                    return grandParent;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static Path resolveWinRoaming() {
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isBlank()) {
            return Path.of(appData);
        }
        return userHome().resolve("AppData").resolve("Roaming");
    }

    private static Path resolveWinLocal() {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            return Path.of(localAppData);
        }
        return userHome().resolve("AppData").resolve("Local");
    }

    private static Path resolveXdg(String envKey, String fallbackRelative) {
        String env = System.getenv(envKey);
        if (env != null && !env.isBlank()) {
            return Path.of(env);
        }
        return userHome().resolve(fallbackRelative);
    }

    private static Path userHome() {
        return Path.of(System.getProperty("user.home", "."));
    }

    private static Path ensureDir(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (Exception e) {
            log.warn("Failed to create directory {}: {}", dir, e.getMessage());
        }
        return dir;
    }
}
