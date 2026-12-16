import axios from "axios";
import { message } from "antd";
import router from '../router/router';
import env from "../env";
import { clearSession, getUserId, saveSession } from "../utils/authSession";

const httpWrapper = axios.create({
    baseURL: env.apiUrl,
    timeout: 60000,
    withCredentials: true
});

let refreshPromise = null;

const requestRefreshToken = () => {
    if (!refreshPromise) {
        refreshPromise = httpWrapper
            .get('/refreshToken')
            .then((res) => {
                if (res && res.data) {
                    saveSession(res.data);
                }
                return res;
            })
            .finally(() => {
                refreshPromise = null;
            });
    }
    return refreshPromise;
};

httpWrapper.interceptors.request.use(
    (req) => {
        const path = req.url || '';
        //用户id路径参数解析（不依赖明文 JWT，直接读取当前用户 ID）
        if (path.includes("{userId}")) {
            const userId = getUserId();
            if (userId) {
                req.url = path.replaceAll("{userId}", userId);
            }
        }
        return req;
    },
    (error) => {
        return Promise.reject(error);
    }
);

httpWrapper.interceptors.response.use(
    (res) => {
        if (res.status < 200 || res.status > 300) {
            message.error(res.msg);
            return Promise.reject(new Error(res.msg) || 'Unknown Error');
        } else {
            return res.data;
        }
    },
    async (error) => {
        if (!error.response) {
            message.error(error.message || '网络错误');
            return Promise.reject(error);
        }
        const { status, message: errorMessage } = error.response;
        const originalRequest = error.config || {};
        switch (status) {
            case 401: {
                const url = originalRequest.url || '';
                const isAuthEndpoint = url.includes('/login') || url.includes('/refreshToken') || url.includes('/logout');
                if (!isAuthEndpoint && !originalRequest._retry) {
                    originalRequest._retry = true;
                    try {
                        await requestRefreshToken();
                        return httpWrapper(originalRequest);
                    } catch (refreshError) {
                        clearSession();
                        if (window.electronAPI) {
                            window.electronAPI.logout();
                        }
                        router.navigate('/login');
                        return Promise.reject(refreshError);
                    }
                }
                if (!url.includes('/login') && !url.includes('/refreshToken')) {
                    clearSession();
                    if (window.electronAPI) {
                        window.electronAPI.logout();
                    }
                    return router.navigate('/login');
                }
                break;
            }
            case 403:
                message.error("未经授权的访问");
                break;
            case 500:
                message.error('服务器内部错误');
                break;
            default:
                message.error(errorMessage || '未知错误');
        }
        return Promise.reject(error);
    }
);

export default httpWrapper;
