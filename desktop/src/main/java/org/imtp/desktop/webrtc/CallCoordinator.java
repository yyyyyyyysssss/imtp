package org.imtp.desktop.webrtc;

import javafx.application.Platform;
import javafx.scene.control.Alert;
import javafx.stage.Stage;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.SignalingType;
import org.imtp.common.packet.SignalingPacket;
import org.imtp.desktop.store.ChatStore;
import org.imtp.desktop.store.SessionModel;
import org.imtp.desktop.ui.views.CallWindow;

import java.util.Objects;

/**
 * 全局通话协调器：严格按会话隔离 WebRTC 信令，避免多会话并发串扰与重复拉起通话窗。
 */
@Slf4j
public class CallCoordinator {

    private final Stage ownerStage;
    private CallWindow activeWindow;

    public CallCoordinator(Stage ownerStage) {
        this.ownerStage = ownerStage;
    }

    public void startOutgoingCall(SessionModel session, boolean isVideo) {
        if (session == null) {
            return;
        }
        Platform.runLater(() -> {
            if (activeWindow != null) {
                Alert alert = new Alert(Alert.AlertType.INFORMATION, "当前正在通话中，请先结束当前通话");
                alert.initOwner(ownerStage);
                alert.setHeaderText(null);
                alert.show();
                return;
            }
            activeWindow = new CallWindow(ownerStage, session, isVideo, true, () -> activeWindow = null);
            activeWindow.show();
        });
    }

    public void handleSignaling(SessionModel session, SignalingPacket packet) {
        if (session == null || packet == null || packet.getSignalingType() == null) {
            return;
        }
        SignalingType type = packet.getSignalingType();
        if (type == SignalingType.PRE_OFFER) {
            if (activeWindow != null) {
                if (!Objects.equals(activeWindow.getSession().getId(), session.getId())) {
                    ChatStore.getInstance().sendSignaling(session, SignalingType.BUSY, null);
                }
                return;
            }
            boolean isVideo = "VIDEO".equalsIgnoreCase(packet.getContent());
            activeWindow = new CallWindow(ownerStage, session, isVideo, false, () -> activeWindow = null);
            activeWindow.show();
            return;
        }

        // 仅允许匹配当前活动通话会话的信令进入，彻底杜绝跨会话误挂断
        if (activeWindow == null || !Objects.equals(activeWindow.getSession().getId(), session.getId())) {
            log.debug("Ignored signaling {} for non-active session {}", type, session.getId());
            return;
        }

        switch (type) {
            case OFFER -> activeWindow.onReceiveOffer(packet.getContent());
            case ANSWER -> activeWindow.onReceiveAnswer(packet.getContent());
            case CANDIDATE -> activeWindow.onReceiveCandidate(packet.getContent());
            case BUSY -> activeWindow.onReceiveBusy();
            case CLOSE -> activeWindow.onReceiveClose();
            default -> {
            }
        }
    }

    public void shutdown() {
        if (activeWindow != null) {
            activeWindow.hangUp(false);
            activeWindow = null;
        }
    }
}
