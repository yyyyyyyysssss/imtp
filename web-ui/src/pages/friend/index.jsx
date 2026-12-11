import React, { useState, useEffect, forwardRef, useImperativeHandle, useRef, useMemo } from 'react';
import { Button, Dropdown, Input } from 'antd';
import SmartAvatar from '../../components/smart-avatar';
import {
    SearchOutlined,
    MessageOutlined,
    MoreOutlined,
    ManOutlined,
    WomanOutlined,
    UserOutlined
} from '@ant-design/icons';
import './index.less';
import { useSelector, useDispatch } from 'react-redux';
import { createUserSession, fetchUserFriends } from '../../api/ApiService';
import { switchPanel, addSession, loadUserFriend, selectSession } from '../../redux/slices/chatSlice';
import { DeliveryMethod } from '../../enum';

const EMPTY_LIST = [];

const Friend = forwardRef((_props, ref) => {
    const userFriends = useSelector((state) => state.chat.userFriends) || EMPTY_LIST;
    const userFriendMapRef = useRef(new Map());
    const dispatch = useDispatch();
    const sessions = useSelector((state) => state.chat.entities.sessions);
    const userInfo = useSelector((state) => state.chat.userInfo);

    const [selectedId, setSelectedId] = useState(null);
    const [searchText, setSearchText] = useState('');

    useEffect(() => {
        const fetchData = async () => {
            const userFriendList = (await fetchUserFriends()) || [];
            dispatch(loadUserFriend(userFriendList));
        };
        fetchData();
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, []);

    useEffect(() => {
        const map = new Map();
        userFriends.forEach((item) => map.set(String(item.id), item));
        userFriendMapRef.current = map;
    }, [userFriends]);

    useImperativeHandle(ref, () => ({
        findUserInfoByFriendId: (id) => userFriendMapRef.current.get(String(id))
    }));

    const filteredFriends = useMemo(() => {
        const kw = searchText.trim().toLowerCase();
        if (!kw) {
            return userFriends;
        }
        return userFriends.filter((item) => {
            const name = (item.note || item.nickname || '').toLowerCase();
            const acc = (item.account || '').toLowerCase();
            return name.includes(kw) || acc.includes(kw);
        });
    }, [userFriends, searchText]);

    const selectedFriend = useMemo(
        () => userFriends.find((item) => String(item.id) === String(selectedId)) || null,
        [userFriends, selectedId]
    );

    const toSend = async (friendItem) => {
        const friendId = friendItem.id;
        let sessionId;
        const session = Object.values(sessions).find(
            (s) => String(s.receiverUserId) === String(friendId)
        );
        if (session) {
            sessionId = session.id;
        } else {
            sessionId = await createUserSession(friendId, DeliveryMethod.SINGLE);
            const userSessionItem = {
                id: sessionId,
                userId: userInfo.id,
                name: friendItem.note || friendItem.nickname,
                receiverUserId: friendId,
                avatar: friendItem.avatar,
                deliveryMethod: DeliveryMethod.SINGLE
            };
            dispatch(addSession({ session: userSessionItem }));
        }
        dispatch(switchPanel({ panel: 'CHAT_PANEL', sessionId }));
        dispatch(selectSession({ sessionId }));
    };

    return (
        <div className="oxygen-directory-layout">
            <section className="oxygen-directory-sidebar">
                <div className="oxygen-directory-header">
                    <div className="oxygen-directory-title-row">
                        <h2 className="oxygen-directory-title">联系人</h2>
                        <span className="oxygen-directory-count">{userFriends.length}</span>
                    </div>
                    <Input
                        className="oxygen-search-input"
                        allowClear
                        value={searchText}
                        onChange={(e) => setSearchText(e.target.value)}
                        placeholder="搜索联系人..."
                        prefix={<SearchOutlined className="oxygen-search-icon" />}
                    />
                </div>

                <div className="oxygen-directory-list">
                    {filteredFriends.length > 0 ? (
                        filteredFriends.map((item) => {
                            const displayName = item.note || item.nickname;
                            const isSelected = String(selectedId) === String(item.id);
                            return (
                                <div
                                    key={item.id}
                                    className={`oxygen-directory-item ${isSelected ? 'is-selected' : ''}`}
                                    onClick={() => setSelectedId(item.id)}
                                >
                                    <SmartAvatar
                                        size={40}
                                        shape="square"
                                        src={item.avatar}
                                        name={displayName}
                                        seed={item.id || displayName}
                                        className="oxygen-directory-avatar"
                                    />
                                    <div className="oxygen-directory-item-info">
                                        <span className="oxygen-directory-item-name">{displayName}</span>
                                        {item.tagline && (
                                            <span className="oxygen-directory-item-sub">{item.tagline}</span>
                                        )}
                                    </div>
                                </div>
                            );
                        })
                    ) : (
                        <div className="oxygen-directory-empty-list">暂无匹配联系人</div>
                    )}
                </div>
            </section>

            <section className="oxygen-directory-detail-stage">
                {selectedFriend ? (
                    <div className="oxygen-profile-card">
                        <div className="oxygen-profile-top">
                            <SmartAvatar
                                size={68}
                                shape="square"
                                src={selectedFriend.avatar}
                                name={selectedFriend.note || selectedFriend.nickname}
                                seed={selectedFriend.id || selectedFriend.nickname}
                                className="oxygen-profile-avatar"
                            />
                            <div className="oxygen-profile-head">
                                <div className="oxygen-profile-name-row">
                                    <h3 className="oxygen-profile-name">
                                        {selectedFriend.note || selectedFriend.nickname}
                                    </h3>
                                    {selectedFriend.gender === 'MALE' ? (
                                        <ManOutlined className="oxygen-gender-male" />
                                    ) : selectedFriend.gender === 'FEMALE' ? (
                                        <WomanOutlined className="oxygen-gender-female" />
                                    ) : null}
                                </div>
                                <span className="oxygen-profile-account">
                                    账号：{selectedFriend.account || '-'}
                                </span>
                            </div>
                            <Dropdown
                                menu={{
                                    items: [
                                        { label: '设置备注', key: '0' },
                                        { label: '删除联系人', key: '1', danger: true }
                                    ]
                                }}
                                trigger={['click']}
                            >
                                <button type="button" className="oxygen-profile-more-btn">
                                    <MoreOutlined />
                                </button>
                            </Dropdown>
                        </div>

                        <div className="oxygen-profile-fields">
                            <div className="oxygen-profile-field">
                                <span className="oxygen-profile-field-label">昵称</span>
                                <span className="oxygen-profile-field-value">
                                    {selectedFriend.nickname || '-'}
                                </span>
                            </div>
                            <div className="oxygen-profile-field">
                                <span className="oxygen-profile-field-label">备注</span>
                                <span className="oxygen-profile-field-value">
                                    {selectedFriend.note || '未设置'}
                                </span>
                            </div>
                            <div className="oxygen-profile-field">
                                <span className="oxygen-profile-field-label">地区</span>
                                <span className="oxygen-profile-field-value">
                                    {selectedFriend.region || '未知'}
                                </span>
                            </div>
                            <div className="oxygen-profile-field">
                                <span className="oxygen-profile-field-label">个性签名</span>
                                <span className="oxygen-profile-field-value">
                                    {selectedFriend.tagline || '这个人很懒，什么都没写'}
                                </span>
                            </div>
                        </div>

                        <div className="oxygen-profile-actions">
                            <Button
                                type="primary"
                                size="large"
                                icon={<MessageOutlined />}
                                className="oxygen-profile-primary-btn"
                                onClick={() => toSend(selectedFriend)}
                            >
                                发送消息
                            </Button>
                        </div>
                    </div>
                ) : (
                    <div className="oxygen-directory-empty-stage">
                        <div className="oxygen-empty-badge">
                            <UserOutlined />
                        </div>
                        <h3 className="oxygen-empty-title">联系人</h3>
                        <p className="oxygen-empty-desc">选择左侧联系人查看资料或发起聊天</p>
                    </div>
                )}
            </section>
        </div>
    );
});

export default Friend;
