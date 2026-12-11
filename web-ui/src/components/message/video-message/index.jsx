import React, { useEffect, useMemo, useState } from 'react';
import './index.less';
import { Modal, Image as AntdImage } from "antd";
import { MessageStatus } from '../../../enum';
import VideoPlay from '../../../components/VideoPlay';
import videoPlayIcon from '../../../assets/img/video-play-48.png';

const defaultMaxHeight = 200;
const defaultPlayIconMaxHeight = 48;

const VideoMessage = React.memo(({ content, status, contentMetadata, maxHeight = defaultMaxHeight }) => {
    const { width, height, mediaType, thumbnailUrl, durationDesc } = contentMetadata || {};
    const [videoOpen, setVideoOpen] = useState(false);
    const [videoOption, setVideoOption] = useState(null);

    useEffect(() => {
        const videoJsOptions = {
            autoplay: true,
            controls: true,
            responsive: true,
            fluid: true,
            sources: [{
                src: content,
                type: mediaType
            }]
        };
        setVideoOption(videoJsOptions);
    }, [content, mediaType]);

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
                    backgroundColor: status === MessageStatus.PENDING ? '#000000' : '#1f1f1f',
                    width: measure.width,
                    height: measure.height,
                    borderRadius: maxHeight >= defaultMaxHeight ? '6px' : '1px'
                }}
                onClick={videoPlay}
            >
                {thumbnailUrl && (
                    <AntdImage
                        className="video-message"
                        style={{
                            width: measure.width,
                            height: measure.height,
                            objectFit: 'cover',
                            display: 'block'
                        }}
                        width={measure.width}
                        height={measure.height}
                        preview={false}
                        src={thumbnailUrl}
                    />
                )}
                <div className="video-gradient" />
                {((status && status !== MessageStatus.PENDING) || !status) && (
                    <div className="video-icon">
                        <img height={measure.playIconMaxHeight} src={videoPlayIcon} alt="icon" />
                    </div>
                )}
                {maxHeight >= defaultMaxHeight && durationDesc && (
                    <div className="video-duration">
                        <label>{durationDesc}</label>
                    </div>
                )}
            </div>
            <Modal
                className="video-pay-modal"
                centered
                destroyOnClose={true}
                maskClosable={false}
                width={400}
                open={videoOpen}
                onCancel={videoClose}
                footer={null}
            >
                <div>
                    <VideoPlay options={videoOption} />
                </div>
            </Modal>
        </>
    );
});

export default VideoMessage;
