import { createSlice } from '@reduxjs/toolkit';
import { message } from 'antd';

export const DEFAULT_FIRST_ITEM_INDEX = 100000;

const initialState = {
    panel: 'CHAT_PANEL',
    userInfo: null,
    entities: {
        sessions: {},
        messages: {}
    },
    result: [],
    selectedSessionId: null,
    selectedHeadName: null,
    userFriends: [],
    userGroups: [],
    unreadCount: 0, // 未读消息合计
    uploadProgress: {}, // 上传进度
    voiceCall: {
        visible: false,
        sessionId: null,
        callOperation: null,
        callType: null
    }
};

export const chatSlice = createSlice({
    name: 'chat',
    initialState: initialState,
    reducers: {
        reset: () => initialState,
        switchPanel: (state, action) => {
            const { panel } = action.payload;
            state.panel = panel;
        },
        setUserInfo: (state, action) => {
            const { userInfo } = action.payload;
            state.userInfo = userInfo;
        },
        loadSession: (state, action) => {
            const { payload } = action;
            const sessions = payload.entities?.sessions || {};
            Object.values(sessions).forEach((s) => {
                s.localSeq = Number(s.localSeq ?? s.maxSeq ?? 0);
                s.firstItemIndex = s.firstItemIndex ?? DEFAULT_FIRST_ITEM_INDEX;
                s.hasMore = s.hasMore !== undefined ? s.hasMore : true;
            });
            state.entities = {
                sessions,
                messages: payload.entities?.messages || {}
            };
            const sortedResult = [...(payload.result || [])].sort((idA, idB) => {
                const timeA = Number(sessions[idA]?.lastMsgTime || 0);
                const timeB = Number(sessions[idB]?.lastMsgTime || 0);
                return timeB - timeA;
            });
            state.result = sortedResult;
        },
        addSession: (state, action) => {
            const { session } = action.payload;
            const sessionId = session.id;
            if (state.entities.sessions[sessionId]) {
                return;
            }
            state.entities.sessions[sessionId] = {
                ...session,
                localSeq: Number(session.localSeq ?? session.maxSeq ?? 0),
                firstItemIndex: session.firstItemIndex ?? DEFAULT_FIRST_ITEM_INDEX,
                hasMore: session.hasMore !== undefined ? session.hasMore : true
            };
            state.result.unshift(sessionId);
        },
        selectSession: (state, action) => {
            const { sessionId } = action.payload;
            if (sessionId === state.selectedSessionId) {
                return;
            }
            state.selectedSessionId = sessionId;
            if (sessionId === null) {
                return;
            }
            const session = state.entities.sessions[sessionId];
            if (!session) {
                return;
            }
            state.selectedHeadName = session.name;
            const unreadMessageCount = session.unreadMessageCount || 0;
            if (unreadMessageCount === 0) {
                return;
            }
            session.unreadMessageCount = 0;
            const unreadCount = state.unreadCount || 0;
            state.unreadCount = Math.max(0, unreadCount - unreadMessageCount);
        },
        removeSession: (state, action) => {
            const { sessionId } = action.payload;
            if (sessionId === state.selectedSessionId) {
                state.selectedSessionId = null;
                state.selectedHeadName = null;
            }
            const session = state.entities.sessions[sessionId];
            if (session) {
                const unreadMessageCount = session.unreadMessageCount || 0;
                const unreadCount = state.unreadCount || 0;
                state.unreadCount = Math.max(0, unreadCount - unreadMessageCount);
                delete state.entities.sessions[sessionId];
            }
            state.result = state.result.filter((item) => item !== sessionId);
        },
        loadMessage: (state, action) => {
            const { sessionId, messages = [], more = false, hasMore } = action.payload;
            const session = state.entities.sessions[sessionId];
            if (!session) {
                return;
            }
            state.entities.messages = state.entities.messages || {};
            session.messages = session.messages || [];
            if (session.firstItemIndex === undefined) {
                session.firstItemIndex = DEFAULT_FIRST_ITEM_INDEX;
            }

            // 后端按时间倒序返回 [newest, ..., oldest]
            const newestMessage = messages[0];
            const oldestMessage = messages[messages.length - 1];
            const chronological = [...messages].reverse();

            const existingIds = new Set();
            for (const existingId of session.messages) {
                existingIds.add(String(existingId));
                const existingMsg = state.entities.messages[existingId];
                if (existingMsg?.serverMsgId) {
                    existingIds.add(String(existingMsg.serverMsgId));
                }
            }

            const toPrepend = [];
            for (const msg of chronological) {
                const msgSeq = Number(msg.seq || 0);
                if (msgSeq > Number(session.localSeq || 0)) {
                    session.localSeq = msgSeq;
                }
                const key = String(msg.id);
                if (existingIds.has(key)) {
                    continue;
                }
                state.entities.messages[msg.id] = { ...msg, seq: msgSeq };
                toPrepend.push(msg.id);
                existingIds.add(key);
            }

            if (toPrepend.length > 0) {
                session.messages = [...toPrepend, ...session.messages];
                if (more) {
                    session.firstItemIndex = Math.max(0, session.firstItemIndex - toPrepend.length);
                }
            }

            if (oldestMessage) {
                session.prevMsgId = oldestMessage.id;
            }

            if (hasMore !== undefined) {
                session.hasMore = Boolean(hasMore);
            } else if (messages.length === 0) {
                session.hasMore = false;
            }

            if (!session.messageInit) {
                if (!session.lastMsgContent && newestMessage) {
                    session.lastMsgType = newestMessage.type;
                    session.lastMsgContent = newestMessage.content;
                    session.lastMsgTime = newestMessage.timestamp;
                    session.lastUserName = newestMessage.name;
                }
                session.messageInit = true;
            }
        },
        addMessage: (state, action) => {
            const { sessionId, message: incomingMsg } = action.payload;
            const session = state.entities.sessions[sessionId];
            if (!session || !incomingMsg) {
                return;
            }
            state.entities.messages = state.entities.messages || {};
            const existingIds = session.messages || [];
            const incomingKey = String(incomingMsg.id);
            const alreadyExists = existingIds.some((id) => {
                if (String(id) === incomingKey) {
                    return true;
                }
                const existing = state.entities.messages[id];
                return Boolean(existing?.serverMsgId && String(existing.serverMsgId) === incomingKey);
            });

            const msgSeq = Number(incomingMsg.seq || 0);
            if (!alreadyExists) {
                state.entities.messages[incomingMsg.id] = { ...incomingMsg, seq: msgSeq };
                session.messages = [...existingIds, incomingMsg.id];
            } else if (state.entities.messages[incomingMsg.id]) {
                state.entities.messages[incomingMsg.id] = { ...incomingMsg, seq: msgSeq };
            }

            // 推进会话 localSeq（强制数值比较，避免 Long 转 String 引发字典序错乱）
            const curSeq = Number(session.localSeq || 0);
            if (msgSeq > curSeq) {
                session.localSeq = msgSeq;
            }

            // 更新会话最新消息
            session.lastMsgType = incomingMsg.type;
            session.lastMsgContent = incomingMsg.content;
            session.lastMsgTime = incomingMsg.timestamp;
            session.lastUserName = incomingMsg.name;

            // 将会话移动到最前
            state.result = [sessionId, ...state.result.filter((item) => item !== sessionId)];

            // 未读消息
            if (!alreadyExists && !incomingMsg.self && sessionId !== state.selectedSessionId) {
                session.unreadMessageCount = (session.unreadMessageCount || 0) + 1;
                state.unreadCount = (state.unreadCount || 0) + 1;
            }
        },
        mergeSyncedMessages: (state, action) => {
            const { sessionId, messages = [] } = action.payload;
            const session = state.entities.sessions[sessionId];
            if (!session || messages.length === 0) {
                return;
            }
            state.entities.messages = state.entities.messages || {};
            session.messages = session.messages || [];

            const existingServerIds = new Set();
            for (const id of session.messages) {
                existingServerIds.add(String(id));
                const existing = state.entities.messages[id];
                if (existing?.serverMsgId) {
                    existingServerIds.add(String(existing.serverMsgId));
                }
            }

            const sorted = [...messages].sort((a, b) => Number(a.seq || 0) - Number(b.seq || 0));
            let lastAdded = null;
            let addedUnread = 0;

            for (const msg of sorted) {
                const msgSeq = Number(msg.seq || 0);
                if (msgSeq > Number(session.localSeq || 0)) {
                    session.localSeq = msgSeq;
                }
                const key = String(msg.id);
                if (existingServerIds.has(key)) {
                    continue;
                }
                state.entities.messages[msg.id] = { ...msg, seq: msgSeq };
                session.messages.push(msg.id);
                existingServerIds.add(key);
                lastAdded = msg;
                if (!msg.self && sessionId !== state.selectedSessionId) {
                    addedUnread += 1;
                }
            }

            if (lastAdded) {
                session.lastMsgType = lastAdded.type;
                session.lastMsgContent = lastAdded.content;
                session.lastMsgTime = lastAdded.timestamp;
                session.lastUserName = lastAdded.name;
                state.result = [sessionId, ...state.result.filter((item) => item !== sessionId)];
                if (addedUnread > 0) {
                    session.unreadMessageCount = (session.unreadMessageCount || 0) + addedUnread;
                    state.unreadCount = (state.unreadCount || 0) + addedUnread;
                }
            }
        },
        updateMessage: (state, action) => {
            const { message: nextMsg } = action.payload;
            if (!nextMsg) {
                return;
            }
            state.entities.messages[nextMsg.id] = { ...nextMsg };
        },
        updateMessageStatus: (state, action) => {
            const { id, newStatus, status, msgId, seq } = action.payload;
            const existing = state.entities.messages[id];
            if (!existing) {
                return;
            }
            const resolvedStatus = newStatus || status || existing.status;
            const numSeq = Number(seq || 0);
            state.entities.messages[id] = {
                ...existing,
                status: resolvedStatus,
                serverMsgId: msgId && String(msgId) !== '0' ? String(msgId) : existing.serverMsgId,
                seq: numSeq > 0 ? numSeq : existing.seq
            };
            const session = existing.sessionId ? state.entities.sessions[existing.sessionId] : null;
            if (session && numSeq > Number(session.localSeq || 0)) {
                session.localSeq = numSeq;
            }
        },
        deleteMessage: (state, action) => {
            const { id, sessionId } = action.payload;
            const session = state.entities.sessions[sessionId];
            if (session?.messages) {
                session.messages = session.messages.filter((item) => item !== id);
            }
            delete state.entities.messages[id];
        },
        loadUserFriend: (state, action) => {
            state.userFriends = action.payload;
        },
        loadUserGroup: (state, action) => {
            state.userGroups = action.payload;
        },
        addUploadProgress: (state, action) => {
            const { progressId, progressInfo } = action.payload;
            state.uploadProgress[progressId] = progressInfo;
        },
        updateUploadProgress: (state, action) => {
            const { progressId, progress } = action.payload;
            const progressInfo = state.uploadProgress[progressId];
            if (progressInfo) {
                const totalSize = progressInfo.totalSize;
                const newProgress = progressInfo.progress + progress;
                state.uploadProgress[progressId] = {
                    totalSize: totalSize,
                    progress: newProgress,
                    percentage: (newProgress / totalSize) * 100
                };
            }
        },
        startVoiceCall: (state, action) => {
            const { sessionId, callOperation, callType } = action.payload;
            if (state.voiceCall.visible) {
                message.info('正在通话中...');
                return;
            }
            state.voiceCall = {
                ...state.voiceCall,
                visible: true,
                sessionId: sessionId,
                callOperation: callOperation,
                callType: callType
            };
        },
        stopVoiceCall: (state) => {
            state.voiceCall = {
                ...state.voiceCall,
                visible: false,
                sessionId: null,
                callOperation: null,
                callType: null
            };
        }
    }
});

export const {
    reset,
    switchPanel,
    setUserInfo,
    loadSession,
    addSession,
    selectSession,
    removeSession,
    loadMessage,
    addMessage,
    mergeSyncedMessages,
    updateMessage,
    updateMessageStatus,
    deleteMessage,
    loadUserFriend,
    loadUserGroup,
    addUploadProgress,
    updateUploadProgress,
    startVoiceCall,
    stopVoiceCall
} = chatSlice.actions;

export default chatSlice.reducer;
