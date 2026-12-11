import React, { useState, useEffect, forwardRef, useRef, useImperativeHandle, useMemo } from 'react';
import { Button, Dropdown, Input } from 'antd';
import SmartAvatar from '../../components/smart-avatar';
import {
    SearchOutlined,
    MessageOutlined,
    MoreOutlined,
    TeamOutlined
} from '@ant-design/icons';
import './index.less';
import { fetchUserGroups, createUserSession } from '../../api/ApiService';
import { useSelector, useDispatch } from 'react-redux';
import { switchPanel, addSession, loadUserGroup, selectSession } from '../../redux/slices/chatSlice';
import { DeliveryMethod } from '../../enum';

const EMPTY_LIST = [];

const Group = forwardRef((_props, ref) => {
    const dispatch = useDispatch();
    const userGroups = useSelector((state) => state.chat.userGroups) || EMPTY_LIST;
    const sessions = useSelector((state) => state.chat.entities.sessions);
    const userInfo = useSelector((state) => state.chat.userInfo);

    const userGroupMapRef = useRef(new Map());
    const [selectedId, setSelectedId] = useState(null);
    const [searchText, setSearchText] = useState('');

    useEffect(() => {
        const fetchData = async () => {
            const userGroupList = (await fetchUserGroups()) || [];
            dispatch(loadUserGroup(userGroupList));
        };
        fetchData();
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, []);

    useEffect(() => {
        const map = new Map();
        for (const userGroup of userGroups) {
            const groupId = String(userGroup.id);
            map.set(groupId, {
                id: userGroup.id,
                note: userGroup.note || userGroup.groupName,
                avatar: userGroup.avatar
            });
            const members = userGroup.groupUserInfos || [];
            members.forEach((item) => map.set(`${groupId}-${item.id}`, item));
        }
        userGroupMapRef.current = map;
    }, [userGroups]);

    useImperativeHandle(ref, () => ({
        findUserInfoByGroup: (groupId, friendId) =>
            userGroupMapRef.current.get(`${groupId}-${friendId}`),
        findGroupByGroupId: (groupId) => userGroupMapRef.current.get(String(groupId))
    }));

    const filteredGroups = useMemo(() => {
        const kw = searchText.trim().toLowerCase();
        if (!kw) {
            return userGroups;
        }
        return userGroups.filter((item) =>
            (item.groupName || item.note || '').toLowerCase().includes(kw)
        );
    }, [userGroups, searchText]);

    const selectedGroup = useMemo(
        () => userGroups.find((item) => String(item.id) === String(selectedId)) || null,
        [userGroups, selectedId]
    );

    const handleSendMessage = async (item) => {
        const groupId = item.id;
        let sessionId;
        const session = Object.values(sessions).find(
            (s) => String(s.receiverUserId) === String(groupId)
        );
        if (session) {
            sessionId = session.id;
        } else {
            sessionId = await createUserSession(groupId, DeliveryMethod.GROUP);
            const userSessionItem = {
                id: sessionId,
                userId: userInfo.id,
                name: item.groupName,
                receiverUserId: groupId,
                avatar: item.avatar,
                deliveryMethod: DeliveryMethod.GROUP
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
                        <h2 className="oxygen-directory-title">群组</h2>
                        <span className="oxygen-directory-count">{userGroups.length}</span>
                    </div>
                    <Input
                        className="oxygen-search-input"
                        allowClear
                        value={searchText}
                        onChange={(e) => setSearchText(e.target.value)}
                        placeholder="搜索群聊..."
                        prefix={<SearchOutlined className="oxygen-search-icon" />}
                    />
                </div>

                <div className="oxygen-directory-list">
                    {filteredGroups.length > 0 ? (
                        filteredGroups.map((item) => {
                            const isSelected = String(selectedId) === String(item.id);
                            const memberCount = item.groupUserInfos?.length || 0;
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
                                        name={item.groupName}
                                        seed={item.id || item.groupName}
                                        fallbackText="群"
                                        className="oxygen-directory-avatar"
                                    />
                                    <div className="oxygen-directory-item-info">
                                        <span className="oxygen-directory-item-name">{item.groupName}</span>
                                        <span className="oxygen-directory-item-sub">{memberCount} 位成员</span>
                                    </div>
                                </div>
                            );
                        })
                    ) : (
                        <div className="oxygen-directory-empty-list">暂无匹配群聊</div>
                    )}
                </div>
            </section>

            <section className="oxygen-directory-detail-stage">
                {selectedGroup ? (
                    <div className="oxygen-profile-card">
                        <div className="oxygen-profile-top">
                            <SmartAvatar
                                size={68}
                                shape="square"
                                src={selectedGroup.avatar}
                                name={selectedGroup.groupName}
                                seed={selectedGroup.id || selectedGroup.groupName}
                                fallbackText="群"
                                className="oxygen-profile-avatar"
                            />
                            <div className="oxygen-profile-head">
                                <h3 className="oxygen-profile-name">{selectedGroup.groupName}</h3>
                                <span className="oxygen-profile-account">
                                    群成员：{selectedGroup.groupUserInfos?.length || 0} 人
                                </span>
                            </div>
                            <Dropdown
                                menu={{
                                    items: [
                                        { label: '设置备注', key: '0' },
                                        { label: '退出群聊', key: '1', danger: true }
                                    ]
                                }}
                                trigger={['click']}
                            >
                                <button type="button" className="oxygen-profile-more-btn">
                                    <MoreOutlined />
                                </button>
                            </Dropdown>
                        </div>

                        {selectedGroup.groupUserInfos?.length > 0 && (
                            <div className="oxygen-group-members">
                                <span className="oxygen-group-members-title">成员列表</span>
                                <div className="oxygen-group-members-grid">
                                    {selectedGroup.groupUserInfos.slice(0, 12).map((member) => (
                                        <div key={member.id} className="oxygen-group-member-chip">
                                            <SmartAvatar
                                                size={28}
                                                shape="circle"
                                                src={member.avatar}
                                                name={member.note || member.nickname}
                                                seed={member.id || member.nickname}
                                            />
                                            <span>{member.note || member.nickname}</span>
                                        </div>
                                    ))}
                                </div>
                            </div>
                        )}

                        <div className="oxygen-profile-actions">
                            <Button
                                type="primary"
                                size="large"
                                icon={<MessageOutlined />}
                                className="oxygen-profile-primary-btn"
                                onClick={() => handleSendMessage(selectedGroup)}
                            >
                                进入群聊
                            </Button>
                        </div>
                    </div>
                ) : (
                    <div className="oxygen-directory-empty-stage">
                        <div className="oxygen-empty-badge">
                            <TeamOutlined />
                        </div>
                        <h3 className="oxygen-empty-title">群组</h3>
                        <p className="oxygen-empty-desc">选择左侧群聊查看成员或进入对话</p>
                    </div>
                )}
            </section>
        </div>
    );
});

export default Group;
