import React from 'react';
import { Tooltip } from 'antd';
import {
    PhoneOutlined,
    VideoCameraOutlined,
    DisconnectOutlined,
    CloseCircleOutlined
} from '@ant-design/icons';
import { CallStatus, CallType } from '../../../enum';
import './index.less';

export const getCallStatusMeta = (callStatus, self, durationDesc, callType = CallType.VOICE) => {
    const typeLabel = callType === CallType.VIDEO ? '视频通话' : '语音通话';

    switch (callStatus) {
        case CallStatus.COMPLETED:
            return {
                title: durationDesc ? `通话时长 ${durationDesc}` : '通话已结束',
                subtitle: typeLabel,
                tone: 'completed'
            };
        case CallStatus.CANCELLED:
            return {
                title: self ? '已取消' : '对方已取消',
                subtitle: typeLabel,
                tone: 'cancelled'
            };
        case CallStatus.REFUSED:
            return {
                title: self ? '对方已拒接' : '已拒接',
                subtitle: typeLabel,
                tone: 'refused'
            };
        case CallStatus.INTERRUPTED:
            return {
                title: '通话中断',
                subtitle: typeLabel,
                tone: 'interrupted'
            };
        default:
            return {
                title: typeLabel,
                subtitle: '',
                tone: 'completed'
            };
    }
};

const CallMessageBubble = React.memo(
    ({ callType = CallType.VOICE, callStatus, self, durationDesc, onRedial }) => {
        const isVideo = callType === CallType.VIDEO;
        const meta = getCallStatusMeta(callStatus, self, durationDesc, callType);

        const renderIcon = () => {
            if (meta.tone === 'interrupted') {
                return <DisconnectOutlined />;
            }
            if (meta.tone === 'refused') {
                return <CloseCircleOutlined />;
            }
            return isVideo ? <VideoCameraOutlined /> : <PhoneOutlined />;
        };

        const bubble = (
            <div
                className={`ox-call-msg ${self ? 'is-self' : 'is-other'} is-${meta.tone} ${onRedial ? 'is-clickable' : ''}`}
                onClick={onRedial}
                role={onRedial ? 'button' : undefined}
                tabIndex={onRedial ? 0 : undefined}
                onKeyDown={
                    onRedial
                        ? (e) => {
                              if (e.key === 'Enter' || e.key === ' ') {
                                  e.preventDefault();
                                  onRedial();
                              }
                          }
                        : undefined
                }
            >
                <span className="ox-call-msg-badge" aria-hidden="true">
                    {renderIcon()}
                </span>
                <div className="ox-call-msg-body">
                    <span className="ox-call-msg-title">{meta.title}</span>
                    {meta.subtitle && <span className="ox-call-msg-sub">{meta.subtitle}</span>}
                </div>
            </div>
        );

        if (onRedial) {
            return (
                <Tooltip title={isVideo ? '点击再次发起视频通话' : '点击再次发起语音通话'} placement="top">
                    {bubble}
                </Tooltip>
            );
        }

        return bubble;
    }
);

export default CallMessageBubble;
