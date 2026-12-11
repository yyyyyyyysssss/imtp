import { CallType, Command, SignalingType } from '../enum';
import env from '../env';
import IdGen from '../utils/IdGen';
// 保留 webrtc-adapter 引入以抹平跨浏览器 WebRTC 差异
import 'webrtc-adapter';

const DISCONNECT_GRACE_MS = 8000;

const formatMediaError = (err, callType) => {
    const needCamera = callType === CallType.VIDEO;
    const deviceLabel = needCamera ? '摄像头或麦克风' : '麦克风';
    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
        return '当前浏览器环境不支持音视频采集（需 HTTPS 或 localhost 环境）';
    }
    switch (err?.name) {
        case 'NotAllowedError':
        case 'PermissionDeniedError':
            return `未授予${deviceLabel}权限，请在浏览器地址栏允许访问后重试`;
        case 'NotFoundError':
        case 'DevicesNotFoundError':
            return `未检测到可用的${deviceLabel}设备`;
        case 'NotReadableError':
        case 'TrackStartError':
            return `${deviceLabel}正被其他应用占用，请关闭占用后重试`;
        case 'OverconstrainedError':
            return `${deviceLabel}不支持当前媒体参数，请检查设备配置`;
        default:
            return `获取${deviceLabel}失败：${err?.message || '未知错误'}`;
    }
};

class WebRTCConnection {
    constructor(callType, session, sendMessage) {
        this.callType = callType;
        this.session = session;
        this.sendMessage = sendMessage;

        this.rtc = null;
        this.localStream = null;
        this.controlChannel = null;

        this.inited = false;
        this.isDestroyed = false;
        this.isRemoteDescriptionSet = false;
        this.voiceEnabled = true;
        this.videoEnabled = callType === CallType.VIDEO;
        this.cachedCandidates = [];
        this.disconnectTimer = null;

        // 外部可绑定的事件回调
        this.ontrack = null;
        this.onLocalStream = null;
        this.onConnectionStateChange = null;
        this.onDisconnected = null;
        this.onPeerControl = null;
    }

    async #init() {
        if (this.inited && this.rtc) {
            return;
        }
        if (this.isDestroyed) {
            throw new Error('WebRTC connection already destroyed');
        }

        const localStream = await this.getUserMedia();
        if (this.isDestroyed) {
            localStream.getTracks().forEach((t) => t.stop());
            throw new Error('WebRTC connection destroyed during media init');
        }

        const rtc = new RTCPeerConnection({
            iceServers: env.iceServers || [
                { urls: 'stun:ys0921.top:25349' }
            ]
        });
        this.rtc = rtc;

