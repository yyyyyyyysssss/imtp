import { useDispatch, useSelector } from 'react-redux';
import { forwardRef, useCallback, useEffect, useImperativeHandle, useRef } from 'react';
import { startVoiceCall } from '../../redux/slices/chatSlice';
import { CallOperation, Command, SignalingType } from '../../enum';
import IdGen from '../../utils/IdGen';
import Call from '.';

const CallWrapper = forwardRef(({ sendMessage }, ref) => {
    const callRef = useRef(null);
    const dispatch = useDispatch();

    const voiceCall = useSelector((state) => state.chat.voiceCall);
    const { visible, sessionId: activeSessionId } = voiceCall;

    // 使用 ref 持有最新通话状态，避免外部通过 ref 转发信令时读取到过期闭包
    const callStateRef = useRef({ visible, activeSessionId });
    useEffect(() => {
        callStateRef.current = { visible, activeSessionId };
    }, [visible, activeSessionId]);

    const isMatchingActiveSession = (incomingSession) => {
        const { visible: isVis, activeSessionId: activeId } = callStateRef.current;
        if (!isVis || !activeId) {
            return false;
        }
        if (!incomingSession?.id) {
            return true;
        }
        return String(incomingSession.id) === String(activeId);
    };

    const receiveSignalingPreOffer = useCallback(
        (session, callType) => {
            const { visible: isVis, activeSessionId: activeId } = callStateRef.current;
            if (isVis) {
                // 同一会话重复 PRE_OFFER 忽略；其他会话来电回复 BUSY
                if (session?.id && String(session.id) !== String(activeId)) {
                    if (callRef.current?.sendBusy) {
                        callRef.current.sendBusy(session);
                    } else if (sendMessage) {
                        sendMessage({
                            cmd: Command.SIGNALING,
                            ackId: IdGen.nextId(),
                            signalType: SignalingType.BUSY,
                            content: null,
                            sessionId: session.id,
                            sender: session.userId,
                            receiver: session.receiverUserId,
                            deliveryMethod: session.deliveryMethod
                        });
                    }
                }
                return;
            }
            dispatch(
                startVoiceCall({
                    sessionId: session.id,
                    callOperation: CallOperation.ACCEPT,
                    callType
                })
            );
        },
        [dispatch, sendMessage]
    );

    const receiveSignalingOffer = useCallback((sdp, session) => {
        if (!isMatchingActiveSession(session)) {
            return;
        }
        callRef.current?.receiveSignalingOffer(sdp);
    }, []);

    const receiveSignalingAnswer = useCallback((sdp, session) => {
        if (!isMatchingActiveSession(session)) {
            return;
        }
        callRef.current?.receiveSignalingAnswer(sdp);
    }, []);

    const receiveSignalingCandidate = useCallback((candidate, session) => {
        if (!isMatchingActiveSession(session)) {
            return;
        }
        callRef.current?.receiveSignalingCandidate(candidate);
    }, []);

    const receiveSignalingBusy = useCallback((session) => {
        if (!isMatchingActiveSession(session)) {
            return;
        }
        callRef.current?.receiveSignalingBusy();
    }, []);

    const receiveSignalingClose = useCallback((session) => {
        if (!isMatchingActiveSession(session)) {
            return;
        }
        callRef.current?.receiveSignalingClose();
    }, []);

    useImperativeHandle(
        ref,
        () => ({
            receiveSignalingPreOffer,
            receiveSignalingOffer,
            receiveSignalingAnswer,
            receiveSignalingCandidate,
            receiveSignalingBusy,
            receiveSignalingClose
        }),
        [
            receiveSignalingPreOffer,
            receiveSignalingOffer,
            receiveSignalingAnswer,
            receiveSignalingCandidate,
            receiveSignalingBusy,
            receiveSignalingClose
        ]
    );

    return <>{visible && <Call ref={callRef} sendMessage={sendMessage} />}</>;
});

export default CallWrapper;
