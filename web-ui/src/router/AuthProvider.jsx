import { Navigate } from 'react-router-dom';
import { tokenValid } from '../api/ApiService';
import httpWrapper from '../api/axiosWrapper';
import { useEffect, useState } from 'react';
import { clearSession, saveSession, saveUserId } from '../utils/authSession';

const AuthProvider = ({ children }) => {
    const [loginFlag, setLoginFlag] = useState(null);

    useEffect(() => {
        const checkLogin = async () => {
            try {
                const valid = await tokenValid();
                if (valid && valid.active) {
                    saveUserId(valid.subject);
                    setLoginFlag(true);
                    return;
                }
            } catch (err) {
                // fallback to refresh attempt
            }
            // accessToken 缺失或过期时尝试通过 HttpOnly refreshToken Cookie 无感续期
            try {
                const res = await httpWrapper.get('/refreshToken');
                const refreshed = res?.data;
                if (refreshed && refreshed.userId) {
                    saveSession(refreshed);
                    setLoginFlag(true);
                    return;
                }
            } catch (err) {
                // refresh failed
            }
            clearSession();
            setLoginFlag(false);
        };
        checkLogin();
    }, []);

    if (loginFlag === null) {
        return <></>;
    }
    if (loginFlag === false) {
        return <Navigate to='/login' replace={true} />;
    }
    return children;
};

export default AuthProvider;
