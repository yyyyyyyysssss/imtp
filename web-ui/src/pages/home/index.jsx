import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Badge, Modal, Tooltip } from 'antd';
import SmartAvatar from '../../components/smart-avatar';
import {
    MessageOutlined,
    UserOutlined,
    TeamOutlined,
    SunOutlined,
    MoonOutlined,
    LogoutOutlined,
    MinusOutlined,
    BorderOutlined,
    SwitcherOutlined,
    CloseOutlined
} from '@ant-design/icons';
import { useDispatch, useSelector } from 'react-redux';
import { useNavigate } from 'react-router-dom';
import Cookies from 'js-cookie';
import { HomeContext, useWebSocket } from '../../context';
import { useTheme } from '../../context/ThemeContext';
import { IMConnectionStatus } from '../../services/imClient';
import { setUserInfo, switchPanel } from '../../redux/slices/chatSlice';
import { fetchUserInfo, logout } from '../../api/ApiService';
import Chat from '../chat';
import Friend from '../friend';
import Group from '../group';
import './index.less';

const CHAT_PANEL = 'CHAT_PANEL';
const FRIEND_PANEL = 'FRIEND_PANEL';
const GROUP_PANEL = 'GROUP_PANEL';

const CONNECTION_META = {
    [IMConnectionStatus.AUTHENTICATED]: {
        cls: 'online',
        label: '实时连接在线'
    },
    [IMConnectionStatus.OPEN]: {
        cls: 'connecting',
        label: '正在鉴权...'
    },
    [IMConnectionStatus.CONNECTING]: {
        cls: 'connecting',
        label: '正在连接服务器...'
    },
    [IMConnectionStatus.CLOSED]: {
        cls: 'offline',
        label: '连接断开，自动重连中...'
    }
};

