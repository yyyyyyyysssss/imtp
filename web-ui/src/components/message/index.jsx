import React, { useCallback } from 'react';
import './index.less';
import { MessageType, MessageStatus, CallOperation, CallType, DeliveryMethod } from '../../enum';
import {
    LoadingOutlined,
    ExclamationCircleFilled,
    CopyOutlined,
    RollbackOutlined,
    DeleteOutlined
} from '@ant-design/icons';
import { Modal, Tooltip, message as antdMessage } from 'antd';
import SmartAvatar from '../smart-avatar';
import TextMessage from './text-message';
import ImageMessage from './image-message';
import FileMessage from './file-message';
import VideoMessage from './video-message';
import VoiceMessage from './voice-message';
import { useDispatch, useSelector } from 'react-redux';
import ProgressOverlayBox from '../ProgressOverlayBox';
import VoiceCallMessage from './voice-call-message';
import VideoCallMessage from './video-call-message';
import MessageQuote from '../message-quote';
import { deleteMessage, startVoiceCall } from '../../redux/slices/chatSlice';
import { formatChatDate } from '../../utils';

const TIME_DIVIDER_GAP_MS = 5 * 60 * 1000;

const Message = React.memo(
    ({ sessionId, messageId, prevMessageId, localIndex, onContextMenu, onQuote, onJumpToQuote, highlighted = false }) => {
    const dispatch = useDispatch();
    const message = useSelector((state) => state.chat.entities.messages[messageId]);
    const prevMessage = useSelector((state) =>
        prevMessageId ? state.chat.entities.messages[prevMessageId] : null
    );
    const selfNickname = useSelector((state) => state.chat.userInfo?.nickname);
    const sessionName = useSelector((state) => state.chat.entities.sessions[sessionId]?.name);
    const sessionDeliveryMethod = useSelector(
        (state) => state.chat.entities.sessions[sessionId]?.deliveryMethod
    );

    const {
        type,
        name,
        avatar,
        deliveryMethod,
        self,
        status,
        content,
        contentMetadata,
        progressId,
        timestamp,
        sendTime
    } = message || {};

    const progressInfo = useSelector((state) => state.chat.uploadProgress[progressId]);

    const resolvedDelivery = deliveryMethod || sessionDeliveryMethod;
    const isGroup = resolvedDelivery === DeliveryMethod.GROUP;
    const displayName = name || (self ? selfNickname : (!isGroup ? sessionName : '')) || '';

    const handleRedial = useCallback(
        (callType) => {
            if (!sessionId || isGroup) {
                return;
            }
            dispatch(
                startVoiceCall({
                    sessionId,
                    callOperation: CallOperation.INVITE,
                    callType
                })
            );
        },
        [dispatch, sessionId, isGroup]
    );

    const handleRedialVoice = useCallback(() => handleRedial(CallType.VOICE), [handleRedial]);
    const handleRedialVideo = useCallback(() => handleRedial(CallType.VIDEO), [handleRedial]);

    const handleContextMenu = useCallback(
        (event) => {
            onContextMenu?.(event, messageId, localIndex);
        },
        [onContextMenu, messageId, localIndex]
    );
    const curTs = Number(timestamp || sendTime || 0);
    const prevTs = Number(prevMessage?.timestamp || prevMessage?.sendTime || 0);
    const showTimeDivider =
        curTs > 0 && (!prevMessage || (prevTs > 0 && curTs - prevTs > TIME_DIVIDER_GAP_MS));

    let messageStatusIcon = null;
    if (status === MessageStatus.PENDING || status === MessageStatus.SENT) {
        messageStatusIcon = <LoadingOutlined className="message-status-pending" />;
    } else if (status === MessageStatus.FAILED) {
        messageStatusIcon = (
            <Tooltip title="发送失败">
                <ExclamationCircleFilled className="message-status-failed-icon" />
            </Tooltip>
        );
    }

    const renderMessage = (msgType, msgContent, meta, msgStatus, isSelf) => {
        switch (msgType) {
            case MessageType.TEXT_MESSAGE:
                return (
                    <TextMessage
                        content={msgContent}
                        direction={isSelf ? 'RIGHT' : 'LEFT'}
                        quoteMessage={meta?.quoteMessage}
                        onJumpToQuote={onJumpToQuote}
                    />
                );
            case MessageType.IMAGE_MESSAGE:
                return <ImageMessage content={msgContent} contentMetadata={meta} status={msgStatus} />;
            case MessageType.VIDEO_MESSAGE:
                return <VideoMessage content={msgContent} contentMetadata={meta} status={msgStatus} />;
            case MessageType.VOICE_MESSAGE:
                return (
                    <VoiceMessage
                        content={msgContent}
                        status={msgStatus}
                        duration={meta?.duration}
                        direction={isSelf ? 'RIGHT' : 'LEFT'}
                    />
                );
            case MessageType.FILE_MESSAGE:
                return (
                    <FileMessage
                        content={msgContent}
                        status={msgStatus}
                        filename={meta?.name}
                        fileSize={meta?.sizeDesc}
                        direction={isSelf ? 'RIGHT' : 'LEFT'}
                    />
                );
            case MessageType.VOICE_CALL_MESSAGE:
                return (
                    <VoiceCallMessage
                        callStatus={meta?.callStatus}
                        duration={meta?.duration}
                        durationDesc={meta?.durationDesc}
                        self={isSelf}
                        onRedial={!isGroup ? handleRedialVoice : undefined}
                    />
                );
            case MessageType.VIDEO_CALL_MESSAGE:
                return (
                    <VideoCallMessage
                        callStatus={meta?.callStatus}
                        duration={meta?.duration}
                        durationDesc={meta?.durationDesc}
                        self={isSelf}
                        onRedial={!isGroup ? handleRedialVideo : undefined}
                    />
                );
            default:
                return null;
        }
    };

    const renderItem = useCallback(
        (msgType, isSelf, msgStatus, msgContent, meta) => {
            const isPending = msgStatus === MessageStatus.PENDING;
            const progress = progressInfo?.percentage;
            switch (msgType) {
                case MessageType.IMAGE_MESSAGE:
                case MessageType.VIDEO_MESSAGE:
                case MessageType.FILE_MESSAGE:
                    return (
                        <ProgressOverlayBox enabled={isPending} progress={progress}>
                            {renderMessage(msgType, msgContent, meta, msgStatus, isSelf)}
                        </ProgressOverlayBox>
                    );
                case MessageType.TEXT_MESSAGE:
                case MessageType.VOICE_MESSAGE:
                case MessageType.VOICE_CALL_MESSAGE:
                case MessageType.VIDEO_CALL_MESSAGE:
                    return renderMessage(msgType, msgContent, meta, msgStatus, isSelf);
                default:
                    return null;
            }
        },
        [progressInfo]
    );

    const handleQuickCopy = useCallback(() => {
        if (content) {
            navigator.clipboard?.writeText(String(content));
            antdMessage.success('已复制');
        }
    }, [content]);

    const handleQuickQuote = useCallback(() => {
        onQuote?.(messageId);
    }, [onQuote, messageId]);

    const handleQuickDelete = useCallback(() => {
        if (!sessionId || !messageId) {
            return;
        }
        Modal.confirm({
            title: '删除消息',
            content: '确定删除该条消息？',
            centered: true,
            okText: '删除',
            okButtonProps: { danger: true },
            cancelText: '取消',
            onOk: () => {
                dispatch(deleteMessage({ id: messageId, sessionId }));
            }
        });
    }, [dispatch, messageId, sessionId]);

    if (!message) {
        return null;
    }

    return (
        <div className="oxygen-message-block">
            {showTimeDivider && (
                <div className="oxygen-time-divider">
                    <span className="oxygen-time-pill">{formatChatDate(curTs)}</span>
                </div>
            )}

            <div className={`oxygen-message-row ${self ? 'is-self' : 'is-other'}`}>
                <SmartAvatar
                    size={38}
                    shape="square"
                    src={avatar}
                    name={displayName}
                    seed={message.sender || displayName}
                    className="oxygen-msg-avatar"
                />

                <div className={`oxygen-msg-col ${self ? 'is-self' : 'is-other'}`}>
                    {!self && deliveryMethod === 'GROUP' && name && (
                        <span className="oxygen-msg-sender">{name}</span>
                    )}

                    {contentMetadata?.quoteMessage && type !== MessageType.TEXT_MESSAGE && (
                        <MessageQuote
                            message={contentMetadata.quoteMessage}
                            variant="standalone"
                            onJump={onJumpToQuote}
                        />
                    )}

                    <div className={`oxygen-msg-bubble-line ${self ? 'is-self' : 'is-other'}`}>
                        <div
                            className={`oxygen-msg-content-wrap ${highlighted ? 'is-highlighted' : ''}`}
                            onContextMenu={handleContextMenu}
                        >
                            {renderItem(type, self, status, content, contentMetadata)}
                        </div>

                        {messageStatusIcon && (
                            <div className="oxygen-msg-status">{messageStatusIcon}</div>
                        )}

                        <div className="oxygen-msg-quick-actions">
                            {type === MessageType.TEXT_MESSAGE && (
                                <Tooltip title="复制">
                                    <button
                                        type="button"
                                        className="oxygen-quick-action-btn"
                                        onClick={handleQuickCopy}
                                        aria-label="复制"
                                    >
                                        <CopyOutlined />
                                    </button>
                                </Tooltip>
                            )}
                            <Tooltip title="引用回复">
                                <button
                                    type="button"
                                    className="oxygen-quick-action-btn"
                                    onClick={handleQuickQuote}
                                    aria-label="引用回复"
                                >
                                    <RollbackOutlined />
                                </button>
                            </Tooltip>
                            <Tooltip title="删除">
                                <button
                                    type="button"
                                    className="oxygen-quick-action-btn oxygen-quick-action-btn--danger"
                                    onClick={handleQuickDelete}
                                    aria-label="删除"
                                >
                                    <DeleteOutlined />
                                </button>
                            </Tooltip>
                        </div>
                    </div>
                </div>
            </div>
        </div>
    );
});

export default Message;
