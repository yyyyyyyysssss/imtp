import Cookies from 'js-cookie';

const USER_ID_STORAGE_KEY = 'oxygen_user_id';
let currentUserId = null;

export const saveUserId = (userId) => {
    if (userId !== null && userId !== undefined && String(userId).trim() !== '') {
        currentUserId = String(userId);
        try {
            sessionStorage.setItem(USER_ID_STORAGE_KEY, currentUserId);
        } catch (err) {
            // ignore storage errors
        }
    }
};

export const getUserId = () => {
    if (currentUserId) {
        return currentUserId;
    }
    try {
        const saved = sessionStorage.getItem(USER_ID_STORAGE_KEY);
        if (saved) {
            currentUserId = saved;
            return saved;
        }
    } catch (err) {
        // ignore storage errors
    }
    return null;
};

export const saveSession = (tokenInfo) => {
    if (tokenInfo && tokenInfo.userId !== null && tokenInfo.userId !== undefined) {
        saveUserId(tokenInfo.userId);
    }
};

export const clearSession = () => {
    currentUserId = null;
    try {
        sessionStorage.removeItem(USER_ID_STORAGE_KEY);
        // 清理历史版本可能残留在前端的明文令牌
        localStorage.removeItem('accessToken');
        localStorage.removeItem('refreshToken');
        localStorage.removeItem('rememberMeToken');
    } catch (err) {
        // ignore storage errors
    }
    Cookies.remove('accessToken');
    Cookies.remove('refreshToken');
};
