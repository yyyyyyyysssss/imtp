import React, { useEffect, useState } from 'react';
import { Image as AntdImage } from 'antd';
import { PictureOutlined } from '@ant-design/icons';
import { getCachedMedia, loadMedia, markMediaError } from '../../utils/mediaCache';
import './index.less';

/**
 * 内存缓存图片组件：
 * 1. 接入 mediaCache（Blob ObjectURL + 失败负缓存），虚拟列表滚动重挂载 0ms 瞬时呈现、不重复请求
 * 2. 仅在用户点击预览时按需挂载 Antd Image 预览弹层，避免列表滚动反复初始化 rc-image
 */
const CachedImage = React.memo(
    ({
        src,
        alt = '',
        width,
        height,
        preview = false,
        pool = 'media',
        className = '',
        imgClassName = '',
        style,
        imgStyle,
        fallbackText = '图片加载失败',
        compact = false
    }) => {
        const normalizedSrc = typeof src === 'string' ? src.trim() : '';
        const [previewOpen, setPreviewOpen] = useState(false);

        const [mediaState, setMediaState] = useState(() => {
            if (!normalizedSrc) {
                return { status: 'error', resolvedSrc: null, fromCache: true };
            }
            const cached = getCachedMedia(normalizedSrc, pool);
            if (cached && (cached.status === 'loaded' || cached.status === 'error')) {
                return {
                    status: cached.status,
                    resolvedSrc: cached.resolvedSrc,
                    fromCache: true
                };
            }
            return { status: 'loading', resolvedSrc: null, fromCache: false };
        });

        useEffect(() => {
            if (!normalizedSrc) {
                setMediaState({ status: 'error', resolvedSrc: null, fromCache: true });
                return undefined;
            }
            const cached = getCachedMedia(normalizedSrc, pool);
            if (cached && (cached.status === 'loaded' || cached.status === 'error')) {
                setMediaState({
                    status: cached.status,
                    resolvedSrc: cached.resolvedSrc,
                    fromCache: true
                });
                return undefined;
            }

            let cancelled = false;
            setMediaState({ status: 'loading', resolvedSrc: null, fromCache: false });
            loadMedia(normalizedSrc, pool).then((res) => {
                if (cancelled) {
                    return;
                }
                setMediaState({
                    status: res.status,
                    resolvedSrc: res.resolvedSrc,
                    fromCache: false
                });
            });

            return () => {
                cancelled = true;
            };
        }, [normalizedSrc, pool]);

        const handleError = () => {
            markMediaError(normalizedSrc, pool);
            setMediaState({ status: 'error', resolvedSrc: null, fromCache: true });
        };

        const canPreview = preview && mediaState.status === 'loaded' && Boolean(mediaState.resolvedSrc);

        const handleClick = () => {
            if (canPreview) {
                setPreviewOpen(true);
            }
        };

        return (
            <div
                className={`ox-cached-image ${canPreview ? 'is-clickable' : ''} ${className}`}
                style={{ width, height, ...style }}
                onClick={canPreview ? handleClick : undefined}
            >
                {mediaState.status === 'loaded' && mediaState.resolvedSrc && (
                    <img
                        src={mediaState.resolvedSrc}
                        alt={alt}
                        draggable={false}
                        className={`ox-cached-image-el ${mediaState.fromCache ? 'is-instant' : ''} ${imgClassName}`}
                        style={{ width, height, ...imgStyle }}
                        onError={handleError}
                    />
                )}

                {mediaState.status === 'loading' && (
                    <div className="ox-cached-image-skeleton" aria-hidden="true" />
                )}

                {mediaState.status === 'error' && (
                    <div className={`ox-cached-image-fallback ${compact ? 'is-compact' : ''}`}>
                        <PictureOutlined className="ox-cached-image-fallback-icon" />
                        {!compact && <span>{fallbackText}</span>}
                    </div>
                )}

                {previewOpen && canPreview && (
                    <div style={{ display: 'none' }}>
                        <AntdImage
                            src={mediaState.resolvedSrc}
                            preview={{
                                visible: previewOpen,
                                src: mediaState.resolvedSrc,
                                onVisibleChange: (vis) => setPreviewOpen(vis)
                            }}
                        />
                    </div>
                )}
            </div>
        );
    }
);

export default CachedImage;
