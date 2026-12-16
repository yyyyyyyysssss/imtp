import { Navigate, useSearchParams } from 'react-router-dom';
import React, { useEffect, useState } from 'react';
import { saveUserId } from '../utils/authSession';
import { tokenValid } from '../api/ApiService';
import LoggingIn from '../components/logging-in';

const AuthenticatedProvider = ({ children }) => {
    const [loginFlag, setLoginFlag] = useState(null);

    //路由参数
    const [params] = useSearchParams();
    useEffect(() => {
        const checkLogin = async () => {
            let loginIn = false;
            try {
                const valid = await tokenValid();
                if (valid && valid.active) {
                    saveUserId(valid.subject);
                    loginIn = true;
                }
            } catch (err) {
                loginIn = false;
            }
            setLoginFlag(loginIn);
            // oauth授权码登录跳转（浏览器自动携带 HttpOnly Cookie）
            if (params.get('target') && loginIn) {
                window.location.href = params.get('target');
            }
        };
        checkLogin();
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, []);

    if (loginFlag === null) {
        if (window.electronAPI) {
            return <LoggingIn />;
        }
        return <></>;
    }
    if (loginFlag === true) {
        if (window.electronAPI) {
            window.electronAPI.loginSuccess();
            return;
        }
    }
    //已登录情况下且不是oauth2回调的访问直接跳转主页
    return (!params.get('code') && loginFlag === true) ? <Navigate to='/home' replace={true} /> : children;
};

export default AuthenticatedProvider;
