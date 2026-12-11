import React, { useEffect, useMemo, useState } from 'react';
import {
    getAvatarGradient,
    getAvatarInitial,
    getCachedMedia,
    loadMedia,
    markMediaError
} from '../../utils/mediaCache';
import './index.less';

/**
 * 智能头像组件：
 * 1. 内置全局内存缓存（已加载头像滚动重挂载 0ms 瞬时展示，无重复网络请求）
 * 2. 失败 URL 负缓存（无法加载的头像不会随滚动反复重试闪烁）
 * 3. 加载失败或无头像时优雅展示名称首字 + 稳定渐变占位底
 */
const SmartAvatar = React.memo(
    ({
        src,
        name,
        seed,
        size = 38,
        shape = 'square',
        fallbackText = '?',
        className = '',
        style,
        onClick
    }) => {
        const normalizedSrc = typeof src === 'string' ? src.trim() : '';

        const [mediaState, setMediaState] = useState(() => {
            if (!normalizedSrc) {
                return { status: 'error', resolvedSrc: null, fromCache: true };
            }
            const cached = getCachedMedia(normalizedSrc, 'avatar');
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
            const cached = getCachedMedia(normalizedSrc, 'avatar');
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
            loadMedia(normalizedSrc, 'avatar').then((res) => {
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
        }, [normalizedSrc]);

        const initial = useMemo(
            () => getAvatarInitial(name, fallbackText),
            [name, fallbackText]
        );
        const gradient = useMemo(
            () => getAvatarGradient(seed || name || initial),
            [seed, name, initial]
        );

        const numericSize = typeof size === 'number' ? size : 38;
        const borderRadius =
            shape === 'circle' ? '50%' : `${Math.max(8, Math.round(numericSize * 0.28))}px`;
        const fontSize = Math.max(12, Math.round(numericSize * 0.42));

        const showImage = mediaState.status === 'loaded' && Boolean(mediaState.resolvedSrc);

        const handleImgError = () => {
            markMediaError(normalizedSrc, 'avatar');
            setMediaState({ status: 'error', resolvedSrc: null, fromCache: true });
        };

        return (
            <span
                className={`ox-smart-avatar ${shape === 'circle' ? 'is-circle' : 'is-square'} ${className}`}
                style={{
                    width: numericSize,
                    height: numericSize,
                    minWidth: numericSize,
                    minHeight: numericSize,
                    borderRadius,
                    background: showImage ? 'var(--ox-bg-pill)' : gradient,
                    fontSize,
                    ...style
                }}
                onClick={onClick}
                aria-label={name || '头像'}
            >
                {showImage ? (
                    <img
                        src={mediaState.resolvedSrc}
                        alt={name || ''}
                        draggable={false}
                        className={`ox-smart-avatar-img ${mediaState.fromCache ? 'is-instant' : ''}`}
                        onError={handleImgError}
                    />
                ) : (
                    <span className="ox-smart-avatar-initial">{initial}</span>
                )}
            </span>
        );
    }
);

export default SmartAvatar;
