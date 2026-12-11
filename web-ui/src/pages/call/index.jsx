import React, {
    forwardRef,
    useCallback,
    useEffect,
    useImperativeHandle,
    useRef,
    useState
} from 'react';
import './index.less';
import {
    AudioOutlined,
    AudioMutedOutlined,
    PhoneOutlined,
    MinusOutlined,
    ExpandOutlined,
    SwapOutlined,
    WifiOutlined
} from '@ant-design/icons';
import Draggable from 'react-draggable';
import { message, Spin, Tooltip } from 'antd';
import { useDispatch, useSelector } from 'react-redux';
import { addMessage, stopVoiceCall } from '../../redux/slices/chatSlice';
import {
    HangUpOutlined,
    VideoOffLined,
    VideoOnLined,
    VolumeMutedLined,
    VolumeUpLined
} from '../../components/customIcon';
import SmartAvatar from '../../components/smart-avatar';
import { CallOperation, CallStatus, CallType, MessageType } from '../../enum';
import useTimer from '../../hooks/useTimer';
import WebRTCConnection from '../../webrtc/WebRTCConnection';
import CallRingtone from '../../utils/callRingtone';
import { formatTimeString, timeToSeconds } from '../../utils';
import IdGen from '../../utils/IdGen';

const CALL_TIMEOUT_MS = 45000;

