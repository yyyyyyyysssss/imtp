package org.imtp.desktop.entity;

import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.property.SimpleStringProperty;
import javafx.beans.property.StringProperty;
import javafx.scene.effect.DropShadow;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import lombok.Getter;
import lombok.Setter;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.enums.MessageType;
import org.imtp.common.packet.MessageMetadata;

import java.util.Objects;

@Getter
@Setter
public class SessionEntity {

    private Long id;

    private String name;

    private String avatar;

    private Long receiverUserId;

    private String conversationId;

    private Long localSeq = 0L;

    private MessageType lastMsgType;

    private DeliveryMethod deliveryMethod;

    private String lastMsg;

    private Long timestamp;

    private Long lastSendMsgUserId;

    private String lastUserAvatar;

    private String lastUserName;

    private StringProperty count;

    private MessageMetadata lastMessageMetadata;

    private ObjectProperty<Image> avatarImage;

    public SessionEntity(){
        this.avatarImage = new SimpleObjectProperty<>();
    }

    public StringProperty countProperty(){
        if (count == null){
            count = new SimpleStringProperty(this,"count");
        }
        return count;
    }

    public String getCount() {
        return countProperty().get();
    }

    public void setCount(String count) {
        this.countProperty().set(count);
    }


    public void setAvatar(String avatar) {
        if (!avatar.equals(this.avatar)) {
            this.avatar = avatar;
            setAvatarImage(avatar);  // 更新头像
        }
    }

    public ObjectProperty<Image> avatarImageProperty() {

        return avatarImage;
    }

    public void setAvatarImage(String url) {
        if (avatarImage.get() == null || !url.equals(avatarImage.get().getUrl())) {
            this.avatarImage.set(new Image(url, true));
        }
    }

    public void advanceLocalSeq(Long seq) {
        if (seq != null && seq > 0 && (this.localSeq == null || seq > this.localSeq)) {
            this.localSeq = seq;
        }
    }

    @Override
    public String toString() {
        return "SessionEntity{" +
                "id=" + id +
                ", name='" + name + '\'' +
                ", avatar='" + avatar + '\'' +
                ", receiverUserId=" + receiverUserId +
                ", lastMsgType=" + lastMsgType +
                ", deliveryMethod=" + deliveryMethod +
                ", lastMsg='" + lastMsg + '\'' +
                ", timestamp=" + timestamp +
                ", lastSendMsgUserId=" + lastSendMsgUserId +
                ", lastUserAvatar='" + lastUserAvatar + '\'' +
                ", lastUserName='" + lastUserName + '\'' +
                '}';
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) return true;
        if (object == null || getClass() != object.getClass()) return false;
        SessionEntity that = (SessionEntity) object;
        return Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }
}
