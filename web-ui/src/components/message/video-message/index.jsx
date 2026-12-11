import React, { useMemo, useState } from 'react';
import './index.less';
import { Modal } from 'antd';
import { MessageStatus } from '../../../enum';
import VideoPlay from '../../../components/VideoPlay';
import CachedImage from '../../cached-image';
import videoPlayIcon from '../../../assets/img/video-play-48.png';

const defaultMaxHeight = 200;
const defaultPlayIconMaxHeight = 48;

const VideoMessage = React.memo(({ content, status, contentMetadata, maxHeight = defaultMaxHeight }) => {
    const { width, height, mediaType, thumbnailUrl, durationDesc } = contentMetadata || {};
    const [videoOpen, setVideoOpen] = useState(false);

    const videoOption = useMemo(
        () => ({
            autoplay: true,
            controls: true,
            responsive: true,
            fluid: true,
            sources: [
                {
                    src: content,
                    type: mediaType
                }
            ]
        }),
        [content, mediaType]
    );

    const measure = useMemo(() => {
        const w = Number(width);
        const h = Number(height);
        const playIconMaxHeight = defaultPlayIconMaxHeight / (defaultMaxHeight / maxHeight);
        if (!Number.isFinite(w) || !Number.isFinite(h) || w <= 0 || h <= 0) {
            return {
                width: Math.round(maxHeight * 1.33),
                height: maxHeight,
                playIconMaxHeight
            };
        }
        const maxWidth = w > h ? maxHeight * 1.618 : maxHeight * 0.618;
        const scale = Math.min(maxWidth / w, maxHeight / h);
        return {
            width: Math.round(w * scale),
            height: Math.round(h * scale),
            playIconMaxHeight
        };
    }, [maxHeight, width, height]);

    const videoPlay = () => {
        if (status === MessageStatus.PENDING) {
            return;
        }
        setVideoOpen(true);
    };

    const videoClose = () => {
        setVideoOpen(false);
    };

    return (
        <>
            <div
                className="video-div"
                style={{
                    backgroundColor: status === MessageStatus.PENDING ? '#000000' : '#141923',
                    width: measure.width,
                    height: measure.height,
                    borderRadius: maxHeight >= defaultMaxHeight ? '10px' : '4px'
                }}
                onClick={videoPlay}
            >
                {thumbnailUrl && (
                    <CachedImage
                        className="video-message"
                        width={measure.width}
                        height={measure.height}
                        preview={false}
                        src={thumbnailUrl}
                        compact
                        imgStyle={{
                            objectFit: 'cover',
                            display: 'block'
                        }}
                    />
                )}
                <div className="video-gradient" />
                {((status && status !== MessageStatus.PENDING) || !status) && (
                    <div className="video-icon">
                        <img height={measure.playIconMaxHeight} src={videoPlayIcon} alt="播放视频" draggable={false} />
                    </div>
                )}
                {maxHeight >= defaultMaxHeight && durationDesc && (
                    <div className="video-duration">
                        <label>{durationDesc}</label>
                    </div>
                )}
            </div>
            {videoOpen && (
                <Modal
                    className="video-pay-modal"
                    centered
                    destroyOnClose={true}
                    maskClosable={false}
                    width={460}
                    open={videoOpen}
                    onCancel={videoClose}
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

export default VideoMessage;
