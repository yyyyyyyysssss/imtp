import React, { useMemo } from 'react';
import './index.less';
import { MessageStatus } from '../../../enum';
import CachedImage from '../../cached-image';

const DEFAULT_MAX_WIDTH = 220;
const DEFAULT_MAX_HEIGHT = 200;
const FALLBACK_WIDTH = 160;
const FALLBACK_HEIGHT = 120;
const MIN_DIMENSION = 48;

const calcImageDimensions = (width, height, maxWidth, maxHeight) => {
    const w = Number(width);
    const h = Number(height);
    if (!Number.isFinite(w) || !Number.isFinite(h) || w <= 0 || h <= 0) {
        return { width: FALLBACK_WIDTH, height: FALLBACK_HEIGHT };
    }
    const scale = Math.min(maxWidth / w, maxHeight / h, 1);
    return {
        width: Math.max(MIN_DIMENSION, Math.round(w * scale)),
        height: Math.max(MIN_DIMENSION, Math.round(h * scale))
    };
};

const ImageMessage = React.memo(
    ({
        content,
        contentMetadata,
        status,
        maxHeight = DEFAULT_MAX_HEIGHT,
        maxWidth = DEFAULT_MAX_WIDTH
    }) => {
        const box = useMemo(
            () => calcImageDimensions(contentMetadata?.width, contentMetadata?.height, maxWidth, maxHeight),
            [contentMetadata?.width, contentMetadata?.height, maxWidth, maxHeight]
        );

        const isPending = status === MessageStatus.PENDING;

        return (
            <div
                className="image-message-box"
                style={{
                    width: box.width,
                    height: box.height
                }}
            >
                <CachedImage
                    className="image-message"
                    width={box.width}
                    height={box.height}
                    preview={!isPending}
                    src={content}
                    imgStyle={{
                        filter: isPending ? 'blur(5px)' : 'none',
                        objectFit: 'cover',
                        display: 'block'
                    }}
                />
            </div>
        );
    }
);

export default ImageMessage;
