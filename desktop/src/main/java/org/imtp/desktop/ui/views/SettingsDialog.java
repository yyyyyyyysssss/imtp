package org.imtp.desktop.ui.views;

import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.SimpleDoubleProperty;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.stage.DirectoryChooser;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;
import org.imtp.desktop.media.MediaCache;
import org.imtp.desktop.storage.AppPaths;
import org.imtp.desktop.storage.AppSettings;
import org.imtp.desktop.storage.AppSettingsStore;
import org.imtp.desktop.storage.LocalDatabase;
import org.imtp.desktop.ui.ThemeManager;
import org.imtp.desktop.ui.components.WindowChromeHelper;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

import java.io.File;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

/**
 * Oxygen 双主题系统设置弹窗（通用与外观 + 存储与缓存目录管理）
 */
public final class SettingsDialog {

    private static final double SHADOW_PAD = 16;
    private static final double CARD_W = 680;
    private static final double CARD_H = 520;
    private static Stage activeStage;

    private SettingsDialog() {
    }

    public static void show(Stage owner) {
        if (activeStage != null && activeStage.isShowing()) {
            activeStage.toFront();
            activeStage.requestFocus();
            return;
        }

        Stage stage = new Stage(StageStyle.TRANSPARENT);
        activeStage = stage;
        if (owner != null && owner.isShowing()) {
            stage.initOwner(owner);
        }
        stage.initModality(Modality.WINDOW_MODAL);

        StackPane stageRoot = new StackPane();
        stageRoot.getStyleClass().add("ox-transparent-stage-root");
        stageRoot.setPadding(new Insets(SHADOW_PAD));

        BorderPane card = new BorderPane();
        card.getStyleClass().add("ox-settings-card");

        // 顶部状态反馈 Toast
        Label toastLabel = new Label();
        toastLabel.getStyleClass().add("ox-settings-toast");
        toastLabel.setVisible(false);
        toastLabel.setMouseTransparent(true);
        StackPane.setAlignment(toastLabel, Pos.BOTTOM_CENTER);
        StackPane.setMargin(toastLabel, new Insets(0, 0, 18, 0));

        PauseTransition toastHide = new PauseTransition(Duration.millis(2200));
        toastHide.setOnFinished(e -> toastLabel.setVisible(false));
        java.util.function.Consumer<String> showToast = msg -> Platform.runLater(() -> {
            toastLabel.setText(msg);
            toastLabel.setVisible(true);
            toastHide.playFromStart();
        });

        // 左侧导航栏
        Label navTitle = new Label("设置");
        navTitle.getStyleClass().add("ox-sidebar-title");
        navTitle.setPadding(new Insets(4, 6, 12, 8));

        Button generalNav = createNavItem(Feather.SLIDERS, "通用与外观");
        Button storageNav = createNavItem(Feather.HARD_DRIVE, "存储与缓存");

        VBox leftNav = new VBox(4, navTitle, generalNav, storageNav);
        leftNav.getStyleClass().add("ox-settings-nav");
        WindowChromeHelper.makeDraggable(stage, leftNav);

        // 右侧顶栏
        Label pageTitle = new Label("通用与外观");
        pageTitle.getStyleClass().add("ox-room-title");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Button closeBtn = new Button();
        closeBtn.getStyleClass().addAll("ox-preview-btn", "ox-preview-btn-close");
        FontIcon xIcon = new FontIcon(Feather.X);
        xIcon.setIconSize(15);
        closeBtn.setGraphic(xIcon);
        closeBtn.setTooltip(new Tooltip("关闭 (Esc)"));
        closeBtn.setOnAction(e -> stage.close());

        HBox topBar = new HBox(10, pageTitle, spacer, closeBtn);
        topBar.getStyleClass().add("ox-settings-header");
        topBar.setAlignment(Pos.CENTER_LEFT);
        WindowChromeHelper.makeDraggable(stage, topBar);

        VBox generalPane = buildGeneralPane(showToast);
        VBox storagePane = buildStoragePane(stage, showToast);

        ScrollPane contentScroll = new ScrollPane(generalPane);
        contentScroll.getStyleClass().add("ox-preview-scroll");
        contentScroll.setFitToWidth(true);
        contentScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);

