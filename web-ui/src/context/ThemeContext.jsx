import React, { createContext, useCallback, useContext, useEffect, useMemo, useState } from 'react';
import { ConfigProvider, theme as antdTheme } from 'antd';

const STORAGE_KEY = 'oxygen-ui-theme';

const ThemeContext = createContext({
    mode: 'light',
    isDark: false,
    toggleTheme: () => {},
    setThemeMode: () => {}
});

export const ThemeProvider = ({ children }) => {
    const [mode, setMode] = useState(() => {
        try {
            const saved = localStorage.getItem(STORAGE_KEY);
            return saved === 'dark' ? 'dark' : 'light';
        } catch (err) {
            return 'light';
        }
    });

    const isDark = mode === 'dark';

    useEffect(() => {
        document.documentElement.setAttribute('data-theme', mode);
        try {
            localStorage.setItem(STORAGE_KEY, mode);
        } catch (err) {
            // ignore storage errors
        }
    }, [mode]);

    const toggleTheme = useCallback(() => {
        setMode((prev) => (prev === 'dark' ? 'light' : 'dark'));
    }, []);

    const setThemeMode = useCallback((nextMode) => {
        if (nextMode === 'light' || nextMode === 'dark') {
            setMode(nextMode);
        }
    }, []);

    const contextValue = useMemo(
        () => ({ mode, isDark, toggleTheme, setThemeMode }),
        [mode, isDark, toggleTheme, setThemeMode]
    );

    const antdConfig = useMemo(
        () => ({
            algorithm: isDark ? antdTheme.darkAlgorithm : antdTheme.defaultAlgorithm,
            token: {
                colorPrimary: isDark ? '#5E6AD2' : '#2563EB',
                borderRadius: 10,
                colorBgElevated: isDark ? '#192030' : '#FFFFFF',
                colorBorderSecondary: isDark ? 'rgba(255,255,255,0.08)' : 'rgba(15,23,42,0.08)',
                fontFamily:
                    '-apple-system, BlinkMacSystemFont, "PingFang SC", "SF Pro Text", "Inter", "Segoe UI", Roboto, "Microsoft YaHei", sans-serif'
            }
        }),
        [isDark]
    );

    return (
        <ThemeContext.Provider value={contextValue}>
            <ConfigProvider theme={antdConfig}>{children}</ConfigProvider>
        </ThemeContext.Provider>
    );
};

export const useTheme = () => useContext(ThemeContext);

export default ThemeContext;
