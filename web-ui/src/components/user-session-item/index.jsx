import React, { useMemo } from 'react';
import './index.less';
import { Popconfirm, Tooltip } from 'antd';
import { DeleteOutlined, TeamOutlined } from '@ant-design/icons';
import SmartAvatar from '../smart-avatar';
import { useSelector, useDispatch } from 'react-redux';
import { DeliveryMethod, MessageType } from '../../enum';
import { formatChatDate } from '../../utils';
import { removeSession } from '../../redux/slices/chatSlice';
import { deleteUserSessionById } from '../../api/ApiService';

const UserSessionItem = React.memo(({ sessionId, selected = false, onSelect }) => {
    const dispatch = useDispatch();
    const session = useSelector((state) => state.chat.entities.sessions[sessionId]);

    const {
        name,
        avatar,
        lastMsgType,
        lastUserName,
        lastMsgContent,
        lastMsgTime,
        deliveryMethod,
        unreadMessageCount
    } = session || {};

    const previewText = useMemo(() => {
        let content = '';
        switch (lastMsgType) {
            case MessageType.TEXT_MESSAGE:
                content = lastMsgContent || '';
                break;
            case MessageType.IMAGE_MESSAGE:
                content = '[图片]';
                break;
            case MessageType.VOICE_MESSAGE:
                content = '[语音]';
                break;
            case MessageType.VIDEO_MESSAGE:
                content = '[视频]';
                break;
            case MessageType.FILE_MESSAGE:
                content = '[文件]';
                break;
            case MessageType.VOICE_CALL_MESSAGE:
                content = '[语音通话]';
                break;
            case MessageType.VIDEO_CALL_MESSAGE:
                content = '[视频通话]';
                break;
            default:
                content = lastMsgContent || '';
                break;
        }
        if (content && deliveryMethod === DeliveryMethod.GROUP && lastUserName) {
            return `${lastUserName}: ${content}`;
        }
        return content || '暂无消息';
    }, [lastMsgType, lastMsgContent, deliveryMethod, lastUserName]);

    const handleDelete = (e) => {
        e?.stopPropagation();
        dispatch(removeSession({ sessionId }));
        deleteUserSessionById(sessionId);
    };

    const isGroup = deliveryMethod === DeliveryMethod.GROUP;

    return (
        <div
            className={`oxygen-session-card ${selected ? 'is-selected' : ''}`}
            onClick={() => onSelect?.(sessionId)}
            role="button"
            tabIndex={0}
            onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                    onSelect?.(sessionId);
                }
            }}
        >
            <div className="oxygen-session-avatar-wrap">
                <SmartAvatar
                    size={44}
                    src={avatar}
                    name={name}
                    seed={sessionId || name}
                    shape="square"
                    className="oxygen-session-avatar"
                />
                {isGroup && (
                    <span className="oxygen-session-group-chip" title="群聊">
                        <TeamOutlined />
                    </span>
                )}
            </div>

            <div className="oxygen-session-body">
                <div className="oxygen-session-top">
                    <span className="oxygen-session-name" title={name}>
                        {name}
                    </span>
                    <span className="oxygen-session-time">{formatChatDate(lastMsgTime)}</span>
                </div>
                <div className="oxygen-session-bottom">
                    <span className="oxygen-session-preview">{previewText}</span>
                    {unreadMessageCount > 0 && (
                        <span className="oxygen-session-unread">
                            {unreadMessageCount > 99 ? '99+' : unreadMessageCount}
                        </span>
                    )}
                </div>
            </div>

            <Popconfirm
                title="删除该会话？"
                okText="删除"
                cancelText="取消"
                placement="right"
                onConfirm={handleDelete}
                onCancel={(e) => e?.stopPropagation()}
            >
                <Tooltip title="删除会话" placement="top">
                    <button
                        type="button"
                        className="oxygen-session-delete-btn"
                        onClick={(e) => e.stopPropagation()}
                        aria-label="删除会话"
                    >
                        <DeleteOutlined />
                    </button>
                </Tooltip>
            </Popconfirm>
        </div>
    );
});

export default UserSessionItem;