const Call = forwardRef(({ sendMessage }, ref) => {
    const nodeRef = useRef(null);
    const remoteRef = useRef(null);
    const localRef = useRef(null);
    const webrtcRef = useRef(null);
    const ringtoneRef = useRef(null);
    const ringTimeoutRef = useRef(null);
    const controlHideTimerRef = useRef(null);
    const finishedRef = useRef(false);

    const voiceCall = useSelector((state) => state.chat.voiceCall);
    const { callType, callOperation, sessionId } = voiceCall;
    const userInfo = useSelector((state) => state.chat.userInfo) || {};
    const session = useSelector((state) => state.chat.entities.sessions[sessionId]) || {};

    const { name, avatar } = session;
    const isVideoCall = callType === CallType.VIDEO;
    const isInvite = callOperation === CallOperation.INVITE;

    const dispatch = useDispatch();
    const { timer, toggleTimer, resetTimer } = useTimer();

    const [callStatus, setCallStatus] = useState(CallStatus.PENDING);
    const [isMinimized, setIsMinimized] = useState(false);
    const [isControlShow, setIsControlShow] = useState(true);
    const [isRemoteLarge, setIsRemoteLarge] = useState(true);
    const [microphoneMuteFlag, setMicrophoneMuteFlag] = useState(false);
    const [speakerMuteFlag, setSpeakerMuteFlag] = useState(false);
    const [cameraOffFlag, setCameraOffFlag] = useState(false);
    const [remoteCameraOff, setRemoteCameraOff] = useState(false);
    const [remoteMuted, setRemoteMuted] = useState(false);
    const [isReconnecting, setIsReconnecting] = useState(false);

    // 使用 ref 镜像最新状态，防止事件回调与 beforeunload 读到过期闭包
    const callStatusRef = useRef(callStatus);
    const timerRef = useRef(timer);
    const speakerMuteRef = useRef(speakerMuteFlag);
    useEffect(() => {
        callStatusRef.current = callStatus;
    }, [callStatus]);
    useEffect(() => {
        timerRef.current = timer;
    }, [timer]);
    useEffect(() => {
        speakerMuteRef.current = speakerMuteFlag;
        if (remoteRef.current) {
            remoteRef.current.muted = speakerMuteFlag;
        }
    }, [speakerMuteFlag]);

    const clearRingTimeout = useCallback(() => {
        if (ringTimeoutRef.current) {
            clearTimeout(ringTimeoutRef.current);
            ringTimeoutRef.current = null;
        }
    }, []);

    const stopRingtone = useCallback(() => {
        ringtoneRef.current?.stop();
    }, []);

    const buildMessageBase = useCallback(
        (type, content) => {
            const id = IdGen.nextId();
            return {
                id,
                ackId: id,
                type,
                content,
                sessionId: session.id,
                sender: userInfo.id,
                receiver: session.receiverUserId,
                deliveryMethod: session.deliveryMethod,
                self: true,
                timestamp: Date.now(),
                name: userInfo.nickname,
                avatar: userInfo.avatar
            };
        },
        [session.id, session.receiverUserId, session.deliveryMethod, userInfo.id, userInfo.nickname, userInfo.avatar]
    );

    const sendCallRecordMessage = useCallback(
        (resolvedStatus) => {
            if (!session.id || !userInfo.id) {
                return;
            }
            const msgType = isVideoCall
                ? MessageType.VIDEO_CALL_MESSAGE
                : MessageType.VOICE_CALL_MESSAGE;
            const currentTimer = timerRef.current || '00:00:00';
            const msg = {
                ...buildMessageBase(msgType, null),
                contentMetadata: {
                    callStatus: resolvedStatus,
                    duration:
                        resolvedStatus === CallStatus.COMPLETED ? timeToSeconds(currentTimer) : 0,
                    durationDesc:
                        resolvedStatus === CallStatus.COMPLETED
                            ? formatTimeString(currentTimer)
                            : '00:00'
                }
            };
            dispatch(addMessage({ sessionId, message: msg }));
            sendMessage(msg);
        },
        [buildMessageBase, dispatch, isVideoCall, sendMessage, session.id, sessionId, userInfo.id]
    );

    const stopCall = useCallback(() => {
        clearRingTimeout();
        stopRingtone();
        resetTimer();
        dispatch(stopVoiceCall());
    }, [clearRingTimeout, stopRingtone, resetTimer, dispatch]);

    const resolveEndStatus = useCallback((endedByRemote, interrupted = false) => {
        if (interrupted) {
            return CallStatus.INTERRUPTED;
        }
        const cur = callStatusRef.current;
        if (cur === CallStatus.PROGRESSING) {
            return CallStatus.COMPLETED;
        }
        return endedByRemote ? CallStatus.REFUSED : CallStatus.CANCELLED;
    }, []);

    // 主动挂断 / 取消 / 拒接
    const hangUp = useCallback(
        (options = {}) => {
            if (finishedRef.current) {
                return;
            }
            finishedRef.current = true;
            const { interrupted = false, skipRecord = false } = options;
            if (isInvite && !skipRecord) {
                sendCallRecordMessage(resolveEndStatus(false, interrupted));
            }
            webrtcRef.current?.close();
            stopCall();
        },
        [isInvite, resolveEndStatus, sendCallRecordMessage, stopCall]
    );

    // 保持 hangUp 最新引用供 beforeunload / 断线回调使用
    const hangUpRef = useRef(hangUp);
    useEffect(() => {
        hangUpRef.current = hangUp;
    }, [hangUp]);

    const startCall = useCallback(() => {
        clearRingTimeout();
        stopRingtone();
        setIsReconnecting(false);
        toggleTimer();
        setCallStatus(CallStatus.PROGRESSING);
    }, [clearRingTimeout, stopRingtone, toggleTimer]);

    // 初始化 WebRTC、铃声与呼叫超时
    useEffect(() => {
        finishedRef.current = false;
        const rtc = new WebRTCConnection(callType, session, sendMessage);
        webrtcRef.current = rtc;

        rtc.onLocalStream = (stream) => {
            if (localRef.current) {
                localRef.current.srcObject = stream;
            }
        };

        rtc.ontrack = (event) => {
            if (localRef.current && rtc.localStream && localRef.current.srcObject !== rtc.localStream) {
                localRef.current.srcObject = rtc.localStream;
            }
            if (remoteRef.current && event.streams && event.streams[0]) {
                remoteRef.current.srcObject = event.streams[0];
                remoteRef.current.muted = speakerMuteRef.current;
            }
            if (callStatusRef.current !== CallStatus.PROGRESSING) {
                startCall();
            }
        };

        rtc.onConnectionStateChange = (state) => {
            if (state === 'disconnected') {
                setIsReconnecting(true);
            } else if (state === 'connected' || state === 'completed') {
                setIsReconnecting(false);
            }
        };

        rtc.onDisconnected = () => {
            if (finishedRef.current) {
                return;
            }
            message.warning('网络连接已断开，通话中断');
            hangUpRef.current({ interrupted: true });
        };

        rtc.onPeerControl = (payload) => {
            if (!payload) {
                return;
            }
            if (payload.type === 'video') {
                setRemoteCameraOff(!payload.enabled);
            } else if (payload.type === 'audio') {
                setRemoteMuted(!payload.enabled);
            } else if (payload.type === 'state_sync') {
                setRemoteCameraOff(payload.videoEnabled === false);
                setRemoteMuted(payload.audioEnabled === false);
            }
        };

        // 播放柔和振铃提示音
        ringtoneRef.current = new CallRingtone();
        ringtoneRef.current.start(isInvite ? 'outgoing' : 'incoming');

        if (isInvite) {
            rtc.sendPreOffer();
            // 45s 无人接听自动取消
            ringTimeoutRef.current = setTimeout(() => {
                if (!finishedRef.current && callStatusRef.current === CallStatus.PENDING) {
                    message.info('对方暂时无人接听');
                    hangUpRef.current();
                }
            }, CALL_TIMEOUT_MS);
        }

        const handleBeforeUnload = () => {
            hangUpRef.current();
        };
        window.addEventListener('beforeunload', handleBeforeUnload);

        return () => {
            window.removeEventListener('beforeunload', handleBeforeUnload);
            if (controlHideTimerRef.current) {
                clearTimeout(controlHideTimerRef.current);
            }
            clearRingTimeout();
            ringtoneRef.current?.stop();
            rtc.destroy();
        };
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, []);

    // 收到对方 Offer（主叫端在被叫点接听后触发）
    const receiveSignalingOffer = useCallback(async (offerSdp) => {
        if (finishedRef.current) {
            return;
        }
        clearRingTimeout();
        stopRingtone();
        setCallStatus(CallStatus.CONNECTING);
        try {
            await webrtcRef.current?.receiveOffer(offerSdp);
        } catch (err) {
            if (!finishedRef.current) {
                message.error(err?.friendlyMessage || '无法启动媒体设备，通话已取消');
                hangUpRef.current({ interrupted: true });
            }
        }
    }, [clearRingTimeout, stopRingtone]);

    const receiveSignalingAnswer = useCallback(async (answerSdp) => {
        if (finishedRef.current) {
            return;
        }
        try {
            await webrtcRef.current?.receiveAnswer(answerSdp);
        } catch (err) {
            console.error('[Call] receiveAnswer failed:', err);
        }
    }, []);

    const receiveSignalingCandidate = useCallback((candidate) => {
        if (finishedRef.current) {
            return;
        }
        webrtcRef.current?.receiveCandidate(candidate);
    }, []);

    const sendBusy = useCallback(async (targetSession) => {
        await webrtcRef.current?.sendBusy(targetSession);
    }, []);

    const receiveSignalingBusy = useCallback(async () => {
        if (finishedRef.current) {
            return;
        }
        finishedRef.current = true;
        message.info('对方正在通话中，请稍后再试');
        await webrtcRef.current?.receiveBusy();
        stopCall();
    }, [stopCall]);

    const receiveSignalingClose = useCallback(async () => {
        if (finishedRef.current) {
            return;
        }
        finishedRef.current = true;
        if (isInvite) {
            sendCallRecordMessage(resolveEndStatus(true, false));
        }
        await webrtcRef.current?.receiveClose();
        stopCall();
    }, [isInvite, resolveEndStatus, sendCallRecordMessage, stopCall]);

    useImperativeHandle(
        ref,
        () => ({
            sendBusy,
            receiveSignalingOffer,
            receiveSignalingAnswer,
            receiveSignalingCandidate,
            receiveSignalingBusy,
            receiveSignalingClose
        }),
        [
            sendBusy,
            receiveSignalingOffer,
            receiveSignalingAnswer,
            receiveSignalingCandidate,
            receiveSignalingBusy,
            receiveSignalingClose
        ]
    );

    // 被叫接听
    const accept = useCallback(async () => {
        if (finishedRef.current || callStatusRef.current !== CallStatus.PENDING) {
            return;
        }
        stopRingtone();
        setCallStatus(CallStatus.CONNECTING);
        try {
            await webrtcRef.current?.sendOffer();
        } catch (err) {
            if (!finishedRef.current) {
                message.error(err?.friendlyMessage || '无法启动媒体设备，请检查权限');
                hangUpRef.current({ skipRecord: true });
            }
        }
    }, [stopRingtone]);

    const toggleMicrophone = useCallback(() => {
        setMicrophoneMuteFlag((prev) => {
            const nextMuted = !prev;
            webrtcRef.current?.setAudioEnabled(!nextMuted);
            return nextMuted;
        });
    }, []);

    const toggleSpeaker = useCallback(() => {
        setSpeakerMuteFlag((prev) => !prev);
    }, []);

    const toggleCamera = useCallback(() => {
        setCameraOffFlag((prev) => {
            const nextOff = !prev;
            webrtcRef.current?.setVideoEnabled(!nextOff);
            return nextOff;
        });
    }, []);

    const toggleScreenSwap = useCallback(() => {
        setIsRemoteLarge((prev) => !prev);
    }, []);

    const handleMouseEnter = useCallback(() => {
        if (controlHideTimerRef.current) {
            clearTimeout(controlHideTimerRef.current);
            controlHideTimerRef.current = null;
        }
        setIsControlShow(true);
    }, []);

    const handleMouseLeave = useCallback(() => {
        if (isVideoCall && callStatusRef.current === CallStatus.PROGRESSING) {
            controlHideTimerRef.current = setTimeout(() => {
                setIsControlShow(false);
            }, 1800);
        }
    }, [isVideoCall]);

    const statusText = (() => {
        if (isReconnecting) {
            return '网络波动，正在重连...';
        }
        if (callStatus === CallStatus.PROGRESSING) {
            return formatTimeString(timer);
        }
        if (callStatus === CallStatus.CONNECTING) {
            return '正在建立安全通话连接...';
        }
        if (isInvite) {
            return '正在等待对方接受...';
        }
        return isVideoCall ? '邀请你进行视频通话' : '邀请你进行语音通话';
    })();

    const hangUpLabel =
        callStatus === CallStatus.PROGRESSING ? '挂断' : isInvite ? '取消' : '拒绝';

    const showLocalStage = isVideoCall && !isRemoteLarge;
    const largeCamOff = showLocalStage ? cameraOffFlag : remoteCameraOff;
    const smallCamOff = showLocalStage ? remoteCameraOff : cameraOffFlag;

    return (
        <Draggable
            nodeRef={nodeRef}
            offsetParent={document.body}
            handle=".ox-call-drag"
            cancel="button"
        >
            <div
                ref={nodeRef}
                className={`ox-call-shell ${isVideoCall ? 'is-video' : 'is-voice'} ${
                    isMinimized ? 'is-minimized' : ''
                }`}
                onMouseEnter={handleMouseEnter}
                onMouseLeave={handleMouseLeave}
            >
                {/* 媒体元素始终常驻挂载，最小化/切换画面时不中断音视频播放 */}
                {isVideoCall ? (
                    <div className="ox-call-video-stage">
                        <video
                            ref={remoteRef}
                            autoPlay
                            playsInline
                            className={`ox-call-video ${isRemoteLarge ? 'is-large' : 'is-small'} ${
                                remoteCameraOff || callStatus !== CallStatus.PROGRESSING ? 'is-hidden-feed' : ''
                            }`}
                            onClick={!isRemoteLarge ? toggleScreenSwap : undefined}
                        />
                        <video
                            ref={localRef}
                            autoPlay
                            playsInline
                            muted
                            className={`ox-call-video is-mirrored ${isRemoteLarge ? 'is-small' : 'is-large'} ${
                                cameraOffFlag || callStatus !== CallStatus.PROGRESSING ? 'is-hidden-feed' : ''
                            }`}
                            onClick={isRemoteLarge ? toggleScreenSwap : undefined}
                        />

                        {/* 大画面无视频流或摄像头关闭时的头像占位 */}
                        {callStatus === CallStatus.PROGRESSING && largeCamOff && (
                            <div className="ox-call-video-placeholder">
                                <SmartAvatar
                                    size={84}
                                    shape="circle"
                                    src={showLocalStage ? userInfo.avatar : avatar}
                                    name={showLocalStage ? userInfo.nickname : name}
                                    seed={showLocalStage ? userInfo.id : sessionId}
                                />
                                <span>{showLocalStage ? '已关闭本地摄像头' : '对方已关闭摄像头'}</span>
                            </div>
                        )}

                        {/* 画中画小窗占位及切换提示 */}
                        {callStatus === CallStatus.PROGRESSING && (
                            <div
                                className={`ox-call-pip-overlay ${smallCamOff ? 'is-cam-off' : ''}`}
                                onClick={toggleScreenSwap}
                                title="点击切换大小画面"
                            >
                                {smallCamOff && (
                                    <div className="ox-call-pip-placeholder">
                                        <SmartAvatar
                                            size={42}
                                            shape="circle"
                                            src={showLocalStage ? avatar : userInfo.avatar}
                                            name={showLocalStage ? name : userInfo.nickname}
                                            seed={showLocalStage ? sessionId : userInfo.id}
                                        />
                                        <span>摄像头已关</span>
                                    </div>
                                )}
                                <span className="ox-call-pip-swap-badge">
                                    <SwapOutlined />
                                </span>
                            </div>
                        )}
                    </div>
                ) : (
                    <>
                        <audio ref={remoteRef} autoPlay />
                        <audio ref={localRef} autoPlay muted />
                    </>
                )}

                {/* 最小化悬浮胶囊视图 */}
                {isMinimized ? (
                    <div className="ox-call-mini ox-call-drag">
                        <SmartAvatar
                            size={36}
                            shape="circle"
                            src={avatar}
                            name={name}
                            seed={sessionId || name}
                            className="ox-call-mini-avatar"
                        />
                        <div className="ox-call-mini-info">
                            <span className="ox-call-mini-name">{name || '通话中'}</span>
                            <span className="ox-call-mini-status">
                                <span
                                    className={`ox-call-live-dot ${
                                        callStatus === CallStatus.PROGRESSING ? 'is-live' : ''
                                    }`}
                                />
                                {callStatus === CallStatus.PROGRESSING
                                    ? formatTimeString(timer)
                                    : isInvite
                                      ? '呼叫中'
                                      : '来电'}
                            </span>
                        </div>
                        <div className="ox-call-mini-actions">
                            <Tooltip title="展开通话窗口">
                                <button
                                    type="button"
                                    className="ox-call-mini-btn"
                                    onClick={() => setIsMinimized(false)}
                                >
                                    <ExpandOutlined />
                                </button>
                            </Tooltip>
                            <Tooltip title={hangUpLabel}>
                                <button
                                    type="button"
                                    className="ox-call-mini-btn is-danger"
                                    onClick={() => hangUp()}
                                >
                                    <HangUpOutlined size={15} />
                                </button>
                            </Tooltip>
                        </div>
                    </div>
                ) : (
                    /* 完整通话界面 */
                    <div
                        className={`ox-call-chrome ${
                            isVideoCall && callStatus === CallStatus.PROGRESSING && !isControlShow
                                ? 'is-faded'
                                : ''
                        }`}
                    >
                        {/* 顶部拖拽与状态栏 */}
                        <header className="ox-call-topbar ox-call-drag">
                            <div className="ox-call-topbar-left">
                                <span className="ox-call-type-pill">
                                    <span
                                        className={`ox-call-live-dot ${
                                            callStatus === CallStatus.PROGRESSING ? 'is-live' : ''
                                        }`}
                                    />
                                    {isVideoCall ? '视频通话' : '语音通话'}
                                </span>
                            </div>

                            <div className="ox-call-topbar-center">
                                {callStatus === CallStatus.PROGRESSING && (
                                    <span className="ox-call-timer">{formatTimeString(timer)}</span>
                                )}
                            </div>

                            <div className="ox-call-topbar-right">
                                <Tooltip title="最小化">
                                    <button
                                        type="button"
                                        className="ox-call-icon-btn"
                                        onClick={() => setIsMinimized(true)}
                                        aria-label="最小化"
                                    >
                                        <MinusOutlined />
                                    </button>
                                </Tooltip>
                            </div>
                        </header>

                        {/* 弱网重连 / 对方静音提示条 */}
                        {(isReconnecting || (remoteMuted && callStatus === CallStatus.PROGRESSING)) && (
                            <div className="ox-call-banner">
                                {isReconnecting ? (
                                    <>
                                        <WifiOutlined />
                                        <span>网络波动，正在尝试恢复连接...</span>
                                    </>
                                ) : (
                                    <>
                                        <AudioMutedOutlined />
                                        <span>对方已关闭麦克风</span>
                                    </>
                                )}
                            </div>
                        )}

                        {/* 中央头像与用户信息区：语音通话全程显示，视频通话在未接通前显示 */}
                        {(!isVideoCall || callStatus !== CallStatus.PROGRESSING) && (
                            <div className="ox-call-center">
                                <div
                                    className={`ox-call-avatar-halo ${
                                        callStatus === CallStatus.PROGRESSING
                                            ? 'is-active'
                                            : 'is-ringing'
                                    }`}
                                >
                                    <span className="ox-call-ring ox-call-ring--1" />
                                    <span className="ox-call-ring ox-call-ring--2" />
                                    <SmartAvatar
                                        size={92}
                                        shape="circle"
                                        src={avatar}
                                        name={name}
                                        seed={sessionId || name}
                                        className="ox-call-peer-avatar"
                                    />
                                </div>

                                <h3 className="ox-call-peer-name">{name || '联系人'}</h3>
                                <p className="ox-call-status-text">{statusText}</p>

                                {!isVideoCall && callStatus === CallStatus.PROGRESSING && (
                                    <div className="ox-call-wave" aria-hidden="true">
                                        <span />
                                        <span />
                                        <span />
                                        <span />
                                        <span />
                                    </div>
                                )}
                            </div>
                        )}

                        {/* 底部操作控制区 */}
                        <footer className="ox-call-dock">
                            {/* 功能开关行（呼叫中/通话中展示，来电未接听时隐藏减少干扰） */}
                            {(callStatus === CallStatus.PROGRESSING ||
                                callStatus === CallStatus.CONNECTING ||
                                isInvite) && (
                                <div className="ox-call-tools-row">
                                    <div className="ox-call-action-item">
                                        <button
                                            type="button"
                                            className={`ox-call-btn ${microphoneMuteFlag ? 'is-toggled' : ''}`}
                                            onClick={toggleMicrophone}
                                            aria-label={microphoneMuteFlag ? '取消静音' : '静音'}
                                        >
                                            {microphoneMuteFlag ? (
                                                <AudioMutedOutlined />
                                            ) : (
                                                <AudioOutlined />
                                            )}
                                        </button>
                                        <span className="ox-call-btn-label">
                                            {microphoneMuteFlag ? '已静音' : '麦克风'}
                                        </span>
                                    </div>

                                    <div className="ox-call-action-item">
                                        <button
                                            type="button"
                                            className={`ox-call-btn ${speakerMuteFlag ? 'is-toggled' : ''}`}
                                            onClick={toggleSpeaker}
                                            aria-label={speakerMuteFlag ? '开启声音' : '关闭声音'}
                                        >
                                            {speakerMuteFlag ? (
                                                <VolumeMutedLined size={22} />
                                            ) : (
                                                <VolumeUpLined size={22} />
                                            )}
                                        </button>
                                        <span className="ox-call-btn-label">
                                            {speakerMuteFlag ? '已静音' : '扬声器'}
                                        </span>
                                    </div>

                                    {isVideoCall && (
                                        <div className="ox-call-action-item">
                                            <button
                                                type="button"
                                                className={`ox-call-btn ${cameraOffFlag ? 'is-toggled' : ''}`}
                                                onClick={toggleCamera}
                                                aria-label={cameraOffFlag ? '开启摄像头' : '关闭摄像头'}
                                            >
                                                {cameraOffFlag ? (
                                                    <VideoOffLined size={22} />
                                                ) : (
                                                    <VideoOnLined size={22} />
                                                )}
                                            </button>
                                            <span className="ox-call-btn-label">
                                                {cameraOffFlag ? '已关闭' : '摄像头'}
                                            </span>
                                        </div>
                                    )}
                                </div>
                            )}

                            {/* 主操作行：挂断/取消/拒绝 + 接听 */}
                            <div className="ox-call-primary-row">
                                <div className="ox-call-action-item">
                                    <button
                                        type="button"
                                        className="ox-call-btn is-hangup"
                                        onClick={() => hangUp()}
                                        aria-label={hangUpLabel}
                                    >
                                        <HangUpOutlined size={26} />
                                    </button>
                                    <span className="ox-call-btn-label">{hangUpLabel}</span>
                                </div>

                                {!isInvite && callStatus !== CallStatus.PROGRESSING && (
                                    <div className="ox-call-action-item">
                                        <Spin spinning={callStatus === CallStatus.CONNECTING}>
                                            <button
                                                type="button"
                                                className="ox-call-btn is-accept"
                                                onClick={accept}
                                                disabled={callStatus === CallStatus.CONNECTING}
                                                aria-label="接听"
                                            >
                                                <PhoneOutlined />
                                            </button>
                                        </Spin>
                                        <span className="ox-call-btn-label">
                                            {callStatus === CallStatus.CONNECTING ? '连接中' : '接听'}
                                        </span>
                                    </div>
                                )}
                            </div>
                        </footer>
                    </div>
                )}
            </div>
        </Draggable>
    );
});

export default React.memo(Call);
