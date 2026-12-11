package org.imtp.desktop.store;

import javafx.beans.property.DoubleProperty;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleDoubleProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.scene.image.Image;
import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.enums.MessageType;
import org.imtp.common.packet.MessageMetadata;
import org.imtp.desktop.enums.MessageStatus;

/**
 * 聊天消息 UI 模型（纯轻量化对象，不直接创建 Image，避免内存爆炸）
 */
@Getter
@Setter
public class MessageItemModel {

    private Long id;
    private Long ackId;
    private long seq;
    private Long sessionId;
    private Long senderId;
    private Long receiverId;
    private String name;
    private String avatar;
    private boolean self;
    private MessageType type;
    private DeliveryMethod deliveryMethod;
    private String content;
    private MessageMetadata metadata;
    private long timestamp;
    private Image localThumbnail; // 仅用于本地刚发送未上传完成的视频临时预览

    private final ObjectProperty<MessageStatus> status = new SimpleObjectProperty<>(MessageStatus.DELIVERED);
    private final DoubleProperty uploadProgress = new SimpleDoubleProperty(1.0);

    public MessageStatus getStatus() {
        return status.get();
    }

    public void setStatus(MessageStatus s) {
        status.set(s);
    }

    public ObjectProperty<MessageStatus> statusProperty() {
        return status;
    }

    public double getUploadProgress() {
        return uploadProgress.get();
    }

    public void setUploadProgress(double p) {
        uploadProgress.set(p);
    }

    public DoubleProperty uploadProgressProperty() {
        return uploadProgress;
    }
}