        // 必须在 setLocalDescription 之前绑定 onicecandidate，防止早期候选地址丢失
        rtc.onicecandidate = (e) => {
            if (this.isDestroyed || !e.candidate) {
                return;
            }
            const msg = this.#signalingMessage(
                SignalingType.CANDIDATE,
                JSON.stringify(e.candidate)
            );
            this.sendMessage(msg);
        };

        // 监听远端音视频流轨道
        rtc.ontrack = (event) => {
            if (this.isDestroyed) {
                return;
            }
            this.ontrack?.(event);
        };

        // 监听连接状态，处理弱网重连与异常中断
        const handleState = (state) => {
            if (this.isDestroyed) {
                return;
            }
            this.onConnectionStateChange?.(state);
            if (state === 'connected' || state === 'completed') {
                this.#clearDisconnectTimer();
            } else if (state === 'disconnected') {
                this.#clearDisconnectTimer();
                this.disconnectTimer = setTimeout(() => {
                    if (!this.isDestroyed) {
                        const curState = this.rtc?.iceConnectionState || this.rtc?.connectionState;
                        if (curState === 'disconnected' || curState === 'failed' || curState === 'closed') {
                            this.onDisconnected?.('disconnected');
                        }
                    }
                }, DISCONNECT_GRACE_MS);
            } else if (state === 'failed') {
                this.#clearDisconnectTimer();
                this.onDisconnected?.('failed');
            }
        };

        rtc.oniceconnectionstatechange = () => {
            handleState(rtc.iceConnectionState);
        };
        rtc.onconnectionstatechange = () => {
            if (rtc.connectionState) {
                handleState(rtc.connectionState);
            }
        };

        // 轻量级控制通道：用于在 Web 端之间同步静音/关闭摄像头状态（兼容不建立 DataChannel 的对端）
        rtc.ondatachannel = (event) => {
            if (event.channel && event.channel.label === 'call_control') {
                this.#bindControlChannel(event.channel);
            }
        };

        // 添加本地轨道并应用当前静音/摄像头开关状态
        const tracks = localStream.getTracks();
        for (const track of tracks) {
            if (track.kind === 'audio') {
                track.enabled = this.voiceEnabled;
            } else if (track.kind === 'video') {
                track.enabled = this.videoEnabled;
            }
            rtc.addTrack(track, localStream);
        }

        this.inited = true;
    }

    #bindControlChannel(channel) {
        this.controlChannel = channel;
        channel.onopen = () => {
            // 通道打开时同步一次当前状态
            this.#sendPeerControl({
                type: 'state_sync',
                audioEnabled: this.voiceEnabled,
                videoEnabled: this.videoEnabled
            });
        };
        channel.onmessage = (event) => {
            if (this.isDestroyed) {
                return;
            }
            try {
                const payload = JSON.parse(event.data);
                this.onPeerControl?.(payload);
            } catch (e) {
                // ignore malformed control message
            }
        };
    }

    #sendPeerControl(payload) {
        if (this.controlChannel && this.controlChannel.readyState === 'open') {
            try {
                this.controlChannel.send(JSON.stringify(payload));
            } catch (e) {
                // ignore
            }
        }
    }

    #clearDisconnectTimer() {
        if (this.disconnectTimer) {
            clearTimeout(this.disconnectTimer);
            this.disconnectTimer = null;
        }
    }

    async getUserMedia() {
        if (this.localStream) {
            return this.localStream;
        }
        if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
            const err = new Error(formatMediaError(null, this.callType));
            err.friendlyMessage = err.message;
            throw err;
        }

        const audioConstraints = {
            echoCancellation: true,
            noiseSuppression: true,
            autoGainControl: true
        };
        const videoConstraints =
            this.callType === CallType.VIDEO
                ? {
                      width: { ideal: 1280 },
                      height: { ideal: 720 },
                      frameRate: { ideal: 30, max: 30 },
                      facingMode: 'user'
                  }
                : false;

        try {
            const stream = await navigator.mediaDevices.getUserMedia({
                video: videoConstraints,
                audio: audioConstraints
            });
            if (this.isDestroyed) {
                stream.getTracks().forEach((t) => t.stop());
                throw new Error('WebRTC connection destroyed');
            }
            this.localStream = stream;
            this.onLocalStream?.(stream);
            return stream;
        } catch (err) {
            // 若高分辨率视频约束导致 OverconstrainedError，自动降级为默认 video: true
            if (this.callType === CallType.VIDEO && err?.name === 'OverconstrainedError') {
                try {
                    const fallbackStream = await navigator.mediaDevices.getUserMedia({
                        video: true,
                        audio: true
                    });
                    if (this.isDestroyed) {
                        fallbackStream.getTracks().forEach((t) => t.stop());
                        throw new Error('WebRTC connection destroyed');
                    }
                    this.localStream = fallbackStream;
                    this.onLocalStream?.(fallbackStream);
                    return fallbackStream;
                } catch (fallbackErr) {
                    fallbackErr.friendlyMessage = formatMediaError(fallbackErr, this.callType);
                    throw fallbackErr;
                }
            }
            err.friendlyMessage = formatMediaError(err, this.callType);
            throw err;
        }
    }

    async sendPreOffer() {
        if (this.isDestroyed) {
            return;
        }
        const msg = this.#signalingMessage(SignalingType.PRE_OFFER, this.callType);
        this.sendMessage(msg);
    }

    // 发起 Offer（当前协议由被叫接听时发起）
    async sendOffer() {
        await this.#init();
        if (this.isDestroyed || !this.rtc) {
            return null;
        }
        if (!this.controlChannel) {
            const channel = this.rtc.createDataChannel('call_control');
            this.#bindControlChannel(channel);
        }
        const offer = await this.rtc.createOffer();
        if (this.isDestroyed || !this.rtc) {
            return null;
        }
        await this.rtc.setLocalDescription(offer);
        const msg = this.#signalingMessage(SignalingType.OFFER, offer.sdp);
        this.sendMessage(msg);
        return offer;
    }

    // 接收 Offer 并回复 Answer
    async receiveOffer(offerSdp) {
        await this.#init();
        if (this.isDestroyed || !this.rtc) {
            return;
        }
        await this.#setRemoteDescription('offer', offerSdp);
        if (this.isDestroyed || !this.rtc) {
            return;
        }
        const answer = await this.rtc.createAnswer();
        if (this.isDestroyed || !this.rtc) {
            return;
        }
        await this.rtc.setLocalDescription(answer);
        const msg = this.#signalingMessage(SignalingType.ANSWER, answer.sdp);
        this.sendMessage(msg);
    }

    // 接收 Answer
    async receiveAnswer(sdp) {
        if (this.isDestroyed || !this.rtc) {
            return;
        }
        await this.#setRemoteDescription('answer', sdp);
    }

    // 接收远端 ICE Candidate
    async receiveCandidate(candidate) {
        if (this.isDestroyed || !candidate) {
            return;
        }
        await this.#addIceCandidate(candidate);
    }

    // 设置远端 SDP 并清空缓存的候选地址
    async #setRemoteDescription(type, sdp) {
        if (this.isDestroyed || !this.rtc) {
            return;
        }
        await this.rtc.setRemoteDescription(
            new RTCSessionDescription({
                type,
                sdp
            })
        );
        this.isRemoteDescriptionSet = true;
        const pending = this.cachedCandidates.splice(0, this.cachedCandidates.length);
        for (const candidate of pending) {
            await this.#addIceCandidate(candidate);
        }
    }

    async #addIceCandidate(candidate) {
        if (this.isDestroyed) {
            return;
        }
        if (!this.isRemoteDescriptionSet || !this.rtc) {
            this.cachedCandidates.push(candidate);
            return;
        }
        try {
            const parsed = typeof candidate === 'string' ? JSON.parse(candidate) : candidate;
            if (parsed) {
                await this.rtc.addIceCandidate(new RTCIceCandidate(parsed));
            }
        } catch (err) {
            console.warn('[WebRTC] addIceCandidate failed:', err);
        }
    }

    // 发送忙线信令（发给第三者会话，不影响当前通话）
    async sendBusy(targetSession) {
        if (!targetSession) {
            return;
        }
        const msg = {
            cmd: Command.SIGNALING,
            ackId: IdGen.nextId(),
            signalType: SignalingType.BUSY,
            content: null,
            sessionId: targetSession.id,
            sender: targetSession.userId,
            receiver: targetSession.receiverUserId,
            deliveryMethod: targetSession.deliveryMethod
        };
        this.sendMessage(msg);
    }

    async receiveBusy() {
        await this.destroy();
    }

    async receiveClose() {
        await this.destroy();
    }

    // 麦克风静音控制
    async mute() {
        this.setAudioEnabled(false);
    }

    async unmute() {
        this.setAudioEnabled(true);
    }

    setAudioEnabled(enabled) {
        this.voiceEnabled = Boolean(enabled);
        if (this.localStream) {
            this.localStream.getAudioTracks().forEach((track) => {
                track.enabled = this.voiceEnabled;
            });
        }
        this.#sendPeerControl({ type: 'audio', enabled: this.voiceEnabled });
    }

    // 摄像头开关控制
    setVideoEnabled(enabled) {
        this.videoEnabled = Boolean(enabled);
        if (this.localStream) {
            this.localStream.getVideoTracks().forEach((track) => {
                track.enabled = this.videoEnabled;
            });
        }
        this.#sendPeerControl({ type: 'video', enabled: this.videoEnabled });
    }

    // 主动挂断并通知对端
    async close() {
        if (!this.isDestroyed) {
            const msg = this.#signalingMessage(SignalingType.CLOSE, null);
            this.sendMessage(msg);
        }
        await this.destroy();
    }

    // 彻底释放媒体轨道与连接资源
    async destroy() {
        this.isDestroyed = true;
        this.inited = false;
        this.isRemoteDescriptionSet = false;
        this.cachedCandidates = [];
        this.#clearDisconnectTimer();

        if (this.controlChannel) {
            try {
                this.controlChannel.onopen = null;
                this.controlChannel.onmessage = null;
                this.controlChannel.onclose = null;
                this.controlChannel.close();
            } catch (e) {
                // ignore
            }
            this.controlChannel = null;
        }

        if (this.localStream) {
            this.localStream.getTracks().forEach((track) => {
                try {
                    track.stop();
                } catch (e) {
                    // ignore
                }
            });
            this.localStream = null;
        }

        if (this.rtc) {
            try {
                this.rtc.onicecandidate = null;
                this.rtc.ontrack = null;
                this.rtc.oniceconnectionstatechange = null;
                this.rtc.onconnectionstatechange = null;
                this.rtc.ondatachannel = null;
                this.rtc.close();
            } catch (e) {
                // ignore
            }
            this.rtc = null;
        }
    }

    #signalingMessage(signalType, content) {
        const id = IdGen.nextId();
        return {
            cmd: Command.SIGNALING,
            ackId: id,
            signalType,
            content,
            sessionId: this.session.id,
            sender: this.session.userId,
            receiver: this.session.receiverUserId,
            deliveryMethod: this.session.deliveryMethod
        };
    }
}

export default WebRTCConnection;