const Home = () => {
    const dispatch = useDispatch();
    const navigate = useNavigate();
    const { status: wsStatus } = useWebSocket();
    const { isDark, toggleTheme } = useTheme();

    const userInfo = useSelector((state) => state.chat.userInfo) || {};
    const panel = useSelector((state) => state.chat.panel);
    const unreadCount = useSelector((state) => state.chat.unreadCount) || 0;

    const [isMaximized, setIsMaximized] = useState(false);

    const friendRef = useRef();
    const groupRef = useRef();

    useLayoutEffect(() => {
        const fetchData = async () => {
            const info = await fetchUserInfo();
            dispatch(setUserInfo({ userInfo: info }));
        };
        fetchData();
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, []);

    useEffect(() => {
        if (window.electronAPI) {
            window.electronAPI.onResize((value) => {
                setIsMaximized(Boolean(value?.isMaximized));
            });
        }
    }, []);

    const handleSwitchPanel = useCallback(
        (panelKey) => {
            dispatch(switchPanel({ panel: panelKey }));
        },
        [dispatch]
    );

    const findUserInfoByGroup = useCallback((groupId, id) => {
        return groupRef.current?.findUserInfoByGroup(groupId, id);
    }, []);

    const findGroupByGroupId = useCallback((groupId) => {
        return groupRef.current?.findGroupByGroupId(groupId);
    }, []);

    const findUserInfoByFriendId = useCallback((id) => {
        return friendRef.current?.findUserInfoByFriendId(id);
    }, []);

    const handleLogout = useCallback(() => {
        if (window.electronAPI) {
            window.electronAPI.hideWindow();
            return;
        }
        Modal.confirm({
            title: '退出登录',
            content: '确定要退出当前账号吗？',
            centered: true,
            okText: '退出',
            cancelText: '取消',
            onOk: async () => {
                try {
                    await logout();
                } catch (err) {
                    // ignore logout API failure and still clear local session
                } finally {
                    Cookies.remove('accessToken');
                    Cookies.remove('refreshToken');
                    navigate('/login');
                }
            }
        });
    }, [navigate]);

    const handleMinimize = useCallback(() => {
        window.electronAPI?.minimizedWindow();
    }, []);

    const handleMaximizeToggle = useCallback(() => {
        window.electronAPI?.maximizeWindow();
    }, []);

    const homeContextValue = useMemo(
        () => ({
            findUserInfoByGroup,
            findGroupByGroupId,
            findUserInfoByFriendId
        }),
        [findUserInfoByGroup, findGroupByGroupId, findUserInfoByFriendId]
    );

    const connMeta = CONNECTION_META[wsStatus] || CONNECTION_META[IMConnectionStatus.CLOSED];

    return (
        <div className="oxygen-app-shell">
            {/* 左一：极窄图标导航栏 */}
            <aside className="oxygen-nav-rail">
                <div className="oxygen-nav-top">
                    <Tooltip
                        placement="right"
                        title={
                            <div>
                                <div style={{ fontWeight: 600 }}>{userInfo.nickname || 'Oxygen 用户'}</div>
                                <div style={{ fontSize: 12, opacity: 0.85 }}>{connMeta.label}</div>
                            </div>
                        }
                    >
                        <div className="oxygen-user-avatar-wrap">
                            <SmartAvatar
                                size={40}
                                shape="circle"
                                src={userInfo.avatar}
                                name={userInfo.nickname}
                                seed={userInfo.id || userInfo.nickname}
                                fallbackText="O"
                                className="oxygen-user-avatar"
                            />
                            <span className={`oxygen-status-dot oxygen-status-dot--${connMeta.cls}`} />
                        </div>
                    </Tooltip>

                    <nav className="oxygen-nav-items">
                        <Tooltip placement="right" title="消息">
                            <button
                                type="button"
                                className={`oxygen-nav-btn ${panel === CHAT_PANEL ? 'is-active' : ''}`}
                                onClick={() => handleSwitchPanel(CHAT_PANEL)}
                            >
                                <Badge count={unreadCount} size="small" overflowCount={99} offset={[4, -2]}>
                                    <MessageOutlined className="oxygen-nav-icon" />
                                </Badge>
                            </button>
                        </Tooltip>

                        <Tooltip placement="right" title="联系人">
                            <button
                                type="button"
                                className={`oxygen-nav-btn ${panel === FRIEND_PANEL ? 'is-active' : ''}`}
                                onClick={() => handleSwitchPanel(FRIEND_PANEL)}
                            >
                                <UserOutlined className="oxygen-nav-icon" />
                            </button>
                        </Tooltip>

                        <Tooltip placement="right" title="群组">
                            <button
                                type="button"
                                className={`oxygen-nav-btn ${panel === GROUP_PANEL ? 'is-active' : ''}`}
                                onClick={() => handleSwitchPanel(GROUP_PANEL)}
                            >
                                <TeamOutlined className="oxygen-nav-icon" />
                            </button>
                        </Tooltip>
                    </nav>
                </div>

                <div className="oxygen-nav-bottom">
                    <Tooltip placement="right" title={isDark ? '切换到 Oxygen 浅色' : '切换到深空暗黑'}>
                        <button
                            type="button"
                            className="oxygen-nav-btn"
                            onClick={toggleTheme}
                            aria-label="切换主题"
                        >
                            {isDark ? (
                                <SunOutlined className="oxygen-nav-icon" />
                            ) : (
                                <MoonOutlined className="oxygen-nav-icon" />
                            )}
                        </button>
                    </Tooltip>

                    <Tooltip placement="right" title="退出登录">
                        <button
                            type="button"
                            className="oxygen-nav-btn oxygen-nav-btn--danger"
                            onClick={handleLogout}
                            aria-label="退出登录"
                        >
                            <LogoutOutlined className="oxygen-nav-icon" />
                        </button>
                    </Tooltip>
                </div>
            </aside>

            {/* 右侧：主工作区（消息 / 联系人 / 群组） */}
            <main className="oxygen-main-workspace">
                {window.electronAPI && (
                    <div className="oxygen-electron-controls">
                        <button type="button" className="oxygen-win-btn" onClick={handleMinimize}>
                            <MinusOutlined />
                        </button>
                        <button type="button" className="oxygen-win-btn" onClick={handleMaximizeToggle}>
                            {isMaximized ? <SwitcherOutlined /> : <BorderOutlined />}
                        </button>
                        <button
                            type="button"
                            className="oxygen-win-btn oxygen-win-btn--close"
                            onClick={handleLogout}
                        >
                            <CloseOutlined />
                        </button>
                    </div>
                )}

                <HomeContext.Provider value={homeContextValue}>
                    <div
                        className="oxygen-panel-slot"
                        style={{ display: panel === CHAT_PANEL ? 'flex' : 'none' }}
                    >
                        <Chat />
                    </div>
                    <div
                        className="oxygen-panel-slot"
                        style={{ display: panel === FRIEND_PANEL ? 'flex' : 'none' }}
                    >
                        <Friend ref={friendRef} />
                    </div>
                    <div
                        className="oxygen-panel-slot"
                        style={{ display: panel === GROUP_PANEL ? 'flex' : 'none' }}
                    >
                        <Group ref={groupRef} />
                    </div>
                </HomeContext.Provider>
            </main>
        </div>
    );
};

export default Home;
