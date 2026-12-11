import React from 'react';
import { Tooltip } from 'antd';
import {
    PictureOutlined,
    PlayCircleOutlined,
    FileOutlined,
    AudioOutlined,
    PhoneOutlined,
    VideoCameraOutlined
} from '@ant-design/icons';
import './index.less';
import { CallStatus, MessageType } from '../../enum';
import CachedImage from '../cached-image';

const formatQuotedCallStatus = (meta) => {
    if (!meta?.callStatus) {
        return meta?.durationDesc ? ` · ${meta.durationDesc}` : '';
    }
    switch (meta.callStatus) {
        case CallStatus.COMPLETED:
            return meta.durationDesc ? ` · ${meta.durationDesc}` : ' · 已结束';
        case CallStatus.CANCELLED:
            return ' · 已取消';
        case CallStatus.REFUSED:
            return ' · 已拒接';
        case CallStatus.INTERRUPTED:
            return ' · 通话中断';
        default:
            return '';
    }
};

const MessageQuote = React.memo(({ message, variant = 'bubble-other' }) => {
    const { type, name, content, contentMetadata } = message || {};

    if (!message) {
        return null;
    }

    const isImageWithUrl = type === MessageType.IMAGE_MESSAGE && Boolean(content);
    const isVideoWithThumb =
        type === MessageType.VIDEO_MESSAGE && Boolean(contentMetadata?.thumbnailUrl);
    const thumbSrc = isImageWithUrl
        ? content
        : isVideoWithThumb
          ? contentMetadata.thumbnailUrl
          : null;

    const renderSummary = () => {
        switch (type) {
            case MessageType.TEXT_MESSAGE:
                return (
                    <Tooltip placement="top" title={content}>
                        <div className="ox-quote-text">{content}</div>
                    </Tooltip>
                );
            case MessageType.IMAGE_MESSAGE:
                return (
                    <div className="ox-quote-media-label">
                        <PictureOutlined />
                        <span>图片</span>
                    </div>
                );
            case MessageType.VIDEO_MESSAGE:
                return (
                    <div className="ox-quote-media-label">
                        <PlayCircleOutlined />
                        <span>
                            视频{contentMetadata?.durationDesc ? ` · ${contentMetadata.durationDesc}` : ''}
                        </span>
                    </div>
                );
            case MessageType.VOICE_MESSAGE:
                return (
                    <div className="ox-quote-media-label">
                        <AudioOutlined />
                        <span>语音{contentMetadata?.duration ? ` ${contentMetadata.duration}"` : ''}</span>
                    </div>
                );
            case MessageType.FILE_MESSAGE:
                return (
                    <div className="ox-quote-media-label">
                        <FileOutlined />
                        <span className="ox-quote-filename">
                            {contentMetadata?.name || '文件'}
                        </span>
                    </div>
                );
            case MessageType.VOICE_CALL_MESSAGE:
                return (
                    <div className="ox-quote-media-label">
                        <PhoneOutlined />
                        <span>语音通话{formatQuotedCallStatus(contentMetadata)}</span>
                    </div>
                );
            case MessageType.VIDEO_CALL_MESSAGE:
                return (
                    <div className="ox-quote-media-label">
                        <VideoCameraOutlined />
                        <span>视频通话{formatQuotedCallStatus(contentMetadata)}</span>
                    </div>
                );
            default:
                return <div className="ox-quote-text">[消息]</div>;
        }
    };

    return (
        <div className={`ox-quote ox-quote--${variant}`}>
            <span className="ox-quote-bar" aria-hidden="true" />
            {thumbSrc && (
                <div className="ox-quote-thumb">
                    <CachedImage
                        src={thumbSrc}
                        width="100%"
                        height="100%"
                        compact
                        preview={false}
                    />
                    {isVideoWithThumb && <PlayCircleOutlined className="ox-quote-thumb-play" />}
                </div>
            )}
            <div className="ox-quote-body">
                <div className="ox-quote-author">
                    {variant === 'composer' ? `回复 ${name || '消息'}` : name || '消息'}
                </div>
                {renderSummary()}
            </div>
        </div>
    );
});

export default MessageQuote;
