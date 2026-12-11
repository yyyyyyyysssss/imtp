// 全局头像与媒体资源内存缓存（LRU + 失败负缓存 + 并发去重）
// 避免 react-virtuoso 虚拟滚动卸载/重挂载时重复发起网络请求或触发图像闪烁

const POOL_LIMITS = {
    avatar: 250,
    media: 150
};

const MAX_BLOB_BYTES = 15 * 1024 * 1024; // 15MB 上限，超大图降级为 Image 预加载

const pools = {
    avatar: new Map(),
    media: new Map()
};

const AVATAR_GRADIENTS = [
    'linear-gradient(135deg, #3B82F6 0%, #2563EB 100%)', // Oxygen Blue
    'linear-gradient(135deg, #6366F1 0%, #4F46E5 100%)', // Deep Indigo
    'linear-gradient(135deg, #0EA5E9 0%, #0284C7 100%)', // Sky Cyan
    'linear-gradient(135deg, #10B981 0%, #059669 100%)', // Emerald
    'linear-gradient(135deg, #F59E0B 0%, #D97706 100%)', // Warm Amber
    'linear-gradient(135deg, #EC4899 0%, #DB2777 100%)', // Rose
    'linear-gradient(135deg, #8B5CF6 0%, #7C3AED 100%)', // Violet
    'linear-gradient(135deg, #14B8A6 0%, #0D9488 100%)'  // Teal
];

const getPool = (poolName) => pools[poolName] || pools.media;

const touchEntry = (pool, key, entry) => {
    pool.delete(key);
    pool.set(key, entry);
};

const evictIfNeeded = (poolName) => {
    const pool = getPool(poolName);
    const limit = POOL_LIMITS[poolName] || 150;
    while (pool.size > limit) {
        const oldestKey = pool.keys().next().value;
        if (oldestKey === undefined) {
            break;
        }
        const oldest = pool.get(oldestKey);
        pool.delete(oldestKey);
        if (oldest?.isObjectUrl && oldest?.resolvedSrc) {
            try {
                URL.revokeObjectURL(oldest.resolvedSrc);
            } catch (e) {
                // ignore
            }
        }
    }
};

const isLocalUrl = (url) => {
    return typeof url === 'string' && (url.startsWith('blob:') || url.startsWith('data:'));
};

const preloadWithImage = (url) => {
    return new Promise((resolve) => {
        const img = new Image();
        img.decoding = 'async';
        img.onload = () => {
            if (typeof img.decode === 'function') {
                img.decode()
                    .catch(() => {})
                    .finally(() => resolve({ ok: true, img }));
            } else {
                resolve({ ok: true, img });
            }
        };
        img.onerror = () => {
            resolve({ ok: false, img: null });
        };
        img.src = url;
    });
};

/**
 * 同步读取缓存状态，供组件首次渲染直接命中，避免任何闪烁或多余 effect
 */
export const getCachedMedia = (url, poolName = 'media') => {
    if (!url || typeof url !== 'string') {
        return { status: 'error', resolvedSrc: null, img: null, isObjectUrl: false };
    }
    if (isLocalUrl(url)) {
        return { status: 'loaded', resolvedSrc: url, img: null, isObjectUrl: false };
    }
    const pool = getPool(poolName);
    const entry = pool.get(url);
    if (!entry) {
        return null;
    }
    touchEntry(pool, url, entry);
    return entry;
};

/**
 * 异步加载并缓存图片/头像（并发去重 + Blob ObjectURL 缓存 + 非 CORS 自动降级）
 */