        Runnable selectGeneral = () -> {
            generalNav.getStyleClass().remove("is-active");
            storageNav.getStyleClass().remove("is-active");
            generalNav.getStyleClass().add("is-active");
            pageTitle.setText("通用与外观");
            contentScroll.setContent(generalPane);
        };
        Runnable selectStorage = () -> {
            generalNav.getStyleClass().remove("is-active");
            storageNav.getStyleClass().remove("is-active");
            storageNav.getStyleClass().add("is-active");
            pageTitle.setText("存储与缓存");
            contentScroll.setContent(storagePane);
        };
        generalNav.setOnAction(e -> selectGeneral.run());
        storageNav.setOnAction(e -> selectStorage.run());
        selectGeneral.run();

        BorderPane rightPane = new BorderPane();
        rightPane.setTop(topBar);
        rightPane.setCenter(contentScroll);

        card.setLeft(leftNav);
        card.setCenter(rightPane);

        StackPane cardOverlay = new StackPane(card, toastLabel);
        stageRoot.getChildren().add(cardOverlay);

        double initW = CARD_W + SHADOW_PAD * 2;
        double initH = CARD_H + SHADOW_PAD * 2;
        Scene scene = new Scene(stageRoot, initW, initH);
        scene.setFill(Color.TRANSPARENT);
        ThemeManager.attach(scene);
        scene.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                stage.close();
            }
        });

        stage.setOnHidden(e -> {
            if (activeStage == stage) {
                activeStage = null;
            }
        });

        stage.setScene(scene);
        WindowChromeHelper.centerOnOwner(stage, owner, initW, initH);
        stage.show();
    }

    private static VBox buildGeneralPane(java.util.function.Consumer<String> showToast) {
        AppSettings s = AppSettingsStore.get();

        // 1. 外观主题
        Button lightBtn = segBtn("浅色 Oxygen");
        Button darkBtn = segBtn("深空暗黑");
        Runnable syncThemeBtns = () -> {
            boolean dark = ThemeManager.isDark();
            lightBtn.getStyleClass().remove("is-active");
            darkBtn.getStyleClass().remove("is-active");
            (dark ? darkBtn : lightBtn).getStyleClass().add("is-active");
        };
        syncThemeBtns.run();
        lightBtn.setOnAction(e -> {
            ThemeManager.setDark(false);
            syncThemeBtns.run();
        });
        darkBtn.setOnAction(e -> {
            ThemeManager.setDark(true);
            syncThemeBtns.run();
        });
        HBox themeSeg = new HBox(4, lightBtn, darkBtn);
        themeSeg.getStyleClass().add("ox-seg-group");

        // 2. 发送快捷键
        Button enterBtn = segBtn("Enter 发送");
        Button ctrlEnterBtn = segBtn("Ctrl + Enter");
        Runnable syncKeyBtns = () -> {
            boolean ctrl = AppSettingsStore.get().isSendWithCtrlEnter();
            enterBtn.getStyleClass().remove("is-active");
            ctrlEnterBtn.getStyleClass().remove("is-active");
            (ctrl ? ctrlEnterBtn : enterBtn).getStyleClass().add("is-active");
        };
        syncKeyBtns.run();
        enterBtn.setOnAction(e -> {
            AppSettingsStore.update(cfg -> cfg.setSendWithCtrlEnter(false));
            syncKeyBtns.run();
            showToast.accept("已切换为 Enter 发送 / Shift+Enter 换行");
        });
        ctrlEnterBtn.setOnAction(e -> {
            AppSettingsStore.update(cfg -> cfg.setSendWithCtrlEnter(true));
            syncKeyBtns.run();
            showToast.accept("已切换为 Ctrl+Enter 发送 / Enter 换行");
        });
        HBox keySeg = new HBox(4, enterBtn, ctrlEnterBtn);
        keySeg.getStyleClass().add("ox-seg-group");

        // 3. 关闭主窗口行为
        Button trayBtn = segBtn("最小化到托盘");
        Button quitBtn = segBtn("直接退出");
        Runnable syncCloseBtns = () -> {
            boolean toTray = AppSettingsStore.get().isCloseToTray();
            trayBtn.getStyleClass().remove("is-active");
            quitBtn.getStyleClass().remove("is-active");
            (toTray ? trayBtn : quitBtn).getStyleClass().add("is-active");
        };
        syncCloseBtns.run();
        trayBtn.setOnAction(e -> {
            AppSettingsStore.update(cfg -> cfg.setCloseToTray(true));
            syncCloseBtns.run();
            showToast.accept("关闭窗口时将常驻右下角系统托盘");
        });
        quitBtn.setOnAction(e -> {
            AppSettingsStore.update(cfg -> cfg.setCloseToTray(false));
            syncCloseBtns.run();
            showToast.accept("关闭窗口时将直接退出程序");
        });
        HBox closeSeg = new HBox(4, trayBtn, quitBtn);
        closeSeg.getStyleClass().add("ox-seg-group");

        // 4. 托盘消息闪烁提醒
        CheckBox flashCheck = new CheckBox("窗口隐藏或最小化期间收到新消息时，闪烁系统托盘图标");
        flashCheck.getStyleClass().add("ox-login-check");
        flashCheck.setSelected(s.isTrayFlashOnMessage());
        flashCheck.selectedProperty().addListener((obs, o, selected) ->
                AppSettingsStore.update(cfg -> cfg.setTrayFlashOnMessage(selected)));

        VBox group1 = new VBox(
                settingRow("界面主题", "在 Oxygen 浅色与深空暗黑之间即时切换", themeSeg, true),
                settingRow("发送快捷键", "切换消息输入框的发送按键习惯", keySeg, true),
                settingRow("点击关闭按钮", "控制主窗口右上角 × 按钮的行为", closeSeg, false)
        );
        group1.getStyleClass().add("ox-settings-group");

        VBox group2 = new VBox(flashCheck);
        group2.getStyleClass().add("ox-settings-group");
        group2.setPadding(new Insets(14, 16, 14, 16));

        VBox pane = new VBox(16,
                sectionKicker("外观与交互"),
                group1,
                sectionKicker("消息提醒"),
                group2
        );
        pane.setPadding(new Insets(20, 24, 28, 24));
        return pane;
    }

    private static VBox buildStoragePane(Stage owner, java.util.function.Consumer<String> showToast) {
        // ==================== 1. 本地 SQLite 数据目录 ====================
        Label dataPathLabel = new Label();
        dataPathLabel.getStyleClass().add("ox-settings-path");
        dataPathLabel.setWrapText(true);

        Label dataMetaLabel = new Label();
        dataMetaLabel.getStyleClass().add("ox-settings-desc");

        Runnable refreshDataInfo = () -> {
            Path dir = AppPaths.getDataDir();
            boolean custom = AppSettingsStore.get().getCustomDataDir() != null
                    && !AppSettingsStore.get().getCustomDataDir().isBlank();
            String modeTag = AppPaths.isPortableMode() ? "便携模式" : (custom ? "自定义目录" : "系统标准目录");
            dataPathLabel.setText(dir.toAbsolutePath().toString());
            long dbSize = LocalDatabase.getInstance().getActiveDatabaseSizeBytes();
            dataMetaLabel.setText(modeTag + " · 当前账号本地库占用 " + AppPaths.formatBytes(dbSize));
        };
        refreshDataInfo.run();

        Button openDataBtn = smallBtn(Feather.FOLDER, "打开目录");
        openDataBtn.setOnAction(e -> AppPaths.openInFileManager(AppPaths.getDataDir()));

        Button changeDataBtn = smallBtn(Feather.EDIT_2, "更改目录");
        changeDataBtn.setOnAction(e -> {
            File chosen = pickDir(owner, "选择本地 SQLite 聊天数据目录", AppPaths.getDataDir());
            if (chosen == null) return;
            changeDataBtn.setDisable(true);
            showToast.accept("正在安全迁移本地数据库...");
            LocalDatabase.getInstance().migrateDataDir(chosen.toPath()).thenAccept(ok -> Platform.runLater(() -> {
                changeDataBtn.setDisable(false);
                refreshDataInfo.run();
                showToast.accept(ok ? "本地数据目录已迁移至新位置" : "迁移失败，请检查目标目录写入权限");
            }));
        });

        Button resetDataBtn = smallBtn(Feather.ROTATE_CCW, "恢复默认");
        resetDataBtn.setOnAction(e -> {
            if (AppSettingsStore.get().getCustomDataDir().isBlank()) {
                showToast.accept("当前已处于系统默认数据目录");
                return;
            }
            resetDataBtn.setDisable(true);
            LocalDatabase.getInstance().migrateDataDir(null).thenAccept(ok -> Platform.runLater(() -> {
                resetDataBtn.setDisable(false);
                refreshDataInfo.run();
                showToast.accept(ok ? "已恢复默认系统数据目录" : "恢复默认目录失败");
            }));
        });

        HBox dataActions = new HBox(8, openDataBtn, changeDataBtn, resetDataBtn);
        VBox dataBox = new VBox(8,
                titleWithSub("本地聊天记录库（SQLite）", "按账号分库持久化会话、历史消息与离线全文检索索引，与缓存目录隔离存放"),
                dataPathLabel,
                dataMetaLabel,
                dataActions
        );
        dataBox.getStyleClass().add("ox-settings-group");
        dataBox.setPadding(new Insets(14, 16, 14, 16));

        // ==================== 2. 媒体与视频磁盘缓存目录 ====================
        Label cachePathLabel = new Label();
        cachePathLabel.getStyleClass().add("ox-settings-path");
        cachePathLabel.setWrapText(true);

        Label cacheMetaLabel = new Label("正在统计缓存空间...");
        cacheMetaLabel.getStyleClass().add("ox-settings-desc");

        // 缓存空间用量可视化（大号已用量 + 上限 + 百分比 + 用量进度条）
        Label usedValueLabel = new Label("--");
        usedValueLabel.getStyleClass().add("ox-cache-usage-value");
        Label limitValueLabel = new Label();
        limitValueLabel.getStyleClass().add("ox-cache-usage-limit");
        Label usagePercentLabel = new Label();
        usagePercentLabel.getStyleClass().add("ox-cache-usage-percent");

        DoubleProperty usageRatio = new SimpleDoubleProperty(0);
        Region usageTrack = new Region();
        usageTrack.getStyleClass().add("ox-cache-usage-track");
        usageTrack.setMaxWidth(Double.MAX_VALUE);
        Region usageFill = new Region();
        usageFill.getStyleClass().add("ox-cache-usage-fill");
        usageFill.setMinWidth(0);
        StackPane usageBar = new StackPane(usageTrack, usageFill);
        usageBar.setMinHeight(8);
        usageBar.setPrefHeight(8);
        usageBar.setMaxHeight(8);
        StackPane.setAlignment(usageFill, Pos.CENTER_LEFT);
        usageFill.prefWidthProperty().bind(usageBar.widthProperty().multiply(usageRatio));
        usageFill.maxWidthProperty().bind(usageBar.widthProperty().multiply(usageRatio));

        final long[] usedBytesHolder = {0L};
        Runnable syncUsage = () -> {
            int limitMb = AppSettingsStore.get().getMaxCacheSizeMb();
            long limitBytes = (long) limitMb * 1024L * 1024L;
            double ratio = limitBytes > 0 ? Math.min(1.0, usedBytesHolder[0] / (double) limitBytes) : 0;
            usageRatio.set(ratio);
            usedValueLabel.setText(AppPaths.formatBytes(usedBytesHolder[0]));
            limitValueLabel.setText("/ " + formatLimit(limitMb));
            usagePercentLabel.setText(String.format("已使用 %.0f%%", ratio * 100));
            usageFill.getStyleClass().remove("is-warning");
            if (ratio >= 0.85) {
                usageFill.getStyleClass().add("is-warning");
            }
        };

        Runnable refreshCacheInfo = () -> {
            Path dir = AppPaths.getCacheDir();
            boolean custom = AppSettingsStore.get().getCustomCacheDir() != null
                    && !AppSettingsStore.get().getCustomCacheDir().isBlank();
            String modeTag = AppPaths.isPortableMode() ? "便携模式" : (custom ? "自定义目录" : "系统标准缓存目录");
            cachePathLabel.setText(dir.toAbsolutePath().toString());
            CompletableFuture.supplyAsync(MediaCache::calculateDiskCacheBytes)
                    .thenAccept(bytes -> Platform.runLater(() -> {
                        usedBytesHolder[0] = bytes;
                        cacheMetaLabel.setText(modeTag + " · 当前已占用 " + AppPaths.formatBytes(bytes));
                        syncUsage.run();
                    }));
        };
        refreshCacheInfo.run();

        Button openCacheBtn = smallBtn(Feather.FOLDER, "打开目录");
        openCacheBtn.setOnAction(e -> AppPaths.openInFileManager(AppPaths.getCacheDir()));

        Button changeCacheBtn = smallBtn(Feather.EDIT_2, "更改目录");
        changeCacheBtn.setOnAction(e -> {
            File chosen = pickDir(owner, "选择图片与视频缓存目录", AppPaths.getCacheDir());
            if (chosen == null) return;
            changeCacheBtn.setDisable(true);
            showToast.accept("正在迁移媒体缓存目录...");
            MediaCache.changeCacheDir(chosen.toPath(), true).thenAccept(ok -> Platform.runLater(() -> {
                changeCacheBtn.setDisable(false);
                refreshCacheInfo.run();
                showToast.accept(ok ? "媒体缓存目录已更新" : "更改失败，请检查目标目录写入权限");
            }));
        });

        Button clearCacheBtn = smallBtn(Feather.TRASH_2, "清理缓存");
        clearCacheBtn.getStyleClass().add("is-danger");
        clearCacheBtn.setOnAction(e -> {
            clearCacheBtn.setDisable(true);
            MediaCache.clearDiskCache().thenAccept(freed -> Platform.runLater(() -> {
                clearCacheBtn.setDisable(false);
                refreshCacheInfo.run();
                showToast.accept("已清理 " + AppPaths.formatBytes(freed) + " 磁盘缓存");
            }));
        });

        Button resetCacheBtn = smallBtn(Feather.ROTATE_CCW, "恢复默认");
        resetCacheBtn.setOnAction(e -> {
            if (AppSettingsStore.get().getCustomCacheDir().isBlank()) {
                showToast.accept("当前已处于系统默认缓存目录");
                return;
            }
            MediaCache.changeCacheDir(null, false).thenAccept(ok -> Platform.runLater(() -> {
                refreshCacheInfo.run();
                showToast.accept(ok ? "已恢复默认缓存目录" : "恢复默认目录失败");
            }));
        });

        FlowPane cacheActions = new FlowPane(8, 8, openCacheBtn, changeCacheBtn, clearCacheBtn, resetCacheBtn);

        VBox cacheBox = new VBox(8,
                titleWithSub("图片、头像与视频缓存", "缓存远端媒体文件，滚动与二次打开视频免重复下载"),
                cachePathLabel,
                cacheMetaLabel,
                cacheActions
        );
        cacheBox.getStyleClass().add("ox-settings-group");
        cacheBox.setPadding(new Insets(14, 16, 14, 16));

        // ==================== 缓存空间上限（独立卡片：用量可视化 + 等宽分段选择） ====================
        int[] limitOptions = {256, 512, 1024, 2048};
        Button[] limitBtns = new Button[limitOptions.length];
        HBox limitSeg = new HBox(4);
        limitSeg.getStyleClass().add("ox-seg-group");
        limitSeg.setMaxWidth(Double.MAX_VALUE);

        Runnable syncLimitBtns = () -> {
            int cur = AppSettingsStore.get().getMaxCacheSizeMb();
            for (int i = 0; i < limitOptions.length; i++) {
                limitBtns[i].getStyleClass().remove("is-active");
                if (limitOptions[i] == cur) {
                    limitBtns[i].getStyleClass().add("is-active");
                }
            }
        };
        for (int i = 0; i < limitOptions.length; i++) {
            int mb = limitOptions[i];
            Button b = segBtn(formatLimit(mb));
            b.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(b, Priority.ALWAYS);
            b.setOnAction(e -> {
                AppSettingsStore.update(cfg -> cfg.setMaxCacheSizeMb(mb));
                syncLimitBtns.run();
                syncUsage.run();
                MediaCache.pruneDiskCacheAsync();
                showToast.accept("磁盘缓存上限已设为 " + formatLimit(mb));
            });
            limitBtns[i] = b;
            limitSeg.getChildren().add(b);
        }
        syncLimitBtns.run();
        syncUsage.run();

        Label limitTitle = new Label("缓存空间上限");
        limitTitle.getStyleClass().add("ox-settings-item-title");
        Region limitHeadSpacer = new Region();
        HBox.setHgrow(limitHeadSpacer, Priority.ALWAYS);
        HBox limitHead = new HBox(8, limitTitle, limitHeadSpacer, usagePercentLabel);
        limitHead.setAlignment(Pos.CENTER_LEFT);

        HBox usageValueRow = new HBox(6, usedValueLabel, limitValueLabel);
        usageValueRow.setAlignment(Pos.BASELINE_LEFT);

        Label limitDesc = new Label("超出上限后，后台将按最近最少使用自动清理最旧的图片与视频缓存");
        limitDesc.getStyleClass().add("ox-settings-desc");
        limitDesc.setWrapText(true);

        VBox limitBox = new VBox(10, limitHead, usageValueRow, usageBar, limitSeg, limitDesc);
        limitBox.getStyleClass().add("ox-settings-group");
        limitBox.setPadding(new Insets(14, 16, 14, 16));

        // ==================== 3. 配置文件路径 ====================
        Label cfgPath = new Label(AppPaths.getSettingsFile().toAbsolutePath().toString());
        cfgPath.getStyleClass().add("ox-settings-path");
        cfgPath.setWrapText(true);
        Button openCfgBtn = smallBtn(Feather.EXTERNAL_LINK, "打开配置目录");
        openCfgBtn.setOnAction(e -> AppPaths.openInFileManager(AppPaths.getConfigDir()));
        HBox cfgRow = new HBox(10, cfgPath, openCfgBtn);
        cfgRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(cfgPath, Priority.ALWAYS);

        VBox cfgBox = new VBox(6,
                titleWithSub("偏好配置文件", "轻量 JSON 引导文件（与聊天库解耦，启动即读）"),
                cfgRow
        );
        cfgBox.getStyleClass().add("ox-settings-group");
        cfgBox.setPadding(new Insets(14, 16, 14, 16));

        VBox pane = new VBox(16,
                sectionKicker("本地数据与缓存管理"),
                dataBox,
                cacheBox,
                limitBox,
                cfgBox
        );
        pane.setPadding(new Insets(20, 24, 28, 24));
        return pane;
    }

    private static File pickDir(Stage owner, String title, Path initial) {
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle(title);
        if (initial != null && initial.toFile().isDirectory()) {
            chooser.setInitialDirectory(initial.toFile());
        }
        return chooser.showDialog(owner);
    }

    private static Button createNavItem(Feather icon, String text) {
        FontIcon fi = new FontIcon(icon);
        fi.setIconSize(15);
        Button btn = new Button(text, fi);
        btn.getStyleClass().add("ox-settings-nav-btn");
        btn.setAlignment(Pos.CENTER_LEFT);
        btn.setGraphicTextGap(10);
        btn.setMaxWidth(Double.MAX_VALUE);
        return btn;
    }

    private static Label sectionKicker(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("ox-detail-section-kicker");
        return l;
    }

    private static VBox titleWithSub(String title, String desc) {
        Label t = new Label(title);
        t.getStyleClass().add("ox-settings-item-title");
        Label d = new Label(desc);
        d.getStyleClass().add("ox-settings-desc");
        d.setWrapText(true);
        return new VBox(2, t, d);
    }

    private static String formatLimit(int mb) {
        return mb >= 1024 ? (mb / 1024) + " GB" : mb + " MB";
    }

    private static HBox settingRow(String title, String desc, Region control, boolean withDivider) {
        VBox left = titleWithSub(title, desc);
        left.setMinWidth(0);
        HBox.setHgrow(left, Priority.ALWAYS);
        // 右侧控件始终按首选宽度完整展示，空间不足时由左侧描述文字自动换行
        control.setMinWidth(Region.USE_PREF_SIZE);
        HBox.setHgrow(control, Priority.NEVER);
        HBox row = new HBox(16, left, control);
        row.getStyleClass().add("ox-settings-row");
        if (withDivider) {
            row.getStyleClass().add("has-divider");
        }
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    private static Button segBtn(String text) {
        Button b = new Button(text);
        b.getStyleClass().add("ox-seg-btn");
        return b;
    }

    private static Button smallBtn(Feather iconCode, String text) {
        FontIcon fi = new FontIcon(iconCode);
        fi.setIconSize(13);
        Button b = new Button(text, fi);
        b.getStyleClass().add("ox-settings-action-btn");
        b.setGraphicTextGap(6);
        return b;
    }
}
