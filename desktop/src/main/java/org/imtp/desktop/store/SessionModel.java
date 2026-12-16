package org.imtp.desktop.store;

import javafx.beans.property.*;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.enums.MessageType;
import org.imtp.common.packet.MessageMetadata;

/**
 * 会话模型（持有本会话的 Observable 消息列表，由单一 ChatWorkspace 切换复用）
 */
@Getter
@Setter
public class SessionModel {

    private Long id;
    private Long userId;
    private Long receiverUserId;
    private String conversationId;
    private DeliveryMethod deliveryMethod;

    private final StringProperty name = new SimpleStringProperty("");
    private final StringProperty avatar = new SimpleStringProperty("");
    private final StringProperty lastPreview = new SimpleStringProperty("暂无消息");
    private final LongProperty lastMsgTime = new SimpleLongProperty(0L);
    private final IntegerProperty unreadCount = new SimpleIntegerProperty(0);

    private MessageType lastMsgType;
    private String lastMsgContent;
    private String lastUserName;
    private MessageMetadata lastMessageMetadata;

    /** 连续已同步水位（syncedSeq）：保证 1..localSeq 连续无遗漏，跳号消息不得直接推进该值 */
    private long localSeq = 0L;
    /** 已知最大水位（maxKnownSeq）：会话列表摘要、实时推送或发送 ACK 见到的最高 seq */
    private long serverMaxSeq = 0L;
    /** 用户已读水位（readSeq）：独立于同步水位与最大水位维护 */
    private long readSeq = 0L;
    private long oldestSeq = 0L;
    private long localLastMsgTime = 0L;
    private long serverLastMsgTime = 0L;
    private int localMsgCount = 0;
    private boolean historyExhausted = false;
    private boolean messageInit = false;
    private boolean hasMore = true;
    private boolean loadingMore = false;
    private boolean detachedHistory = false;
    private boolean hasNewer = false;
    private boolean loadingNewer = false;
    private volatile boolean syncingDelta = false;
    private volatile boolean gapSyncPending = false;
    private Long prevMsgId = null;

    // 记忆每个会话的滚动位置，切换会话再切回时不重置到底部
    private boolean hasSavedScroll = false;
    private double savedScrollValue = 1.0;
    private boolean savedAtBottom = true;

    private final ObservableList<MessageItemModel> messages = FXCollections.observableArrayList();

    /**
     * 权威增量同步（syncMessages / 首屏拉取）确认 1..seq 连续齐备后推进连续同步水位
     */
    public void advanceLocalSeq(long seq) {
        if (seq > this.localSeq) {
            this.localSeq = seq;
        }
        advanceServerMaxSeq(seq);
    }

    /**
     * 实时单条消息或发送 ACK 到达时尝试连续推进同步水位：
     * - 始终更新 maxKnownSeq (serverMaxSeq)
     * - 仅严格连续（seq == localSeq + 1）时推进 localSeq：
     *   新会话首条消息 seq=1 天然满足 1 == 0 + 1；
     *   老会话在新设备上（localSeq=0）若先收到实时消息 seq=501，保持 localSeq=0 不动并返回 false，避免跳过首屏历史同步！
     */
    public boolean advanceLocalSeqContinuous(long seq) {
        if (seq <= 0) {
            return true;
        }
        advanceServerMaxSeq(seq);
        if (seq <= this.localSeq) {
            return true;
        }
        if (seq == this.localSeq + 1L) {
            this.localSeq = seq;
            return true;
        }
        return false;
    }

    /**
     * 当迟到的空洞消息（如先到 102、后到 101）入列后，沿着内存消息链自动把连续同步水位向前推进到连续上限
     */
    public void reconcileContiguousLocalSeq() {
        if (this.localSeq <= 0L || messages.isEmpty()) {
            return;
        }
        boolean progressed = true;
        while (progressed) {
            progressed = false;
            long expectedNext = this.localSeq + 1L;
            for (MessageItemModel m : messages) {
                if (m != null && m.getSeq() == expectedNext) {
                    this.localSeq = expectedNext;
                    progressed = true;
                    break;
                }
            }
        }
    }

    public boolean hasSeqGap() {
        return this.serverMaxSeq > this.localSeq;
    }

    public void advanceServerMaxSeq(long seq) {
        if (seq > this.serverMaxSeq) {
            this.serverMaxSeq = seq;
        }
    }

    public void advanceReadSeq(long seq) {
        if (seq > this.readSeq) {
            this.readSeq = seq;
        }
    }

    public void advanceLocalLastMsgTime(long ts) {
        if (ts > this.localLastMsgTime) {
            this.localLastMsgTime = ts;
        }
    }

    public void advanceServerLastMsgTime(long ts) {
        if (ts > this.serverLastMsgTime) {
            this.serverLastMsgTime = ts;
        }
    }

    /**
     * 判断当前会话是否存在需要从服务端拉齐的离线消息（双重水位兜底）：
     * 1. serverMaxSeq > localSeq（常规严格递增 seq 判定）
     * 2. serverLastMsgTime > localLastMsgTime（兜底兼容 seq=0 历史数据或时间线差异）
     * 3. 本地消息数为 0 但服务端存在消息记录
     */
    public boolean needsOfflineSync() {
        if (serverMaxSeq > localSeq) {
            return true;
        }
        if (serverLastMsgTime > 0 && serverLastMsgTime > localLastMsgTime) {
            return true;
        }
        return localMsgCount == 0 && (serverMaxSeq > 0 || serverLastMsgTime > 0);
    }

    public String getName() {
        return name.get();
    }

    public void setName(String n) {
        name.set(n != null ? n : "");
    }

    public StringProperty nameProperty() {
        return name;
    }

    public String getAvatar() {
        return avatar.get();
    }

    public void setAvatar(String a) {
        avatar.set(a != null ? a : "");
    }

    public StringProperty avatarProperty() {
        return avatar;
    }

    public String getLastPreview() {
        return lastPreview.get();
    }

    public void setLastPreview(String p) {
        lastPreview.set(p != null && !p.isBlank() ? p : "暂无消息");
    }

    public StringProperty lastPreviewProperty() {
        return lastPreview;
    }

    public long getLastMsgTime() {
        return lastMsgTime.get();
    }

    public void setLastMsgTime(long t) {
        lastMsgTime.set(t);
    }

    public LongProperty lastMsgTimeProperty() {
        return lastMsgTime;
    }

    public int getUnreadCount() {
        return unreadCount.get();
    }

    public void setUnreadCount(int count) {
        unreadCount.set(Math.max(0, count));
    }

    public IntegerProperty unreadCountProperty() {
        return unreadCount;
    }

    public void refreshPreview() {
        String text;
        if (lastMsgType == null) {
            text = lastMsgContent != null ? lastMsgContent : "";
        } else {
            text = switch (lastMsgType) {
                case TEXT -> lastMsgContent != null ? lastMsgContent : "";
                case IMAGE -> "[图片]";
                case VOICE -> "[语音]";
                case VIDEO -> "[视频]";
                case FILE -> "[文件]";
                case VOICE_CALL -> "[语音通话]";
                case VIDEO_CALL -> "[视频通话]";
                default -> lastMsgContent != null ? lastMsgContent : "";
            };
        }
        if (!text.isEmpty() && deliveryMethod == DeliveryMethod.GROUP
                && lastUserName != null && !lastUserName.isBlank()) {
            setLastPreview(lastUserName + ": " + text);
        } else {
            setLastPreview(text.isEmpty() ? "暂无消息" : text);
        }
    }
}
