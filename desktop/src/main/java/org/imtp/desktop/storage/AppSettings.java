package org.imtp.desktop.storage;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

/**
 * Oxygen 桌面端用户偏好配置模型（序列化为 settings.json，与 SQLite 业务库解耦）
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class AppSettings {

    /**
     * 深空暗黑主题开关（false = Oxygen 浅色，true = 深空暗黑）
     */
    private boolean darkMode = false;

    /**
     * 登录页是否记住账号
     */
    private boolean rememberUsername = true;

    /**
     * 上次成功登录的账号名（不存明文密码）
     */
    private String lastUsername = "";

    /**
     * 点击主窗口右上角关闭按钮时最小化至系统托盘（false 则直接退出程序）
     */
    private boolean closeToTray = true;

    /**
     * 窗口隐藏/最小化期间收到新消息时，系统托盘图标闪烁提醒
     */
    private boolean trayFlashOnMessage = true;

    /**
     * 发送消息快捷键模式：false = Enter 发送 / Shift+Enter 换行；true = Ctrl+Enter 发送 / Enter 换行
     */
    private boolean sendWithCtrlEnter = false;

    /**
     * 用户自定义 SQLite 聊天数据目录（留空则走操作系统标准目录）
     */
    private String customDataDir = "";

    /**
     * 用户自定义图片/视频磁盘缓存目录（留空则走操作系统标准缓存目录）
     */
    private String customCacheDir = "";

    /**
     * 图片与视频磁盘缓存最大容量（MB），超出后自动按最近最少使用淘汰旧缓存
     */
    private int maxCacheSizeMb = 1024;

    /**
     * 记忆主窗口尺寸
     */
    private double windowWidth = 1160;
    private double windowHeight = 740;
}
