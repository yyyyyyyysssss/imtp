package org.imtp.desktop.webrtc;

import com.fasterxml.jackson.core.type.TypeReference;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaDevices;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import dev.onvoid.webrtc.media.audio.AudioDeviceModule;
import dev.onvoid.webrtc.media.audio.AudioOptions;
import dev.onvoid.webrtc.media.audio.AudioTrack;
import dev.onvoid.webrtc.media.audio.AudioTrackSource;
import dev.onvoid.webrtc.media.video.*;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.SignalingType;
import org.imtp.common.utils.JsonUtil;
import org.imtp.desktop.Config;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 桌面端原生 WebRTC 引擎（基于 webrtc-java / libwebrtc）：
 * - 使用 Config 中配置的 STUN (ys0921.top:25349) + TURN (ys0921.top:23478)
 * - 与 web-ui 100% 互通（相同 SDP/ICE JSON 格式与 call_control DataChannel）
 * - 支持真实麦克风静音、扬声器静音、摄像头开关、弱网重连监控与安全销毁
 */
@Slf4j
public class DesktopWebRTCManager {

    private static final long DISCONNECT_GRACE_MS = 8000L;

    private final boolean videoCall;
    private final BiConsumer<SignalingType, String> signalingSender;

    private final AtomicBoolean destroyed = new AtomicBoolean(false);
    private final AtomicBoolean remoteDescSet = new AtomicBoolean(false);
    private final List<String> cachedCandidates = Collections.synchronizedList(new ArrayList<>());
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "webrtc-watchdog");
        t.setDaemon(true);
        return t;
    });

    private AudioDeviceModule audioDeviceModule;
    private PeerConnectionFactory factory;
    private RTCPeerConnection peerConnection;
    private AudioTrackSource audioSource;
    private AudioTrack localAudioTrack;
    private VideoDeviceSource videoSource;
    private VideoTrack localVideoTrack;
    private VideoTrack remoteVideoTrack;
    private RTCDataChannel controlChannel;

    private VideoTrackSink localVideoSink;
    private VideoTrackSink remoteVideoSink;

    private volatile boolean voiceEnabled = true;
    private volatile boolean videoEnabled;
    private volatile boolean speakerMuted = false;
    private volatile ScheduledFuture<?> disconnectTask;

    // 外部回调
    private volatile Runnable onConnected;
    private volatile Consumer<Boolean> onReconnecting;
    private volatile Consumer<String> onDisconnected;
    private volatile BiConsumer<Boolean, Boolean> onPeerControlState; // (peerAudioEnabled, peerVideoEnabled)

    public DesktopWebRTCManager(boolean videoCall, BiConsumer<SignalingType, String> signalingSender) {
        this.videoCall = videoCall;
        this.videoEnabled = videoCall;
        this.signalingSender = signalingSender;
    }

    public void setVideoSinks(VideoTrackSink localSink, VideoTrackSink remoteSink) {
        this.localVideoSink = localSink;
        this.remoteVideoSink = remoteSink;
    }

    public void setOnConnected(Runnable onConnected) {
        this.onConnected = onConnected;
    }

    public void setOnReconnecting(Consumer<Boolean> onReconnecting) {
        this.onReconnecting = onReconnecting;
    }

    public void setOnDisconnected(Consumer<String> onDisconnected) {
        this.onDisconnected = onDisconnected;
    }

    public void setOnPeerControlState(BiConsumer<Boolean, Boolean> onPeerControlState) {
        this.onPeerControlState = onPeerControlState;
    }

    public void sendPreOffer() {
        if (!destroyed.get()) {
            signalingSender.accept(SignalingType.PRE_OFFER, videoCall ? "VIDEO" : "VOICE");
        }
    }

    private synchronized void initIfNeeded() {
        if (peerConnection != null || destroyed.get()) {
            return;
        }
        audioDeviceModule = new AudioDeviceModule();
        factory = new PeerConnectionFactory(audioDeviceModule);

        RTCConfiguration config = new RTCConfiguration();
        Config appCfg = Config.getInstance();
        if (appCfg.getWebrtcStun() != null && !appCfg.getWebrtcStun().isBlank()) {
            RTCIceServer stun = new RTCIceServer();
            stun.urls.add(appCfg.getWebrtcStun());
            config.iceServers.add(stun);
        }
        if (appCfg.getWebrtcTurnUrl() != null && !appCfg.getWebrtcTurnUrl().isBlank()) {
            RTCIceServer turn = new RTCIceServer();
            turn.urls.add(appCfg.getWebrtcTurnUrl());
            turn.username = appCfg.getWebrtcTurnUsername();
            turn.password = appCfg.getWebrtcTurnCredential();
            config.iceServers.add(turn);
        }

        peerConnection = factory.createPeerConnection(config, new PeerConnectionObserver() {
            @Override
            public void onIceCandidate(RTCIceCandidate candidate) {
                if (destroyed.get() || candidate == null) {
                    return;
                }
                Map<String, Object> json = new LinkedHashMap<>();
                json.put("candidate", candidate.sdp);
                json.put("sdpMid", candidate.sdpMid);
                json.put("sdpMLineIndex", candidate.sdpMLineIndex);
                signalingSender.accept(SignalingType.CANDIDATE, JsonUtil.toJSONString(json));
            }

            @Override
            public void onTrack(RTCRtpTransceiver transceiver) {
                if (destroyed.get() || transceiver == null || transceiver.getReceiver() == null) {
                    return;
                }
                MediaStreamTrack track = transceiver.getReceiver().getTrack();
                if (track instanceof VideoTrack vt) {
                    remoteVideoTrack = vt;
                    if (remoteVideoSink != null) {
                        vt.addSink(remoteVideoSink);
                    }
                }
                if (onConnected != null) {
                    onConnected.run();
                }
            }

            @Override
            public void onDataChannel(RTCDataChannel dataChannel) {
                if (!destroyed.get() && dataChannel != null && "call_control".equals(dataChannel.getLabel())) {
                    bindControlChannel(dataChannel);
                }
            }

            @Override
            public void onIceConnectionChange(RTCIceConnectionState state) {
                handleIceState(state);
            }

            @Override
            public void onConnectionChange(RTCPeerConnectionState state) {
                if (destroyed.get()) return;
                if (state == RTCPeerConnectionState.CONNECTED) {
                    cancelDisconnectWatchdog();
                    if (onReconnecting != null) onReconnecting.accept(false);
                    if (onConnected != null) onConnected.run();
                } else if (state == RTCPeerConnectionState.FAILED) {
                    cancelDisconnectWatchdog();
                    if (onDisconnected != null) onDisconnected.accept("failed");
                }
            }
        });

        // 添加本地音频轨（开启回声消除 / 降噪 / 自动增益）
        AudioOptions audioOptions = new AudioOptions();
        audioOptions.echoCancellation = true;
        audioOptions.noiseSuppression = true;
        audioOptions.autoGainControl = true;
        audioSource = factory.createAudioSource(audioOptions);
        localAudioTrack = factory.createAudioTrack("audio_local", audioSource);
        localAudioTrack.setEnabled(voiceEnabled);
        peerConnection.addTrack(localAudioTrack, List.of("imtp_stream"));

        // 如果是视频通话，打开本地摄像头
        if (videoCall) {
            List<VideoDevice> cameras = MediaDevices.getVideoCaptureDevices();
            if (cameras != null && !cameras.isEmpty()) {
                VideoDevice cam = cameras.get(0);
                videoSource = new VideoDeviceSource();
                videoSource.setVideoCaptureDevice(cam);
                videoSource.setVideoCaptureCapability(pickBestCapability(cam));
                videoSource.start();
                localVideoTrack = factory.createVideoTrack("video_local", videoSource);
                localVideoTrack.setEnabled(videoEnabled);
                if (localVideoSink != null) {
                    localVideoTrack.addSink(localVideoSink);
                }
                peerConnection.addTrack(localVideoTrack, List.of("imtp_stream"));
            } else {
                log.warn("No camera device detected, continuing video call in receive-only video mode");
                videoEnabled = false;
            }
        }

        if (speakerMuted) {
            try {
                audioDeviceModule.setSpeakerMute(true);
            } catch (Exception ignored) {
            }
        }
    }

    private VideoCaptureCapability pickBestCapability(VideoDevice device) {
        try {
            List<VideoCaptureCapability> caps = MediaDevices.getVideoCaptureCapabilities(device);
            if (caps != null && !caps.isEmpty()) {
                return caps.stream()
                        .min(Comparator.comparingInt(c -> Math.abs(c.width - 1280) + Math.abs(c.height - 720)))
                        .orElse(caps.get(0));
            }
        } catch (Exception ignored) {
        }
        return new VideoCaptureCapability(640, 480, 30);
    }

    private void handleIceState(RTCIceConnectionState state) {
        if (destroyed.get()) return;
        if (state == RTCIceConnectionState.CONNECTED || state == RTCIceConnectionState.COMPLETED) {
            cancelDisconnectWatchdog();
            if (onReconnecting != null) onReconnecting.accept(false);
            if (onConnected != null) onConnected.run();
        } else if (state == RTCIceConnectionState.DISCONNECTED) {
            if (onReconnecting != null) onReconnecting.accept(true);
            cancelDisconnectWatchdog();
            disconnectTask = watchdog.schedule(() -> {
                if (!destroyed.get() && peerConnection != null) {
                    RTCIceConnectionState cur = peerConnection.getIceConnectionState();
                    if (cur == RTCIceConnectionState.DISCONNECTED || cur == RTCIceConnectionState.FAILED) {
                        if (onDisconnected != null) onDisconnected.accept("disconnected");
                    }
                }
            }, DISCONNECT_GRACE_MS, TimeUnit.MILLISECONDS);
        } else if (state == RTCIceConnectionState.FAILED) {
            cancelDisconnectWatchdog();
            if (onDisconnected != null) onDisconnected.accept("failed");
        }
    }

    private void cancelDisconnectWatchdog() {
        ScheduledFuture<?> task = this.disconnectTask;
        if (task != null) {
            task.cancel(false);
            this.disconnectTask = null;
        }
    }

    public CompletableFuture<Void> sendOffer() {
        CompletableFuture<Void> future = new CompletableFuture<>();
        Thread.ofVirtual().name("webrtc-offer").start(() -> {
            try {
                initIfNeeded();
                if (destroyed.get() || peerConnection == null) {
                    future.complete(null);
                    return;
                }
                if (controlChannel == null) {
                    RTCDataChannel ch = peerConnection.createDataChannel("call_control", new RTCDataChannelInit());
                    bindControlChannel(ch);
                }
                peerConnection.createOffer(new RTCOfferOptions(), new CreateSessionDescriptionObserver() {
                    @Override
                    public void onSuccess(RTCSessionDescription desc) {
                        if (destroyed.get() || peerConnection == null) {
                            future.complete(null);
                            return;
                        }
                        peerConnection.setLocalDescription(desc, new SetSessionDescriptionObserver() {
                            @Override
                            public void onSuccess() {
                                signalingSender.accept(SignalingType.OFFER, desc.sdp);
                                future.complete(null);
                            }

                            @Override
                            public void onFailure(String error) {
                                future.completeExceptionally(new RuntimeException("setLocalDescription failed: " + error));
                            }
                        });
                    }

                    @Override
                    public void onFailure(String error) {
                        future.completeExceptionally(new RuntimeException("createOffer failed: " + error));
                    }
                });
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        return future;
    }

    public CompletableFuture<Void> receiveOffer(String offerSdp) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        Thread.ofVirtual().name("webrtc-answer").start(() -> {
            try {
                initIfNeeded();
                if (destroyed.get() || peerConnection == null) {
                    future.complete(null);
                    return;
                }
                RTCSessionDescription remote = new RTCSessionDescription(RTCSdpType.OFFER, offerSdp);
                peerConnection.setRemoteDescription(remote, new SetSessionDescriptionObserver() {
                    @Override
                    public void onSuccess() {
                        remoteDescSet.set(true);
                        drainCachedCandidates();
                        if (destroyed.get() || peerConnection == null) {
                            future.complete(null);
                            return;
                        }
                        peerConnection.createAnswer(new RTCAnswerOptions(), new CreateSessionDescriptionObserver() {
                            @Override
                            public void onSuccess(RTCSessionDescription answer) {
                                if (destroyed.get() || peerConnection == null) {
                                    future.complete(null);
                                    return;
                                }
                                peerConnection.setLocalDescription(answer, new SetSessionDescriptionObserver() {
                                    @Override
                                    public void onSuccess() {
                                        signalingSender.accept(SignalingType.ANSWER, answer.sdp);
                                        future.complete(null);
                                    }

                                    @Override
                                    public void onFailure(String error) {
                                        future.completeExceptionally(new RuntimeException("setLocalDescription failed: " + error));
                                    }
                                });
                            }

                            @Override
                            public void onFailure(String error) {
                                future.completeExceptionally(new RuntimeException("createAnswer failed: " + error));
                            }
                        });
                    }

                    @Override
                    public void onFailure(String error) {
                        future.completeExceptionally(new RuntimeException("setRemoteDescription(offer) failed: " + error));
                    }
                });
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        return future;
    }

    public void receiveAnswer(String answerSdp) {
        if (destroyed.get() || peerConnection == null || answerSdp == null) {
            return;
        }
        RTCSessionDescription remote = new RTCSessionDescription(RTCSdpType.ANSWER, answerSdp);
        peerConnection.setRemoteDescription(remote, new SetSessionDescriptionObserver() {
            @Override
            public void onSuccess() {
                remoteDescSet.set(true);
                drainCachedCandidates();
            }

            @Override
            public void onFailure(String error) {
                log.error("setRemoteDescription(answer) failed: {}", error);
            }
        });
    }

    public void receiveCandidate(String candidateJson) {
        if (destroyed.get() || candidateJson == null || candidateJson.isBlank()) {
            return;
        }
        if (!remoteDescSet.get() || peerConnection == null) {
            cachedCandidates.add(candidateJson);
            return;
        }
        addCandidateNow(candidateJson);
    }

    private void drainCachedCandidates() {
        List<String> copy;
        synchronized (cachedCandidates) {
            copy = new ArrayList<>(cachedCandidates);
            cachedCandidates.clear();
        }
        for (String c : copy) {
            addCandidateNow(c);
        }
    }

    private void addCandidateNow(String json) {
        if (destroyed.get() || peerConnection == null) {
            return;
        }
        try {
            Map<String, Object> map = JsonUtil.parseObject(json, new TypeReference<>() {});
            if (map == null) return;
            String sdp = map.get("candidate") != null ? String.valueOf(map.get("candidate")) : "";
            String sdpMid = map.get("sdpMid") != null ? String.valueOf(map.get("sdpMid")) : "";
            int idx = map.get("sdpMLineIndex") instanceof Number n ? n.intValue() : 0;
            peerConnection.addIceCandidate(new RTCIceCandidate(sdpMid, idx, sdp));
        } catch (Exception e) {
            log.debug("Ignore malformed ICE candidate: {}", e.getMessage());
        }
    }

    private void bindControlChannel(RTCDataChannel ch) {
        this.controlChannel = ch;
        ch.registerObserver(new RTCDataChannelObserver() {
            @Override
            public void onBufferedAmountChange(long previousAmount) {
            }

            @Override
            public void onStateChange() {
                if (ch.getState() == RTCDataChannelState.OPEN) {
                    sendControlJson(Map.of(
                            "type", "state_sync",
                            "audioEnabled", voiceEnabled,
                            "videoEnabled", videoEnabled
                    ));
                }
            }

            @Override
            public void onMessage(RTCDataChannelBuffer buffer) {
                if (destroyed.get() || buffer == null || buffer.data == null) return;
                try {
                    byte[] bytes = new byte[buffer.data.remaining()];
                    buffer.data.get(bytes);
                    String text = new String(bytes, StandardCharsets.UTF_8);
                    Map<String, Object> payload = JsonUtil.parseObject(text, new TypeReference<>() {});
                    if (payload == null || onPeerControlState == null) return;
                    String type = String.valueOf(payload.get("type"));
                    if ("audio".equals(type)) {
                        onPeerControlState.accept(Boolean.TRUE.equals(payload.get("enabled")), null);
                    } else if ("video".equals(type)) {
                        onPeerControlState.accept(null, Boolean.TRUE.equals(payload.get("enabled")));
                    } else if ("state_sync".equals(type)) {
                        Boolean ae = payload.get("audioEnabled") instanceof Boolean b ? b : null;
                        Boolean ve = payload.get("videoEnabled") instanceof Boolean b ? b : null;
                        onPeerControlState.accept(ae, ve);
                    }
                } catch (Exception ignored) {
                }
            }
        });
    }

    private void sendControlJson(Map<String, Object> map) {
        RTCDataChannel ch = this.controlChannel;
        if (ch != null && ch.getState() == RTCDataChannelState.OPEN) {
            try {
                byte[] bytes = JsonUtil.toJSONString(map).getBytes(StandardCharsets.UTF_8);
                ch.send(new RTCDataChannelBuffer(ByteBuffer.wrap(bytes), false));
            } catch (Exception ignored) {
            }
        }
    }

    public void setAudioEnabled(boolean enabled) {
        this.voiceEnabled = enabled;
        if (localAudioTrack != null) {
            localAudioTrack.setEnabled(enabled);
        }
        sendControlJson(Map.of("type", "audio", "enabled", enabled));
    }

    public void setSpeakerMuted(boolean muted) {
        this.speakerMuted = muted;
        if (audioDeviceModule != null) {
            try {
                audioDeviceModule.setSpeakerMute(muted);
            } catch (Exception e) {
                log.debug("setSpeakerMute failed: {}", e.getMessage());
            }
        }
    }

    public void setVideoEnabled(boolean enabled) {
        this.videoEnabled = enabled;
        if (localVideoTrack != null) {
            localVideoTrack.setEnabled(enabled);
        }
        sendControlJson(Map.of("type", "video", "enabled", enabled));
    }

    public void closeAndNotify() {
        if (!destroyed.get()) {
            signalingSender.accept(SignalingType.CLOSE, null);
        }
        destroy();
    }

    public synchronized void destroy() {
        if (!destroyed.compareAndSet(false, true)) {
            return;
        }
        cancelDisconnectWatchdog();
        watchdog.shutdownNow();
        cachedCandidates.clear();

        if (controlChannel != null) {
            try {
                controlChannel.unregisterObserver();
                controlChannel.close();
                controlChannel.dispose();
            } catch (Exception ignored) {
            }
            controlChannel = null;
        }
        if (remoteVideoTrack != null && remoteVideoSink != null) {
            try {
                remoteVideoTrack.removeSink(remoteVideoSink);
            } catch (Exception ignored) {
            }
            remoteVideoTrack = null;
        }
        if (localVideoTrack != null && localVideoSink != null) {
            try {
                localVideoTrack.removeSink(localVideoSink);
            } catch (Exception ignored) {
            }
        }
        if (videoSource != null) {
            try {
                videoSource.stop();
                videoSource.dispose();
            } catch (Exception ignored) {
            }
            videoSource = null;
        }
        if (localVideoTrack != null) {
            try {
                localVideoTrack.dispose();
            } catch (Exception ignored) {
            }
            localVideoTrack = null;
        }
        if (localAudioTrack != null) {
            try {
                localAudioTrack.dispose();
            } catch (Exception ignored) {
            }
            localAudioTrack = null;
        }
        audioSource = null;
        if (peerConnection != null) {
            try {
                peerConnection.close();
            } catch (Exception ignored) {
            }
            peerConnection = null;
        }
        if (factory != null) {
            try {
                factory.dispose();
            } catch (Exception ignored) {
            }
            factory = null;
        }
        if (audioDeviceModule != null) {
            try {
                audioDeviceModule.setSpeakerMute(false);
                audioDeviceModule.dispose();
            } catch (Exception ignored) {
            }
            audioDeviceModule = null;
        }
    }
}
