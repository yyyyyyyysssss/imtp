import React, { useMemo, useState } from 'react';
import { Image, Modal, Tooltip } from 'antd';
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
import VideoPlay from '../VideoPlay';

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

const MessageQuote = React.memo(({ message, variant = 'bubble-other', onJump }) => {
    const { type, name, content, contentMetadata } = message || {};
    const [imagePreviewOpen, setImagePreviewOpen] = useState(false);
    const [videoPreviewOpen, setVideoPreviewOpen] = useState(false);

    const videoOption = useMemo(
        () => ({
            autoplay: true,
            controls: true,
            responsive: true,
            fluid: true,
            sources: [
                {
                    src: content,
                    type: contentMetadata?.mediaType || 'video/mp4'
                }
            ]
        }),
        [content, contentMetadata?.mediaType]
    );

    if (!message) {
        return null;
    }

    const isComposer = variant === 'composer';
    const isImageWithUrl = type === MessageType.IMAGE_MESSAGE && Boolean(content);
    const isVideo = type === MessageType.VIDEO_MESSAGE;
    const isVideoWithUrl = isVideo && Boolean(content);
    const thumbSrc = isImageWithUrl
        ? content
        : isVideo && contentMetadata?.thumbnailUrl
          ? contentMetadata.thumbnailUrl
          : null;
    const showThumbBox = isImageWithUrl || isVideo;
    const canPreviewMedia = !isComposer && (isImageWithUrl || isVideoWithUrl);
    const canJump = !isComposer && typeof onJump === 'function';

    const handleThumbClick = (e) => {
        if (!canPreviewMedia) {
            return;
        }
        e.stopPropagation();
        if (isImageWithUrl) {
            setImagePreviewOpen(true);
        } else if (isVideoWithUrl) {
            setVideoPreviewOpen(true);
        }
    };

    const handleQuoteClick = () => {
        if (canJump) {
            onJump(message);
        }
    };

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
                        <span>{canPreviewMedia ? '图片 · 点击缩略图查看' : '图片'}</span>
                    </div>
                );
            case MessageType.VIDEO_MESSAGE:
                return (
                    <div className="ox-quote-media-label">
                        <PlayCircleOutlined />
                        <span>
                            视频{contentMetadata?.durationDesc ? ` · ${contentMetadata.durationDesc}` : ''}
                            {canPreviewMedia ? ' · 点击播放' : ''}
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
        <>
            <div
                className={`ox-quote ox-quote--${variant} ${canJump ? 'ox-quote--clickable' : ''}`}
                onClick={handleQuoteClick}
                title={canJump ? '点击定位到原消息' : undefined}
            >
                <span className="ox-quote-bar" aria-hidden="true" />
                {showThumbBox && (
                    <div
                        className={`ox-quote-thumb ${canPreviewMedia ? 'ox-quote-thumb--clickable' : ''}`}
                        onClick={handleThumbClick}
                        title={canPreviewMedia ? (isImageWithUrl ? '点击查看大图' : '点击播放视频') : undefined}
                    >
                        {thumbSrc && (
                            <CachedImage
                                src={thumbSrc}
                                width="100%"
                                height="100%"
                                compact
                                preview={false}
                            />
                        )}
                        {isVideo && <PlayCircleOutlined className="ox-quote-thumb-play" />}
                    </div>
                )}
                <div className="ox-quote-body">
                    <div className="ox-quote-author">
                        {isComposer ? `回复 ${name || '消息'}` : name || '消息'}
                    </div>
                    {renderSummary()}
                </div>
            </div>

            {isImageWithUrl && imagePreviewOpen && (
                <div style={{ display: 'none' }}>
                    <Image
                        src={content}
                        preview={{
                            visible: imagePreviewOpen,
                            src: content,
                            onVisibleChange: (vis) => setImagePreviewOpen(vis)
                        }}
                    />
                </div>
            )}

            {isVideoWithUrl && videoPreviewOpen && (
                <Modal
                    className="video-pay-modal"
                    centered
                    destroyOnClose={true}
                    maskClosable={true}
                    width={460}
                    open={videoPreviewOpen}
                    onCancel={() => setVideoPreviewOpen(false)}
                    footer={null}
                >
                    <div>
                        <VideoPlay options={videoOption} />
                    </div>
                </Modal>
            )}
        </>
    );
});

export default MessageQuote;
