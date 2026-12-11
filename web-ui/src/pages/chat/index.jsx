import React, { useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import { Input } from 'antd';
import { SearchOutlined, MessageOutlined } from '@ant-design/icons';
import { HomeContext, useWebSocket } from '../../context';
import { getBit } from '../../utils';
import ChatItem from './chat-item';
import './index.less';
import IdGen from '../../utils/IdGen';
import { normalize, schema } from 'normalizr';
import { createUserSession, fetchUserSessions, syncMessages } from '../../api/ApiService';
import {
    loadSession,
    addMessage,
    mergeSyncedMessages,
    addSession,
    selectSession,
    updateMessageStatus
} from '../../redux/slices/chatSlice';
import { useDispatch, useSelector } from 'react-redux';
import UserSessionItem from '../../components/user-session-item';
import { DeliveryMethod, SignalingType } from '../../enum';
import CallWrapper from '../call/CallWrapper';

const FILTER_TABS = [
    { key: 'ALL', label: '全部' },
    { key: 'UNREAD', label: '未读' },
    { key: 'GROUP', label: '群聊' }
];

const buildConversationId = (isGroup, sender, receiver) => {
    if (isGroup) {
        return `G:${receiver}`;
    }
    return BigInt(sender) <= BigInt(receiver)
        ? `S:${sender}_${receiver}`
        : `S:${receiver}_${sender}`;
};

const Chat = () => {
    const { imClient } = useWebSocket();
    const voiceCallRef = useRef();
    const { findUserInfoByGroup, findGroupByGroupId, findUserInfoByFriendId } = useContext(HomeContext);

    const rawUserInfo = useSelector((state) => state.chat.userInfo);
    const userInfo = useMemo(() => rawUserInfo || {}, [rawUserInfo]);
    const userInfoRef = useRef(userInfo);
    useEffect(() => {
        userInfoRef.current = userInfo;
    }, [userInfo]);

    const sessionMapRef = useRef(new Map());
    const sessionByIdRef = useRef(new Map());
    const localSeqMapRef = useRef(new Map());

    const dispatch = useDispatch();
    const result = useSelector((state) => state.chat.result);
    const sessions = useSelector((state) => state.chat.entities.sessions);
    const selectedSessionId = useSelector((state) => state.chat.selectedSessionId);

    const [searchText, setSearchText] = useState('');
    const [activeFilter, setActiveFilter] = useState('ALL');

    useEffect(() => {
        const fetchData = async () => {
            const userSessionList = (await fetchUserSessions()) || [];
            if (userSessionList.length > 0) {
                const messageSchema = new schema.Entity('messages');
                const sessionSchema = new schema.Entity('sessions', {
                    messages: [messageSchema]
                });
                const normalizedData = normalize(userSessionList, [sessionSchema]);
                dispatch(loadSession(normalizedData));
            }
        };
        fetchData();
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, []);

    useEffect(() => {
        const byReceiver = new Map();
        const byId = new Map();
        for (const session of Object.values(sessions)) {
            byReceiver.set(String(session.receiverUserId), session);
            byId.set(String(session.id), session);
            const prev = localSeqMapRef.current.get(String(session.id)) || 0;
            const cur = Number(session.localSeq || 0);
            if (cur > prev) {
                localSeqMapRef.current.set(String(session.id), cur);
            }
        }
        sessionMapRef.current = byReceiver;
        sessionByIdRef.current = byId;
    }, [result, sessions]);

    const findFriendInfo = useCallback(
        (friendId, groupId, deliveryMethod) => {
            return deliveryMethod === DeliveryMethod.SINGLE
                ? findUserInfoByFriendId(friendId)
                : findUserInfoByGroup(groupId, friendId);
        },
        [findUserInfoByFriendId, findUserInfoByGroup]
    );

    const buildMessageModel = useCallback(
        (content, contentMetadata, type, timestamp, friendInfo, session, self = false, msgId = null, seq = 0) => {
            const hasServerId = msgId !== null && msgId !== undefined && String(msgId) !== '0';
            const resolvedId = hasServerId ? String(msgId) : IdGen.nextId();
            return {
                id: resolvedId,
                serverMsgId: hasServerId ? String(msgId) : null,
                seq: Number(seq || 0),
                content: content,
                type: type,
                timestamp: timestamp,
                contentMetadata: contentMetadata,
                self: self,
                sessionId: session.id,
                sender: session.userId,
                receiver: session.receiverUserId,
                deliveryMethod: session.deliveryMethod,
                name: friendInfo?.note,
                avatar: friendInfo?.avatar
            };
        },
        []
    );

    const ensureSession = useCallback(
        async (realSender, deliveryMethod, conversationId) => {
            let session = sessionMapRef.current.get(String(realSender));
            if (session) {
                return session;
            }
            const curUser = userInfoRef.current;
            const info =
                deliveryMethod === DeliveryMethod.GROUP
                    ? findGroupByGroupId(realSender)
                    : findUserInfoByFriendId(realSender);
            const sessionId = await createUserSession(realSender, deliveryMethod);
            session = {
                id: sessionId,
                userId: curUser.id,
                name: info?.note,
                avatar: info?.avatar,
                receiverUserId: realSender,
                conversationId: conversationId,
                localSeq: 0,
                deliveryMethod: deliveryMethod
            };
            sessionMapRef.current.set(String(realSender), session);
            sessionByIdRef.current.set(String(sessionId), session);
            dispatch(addSession({ session }));
            return session;
        },
        [dispatch, findGroupByGroupId, findUserInfoByFriendId]
    );

    useEffect(() => {
        const unsubAck = imClient.on('ack', (msg) => {
            const { header, ackId, state, msgId, seq } = msg;
            const receiver = header?.receiver;
            const targetSession = sessionMapRef.current.get(String(receiver));
            const numSeq = Number(seq || 0);
            if (targetSession) {
                const sidKey = String(targetSession.id);
                if (numSeq > (localSeqMapRef.current.get(sidKey) || 0)) {
                    localSeqMapRef.current.set(sidKey, numSeq);
                }
            }
            dispatch(updateMessageStatus({ id: ackId, newStatus: state, msgId, seq }));
        });

        const unsubSignaling = imClient.on('signaling', async (msg) => {
            const { header } = msg;
            const { sender, receiver, reserved } = header;
            const isGroup = getBit(reserved, 0) === 1;
            const deliveryMethod = isGroup ? DeliveryMethod.GROUP : DeliveryMethod.SINGLE;
            const curUser = userInfoRef.current;
            const isSelf = String(sender) === String(curUser.id);
            const realSender = isGroup ? receiver : isSelf ? receiver : sender;
            const conversationId = buildConversationId(isGroup, sender, receiver);
            const session = await ensureSession(realSender, deliveryMethod, conversationId);

            switch (msg.signalingType) {
                case SignalingType.PRE_OFFER:
                    voiceCallRef.current?.receiveSignalingPreOffer(session, msg.content);
                    return;
                case SignalingType.OFFER:
                    voiceCallRef.current?.receiveSignalingOffer(msg.content, session);
                    return;
                case SignalingType.ANSWER:
                    voiceCallRef.current?.receiveSignalingAnswer(msg.content, session);
                    return;
                case SignalingType.CANDIDATE:
                    voiceCallRef.current?.receiveSignalingCandidate(msg.content, session);
                    return;
                case SignalingType.BUSY:
                    voiceCallRef.current?.receiveSignalingBusy(session);
                    return;
                case SignalingType.CLOSE:
                    voiceCallRef.current?.receiveSignalingClose(session);
                    return;
                default:
                    return;
            }
        });

        const unsubChat = imClient.on('chat', async (msg) => {
            const { header, contentMetadata, timestamp } = msg;
            const { sender, receiver, reserved } = header;
            const isGroup = getBit(reserved, 0) === 1;
            const deliveryMethod = isGroup ? DeliveryMethod.GROUP : DeliveryMethod.SINGLE;
            const curUser = userInfoRef.current;
            const isSelf = String(sender) === String(curUser.id);
            const realSender = isGroup ? receiver : isSelf ? receiver : sender;
            const conversationId = buildConversationId(isGroup, sender, receiver);

            const session = await ensureSession(realSender, deliveryMethod, conversationId);
            const friendInfo = isSelf
                ? { note: curUser.nickname, avatar: curUser.avatar }
                : findFriendInfo(sender, realSender, deliveryMethod);

            const sidKey = String(session.id);
            const localSeq = Math.max(Number(session.localSeq || 0), localSeqMapRef.current.get(sidKey) || 0);
            const incomingSeq = Number(msg.seq || 0);

            if (incomingSeq > 0 && localSeq > 0 && incomingSeq <= localSeq) {
                return;
            }

            const receiveMessage = buildMessageModel(
                msg.content,
                contentMetadata,
                msg.messageType,
                timestamp,
                friendInfo,
                session,
                isSelf,
                msg.msgId,
                incomingSeq
            );

            if (incomingSeq > 0 && localSeq > 0 && incomingSeq > localSeq + 1) {
                try {
                    const missedList = (await syncMessages(conversationId, localSeq, 100)) || [];
                    const formatted = missedList.map((m) => {
                        const mSelf = String(m.senderUserId) === String(curUser.id);
                        const senderMeta = mSelf
                            ? { note: curUser.nickname, avatar: curUser.avatar }
                            : { note: m.name, avatar: m.avatar };
                        return buildMessageModel(
                            m.content,
                            m.contentMetadata,
                            m.type,
                            m.sendTime,
                            senderMeta,
                            session,
                            mSelf,
                            m.id,
                            Number(m.seq || 0)
                        );
                    });
                    if (!formatted.some((m) => m.seq === incomingSeq)) {
                        formatted.push(receiveMessage);
                    }
                    const maxSyncedSeq = formatted.reduce((acc, m) => Math.max(acc, Number(m.seq || 0)), incomingSeq);
                    localSeqMapRef.current.set(sidKey, Math.max(localSeq, maxSyncedSeq));
                    dispatch(mergeSyncedMessages({ sessionId: session.id, messages: formatted }));
                    return;
                } catch (e) {
                    console.error('[Chat] syncMessages failed, falling back to direct push', e);
                }
            }

            if (incomingSeq > localSeq) {
                localSeqMapRef.current.set(sidKey, incomingSeq);
            }
            dispatch(addMessage({ sessionId: session.id, message: receiveMessage }));
            if (!isSelf && window.electronAPI) {
                window.electronAPI.receiveMessage(receiveMessage);
            }
        });

        const unsubReconnected = imClient.on('reconnected', async () => {
            try {
                const serverSessions = (await fetchUserSessions()) || [];
                const curUser = userInfoRef.current;
                for (const srv of serverSessions) {
                    const localSession =
                        sessionByIdRef.current.get(String(srv.id)) ||
                        sessionMapRef.current.get(String(srv.receiverUserId));
                    if (!localSession) {
                        dispatch(addSession({ session: srv }));
                        continue;
                    }
                    const sidKey = String(localSession.id);
                    const localSeq = Math.max(
                        Number(localSession.localSeq || 0),
                        localSeqMapRef.current.get(sidKey) || 0
                    );
                    const serverMaxSeq = Number(srv.maxSeq || 0);
                    const convId = srv.conversationId || localSession.conversationId;
                    if (localSession.messageInit && convId && serverMaxSeq > localSeq) {
                        const missedList = (await syncMessages(convId, localSeq, 100)) || [];
                        if (missedList.length > 0) {
                            const formatted = missedList.map((m) => {
                                const mSelf = String(m.senderUserId) === String(curUser.id);
                                const senderMeta = mSelf
                                    ? { note: curUser.nickname, avatar: curUser.avatar }
                                    : { note: m.name, avatar: m.avatar };
                                return buildMessageModel(
                                    m.content,
                                    m.contentMetadata,
                                    m.type,
                                    m.sendTime,
                                    senderMeta,
                                    localSession,
                                    mSelf,
                                    m.id,
                                    Number(m.seq || 0)
                                );
                            });
                            const maxSyncedSeq = formatted.reduce((acc, m) => Math.max(acc, Number(m.seq || 0)), localSeq);
                            localSeqMapRef.current.set(sidKey, maxSyncedSeq);
                            dispatch(mergeSyncedMessages({ sessionId: localSession.id, messages: formatted }));
                        }
                    }
                }
            } catch (err) {
                console.error('[Chat] reconnect sync failed:', err);
            }
        });

        return () => {
            unsubAck();
            unsubSignaling();
            unsubChat();
            unsubReconnected();
        };
    }, [imClient, dispatch, ensureSession, findFriendInfo, buildMessageModel]);

    const sendMessage = useCallback(
        (msg) => {
            imClient.sendPacket(msg);
        },
        [imClient]
    );

    const handleSelectSession = useCallback(
        (sessionId) => {
            dispatch(selectSession({ sessionId }));
        },
        [dispatch]
    );

    const filteredSessionIds = useMemo(() => {
        const keyword = searchText.trim().toLowerCase();
        return result.filter((id) => {
            const s = sessions[id];
            if (!s) {
                return false;
            }
            if (activeFilter === 'UNREAD' && !(s.unreadMessageCount > 0)) {
                return false;
            }
            if (activeFilter === 'GROUP' && s.deliveryMethod !== DeliveryMethod.GROUP) {
                return false;
            }
            if (keyword) {
                const nameMatch = (s.name || '').toLowerCase().includes(keyword);
                const msgMatch = (s.lastMsgContent || '').toLowerCase().includes(keyword);
                return nameMatch || msgMatch;
            }
            return true;
        });
    }, [result, sessions, activeFilter, searchText]);

    return (
        <>
            <div className="oxygen-chat-layout">
                {/* 左侧会话列表栏 */}
                <section className="oxygen-chat-sidebar">
                    <div className="oxygen-sidebar-header">
                        <div className="oxygen-sidebar-title-row">
                            <h2 className="oxygen-sidebar-title">消息</h2>
                            <span className="oxygen-sidebar-count">{result.length}</span>
                        </div>
                        <Input
                            className="oxygen-search-input"
                            allowClear
                            value={searchText}
                            onChange={(e) => setSearchText(e.target.value)}
                            placeholder="搜索会话或消息..."
                            prefix={<SearchOutlined className="oxygen-search-icon" />}
                        />
                        <div className="oxygen-filter-bar">
                            {FILTER_TABS.map((tab) => (
                                <button
                                    key={tab.key}
                                    type="button"
                                    className={`oxygen-filter-pill ${activeFilter === tab.key ? 'is-active' : ''}`}
                                    onClick={() => setActiveFilter(tab.key)}
                                >
                                    {tab.label}
                                </button>
                            ))}
                        </div>
                    </div>

                    <div className="oxygen-session-list">
                        {filteredSessionIds.length > 0 ? (
                            filteredSessionIds.map((id) => (
                                <UserSessionItem
                                    key={id}
                                    sessionId={id}
                                    selected={String(selectedSessionId) === String(id)}
                                    onSelect={handleSelectSession}
                                />
                            ))
                        ) : (
                            <div className="oxygen-session-empty">
                                <span>{searchText || activeFilter !== 'ALL' ? '没有匹配的会话' : '暂无会话记录'}</span>
                            </div>
                        )}
                    </div>
                </section>

                {/* 右侧聊天主区 */}
                <section className="oxygen-chat-stage">
                    {selectedSessionId && sessions[selectedSessionId] ? (
                        <ChatItem key={selectedSessionId} sessionId={selectedSessionId} />
                    ) : (
                        <div className="oxygen-chat-empty-stage">
                            <div className="oxygen-empty-badge">
                                <MessageOutlined />
                            </div>
                            <h3 className="oxygen-empty-title">Oxygen</h3>
                            <p className="oxygen-empty-desc">从左侧选择一个会话，或前往联系人发起新对话</p>
                        </div>
                    )}
                </section>
            </div>
            <CallWrapper ref={voiceCallRef} sendMessage={sendMessage} />
        </>
    );
};

export default Chat;
