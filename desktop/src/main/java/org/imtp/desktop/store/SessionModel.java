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

    private long localSeq = 0L;
    private boolean messageInit = false;
    private boolean hasMore = true;
    private boolean loadingMore = false;
    private Long prevMsgId = null;

    // 记忆每个会话的滚动位置，切换会话再切回时不重置到底部
    private boolean hasSavedScroll = false;
    private double savedScrollValue = 1.0;
    private boolean savedAtBottom = true;

    private final ObservableList<MessageItemModel> messages = FXCollections.observableArrayList();

    public void advanceLocalSeq(long seq) {
        if (seq > this.localSeq) {
            this.localSeq = seq;
        }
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