export const loadMedia = (url, poolName = 'media') => {
    if (!url || typeof url !== 'string') {
        return Promise.resolve({ status: 'error', resolvedSrc: null, img: null, isObjectUrl: false });
    }
    if (isLocalUrl(url)) {
        return Promise.resolve({ status: 'loaded', resolvedSrc: url, img: null, isObjectUrl: false });
    }

    const pool = getPool(poolName);
    const existing = pool.get(url);
    if (existing) {
        touchEntry(pool, url, existing);
        if (existing.status === 'loaded' || existing.status === 'error') {
            return Promise.resolve(existing);
        }
        if (existing.promise) {
            return existing.promise;
        }
    }

    const entry = {
        status: 'loading',
        resolvedSrc: null,
        img: null,
        isObjectUrl: false,
        promise: null
    };

    const task = (async () => {
        try {
            // 优先通过 fetch 获取 Blob 并生成本地 ObjectURL，彻底杜绝虚拟列表重挂载时的网络重复请求
            const response = await fetch(url, { mode: 'cors', credentials: 'omit' });
            if (response.ok) {
                const contentType = response.headers.get('content-type') || '';
                if (!contentType || contentType.startsWith('image/') || contentType.includes('octet-stream')) {
                    const blob = await response.blob();
                    if (blob.size > 0 && blob.size <= MAX_BLOB_BYTES) {
                        const objectUrl = URL.createObjectURL(blob);
                        const decoded = await preloadWithImage(objectUrl);
                        if (decoded.ok) {
                            entry.status = 'loaded';
                            entry.resolvedSrc = objectUrl;
                            entry.img = decoded.img;
                            entry.isObjectUrl = true;
                            entry.promise = null;
                            evictIfNeeded(poolName);
                            return entry;
                        }
                        URL.revokeObjectURL(objectUrl);
                        entry.status = 'error';
                        entry.promise = null;
                        return entry;
                    }
                }
            } else if (response.status === 404 || response.status === 410) {
                // 资源明确不存在，直接写入失败负缓存
                entry.status = 'error';
                entry.promise = null;
                return entry;
            }
        } catch (err) {
            // 跨域未开 CORS 等情况，降级到原生 Image 预加载
        }

        const fallback = await preloadWithImage(url);
        if (fallback.ok) {
            entry.status = 'loaded';
            entry.resolvedSrc = url;
            entry.img = fallback.img;
            entry.isObjectUrl = false;
        } else {
            entry.status = 'error';
            entry.resolvedSrc = null;
            entry.img = null;
            entry.isObjectUrl = false;
        }
        entry.promise = null;
        evictIfNeeded(poolName);
        return entry;
    })();

    entry.promise = task;
    pool.set(url, entry);
    evictIfNeeded(poolName);
    return task;
};

/**
 * 当 <img> 渲染时意外触发 onError，立即记入失败负缓存防止后续滚动反复重试
 */
export const markMediaError = (url, poolName = 'media') => {
    if (!url || typeof url !== 'string' || isLocalUrl(url)) {
        return;
    }
    const pool = getPool(poolName);
    const existing = pool.get(url);
    if (existing?.isObjectUrl && existing?.resolvedSrc) {
        try {
            URL.revokeObjectURL(existing.resolvedSrc);
        } catch (e) {
            // ignore
        }
    }
    pool.set(url, {
        status: 'error',
        resolvedSrc: null,
        img: null,
        isObjectUrl: false,
        promise: null
    });
    evictIfNeeded(poolName);
};

/**
 * 提取头像占位首字（去除空白，英文转大写）
 */
export const getAvatarInitial = (name, fallback = '?') => {
    const cleaned = String(name || '').trim();
    if (!cleaned) {
        return fallback;
    }
    const firstChar = Array.from(cleaned)[0] || fallback;
    return firstChar.toUpperCase();
};

/**
 * 根据名称/ID 稳定映射主题和谐渐变色，避免同一用户每次渲染变色
 */
export const getAvatarGradient = (seed) => {
    const str = String(seed || 'oxygen');
    let hash = 0;
    for (let i = 0; i < str.length; i += 1) {
        hash = (hash * 31 + str.charCodeAt(i)) | 0;
    }
    const idx = Math.abs(hash) % AVATAR_GRADIENTS.length;
    return AVATAR_GRADIENTS[idx];
};
