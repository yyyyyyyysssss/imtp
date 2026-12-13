import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Tooltip } from 'antd';
import { PhoneOutlined, VideoCameraOutlined } from '@ant-design/icons';
import SmartAvatar from '../../../components/smart-avatar';
import { useDispatch, useSelector } from 'react-redux';
import reduxStore from '../../../redux/store';
import { fetchMessageByUserSessionId } from '../../../api/ApiService';
import ChatItemFooter from '../../../components/chat-item-footer';
import MessageList from '../../../components/message-list';
import QuoteContextDrawer from '../../../components/quote-context-drawer';
import {
    DEFAULT_FIRST_ITEM_INDEX,
    loadMessage,
    startVoiceCall
} from '../../../redux/slices/chatSlice';
import { CallOperation, CallType, DeliveryMethod } from '../../../enum';
import './index.less';
import ChatItemRightClickMenu from '../../../components/chat-item-right-click-menu';

const PAGE_SIZE = 20;

const ChatItem = React.memo(({ sessionId }) => {
    const userInfo = useSelector((state) => state.chat.userInfo) || {};
    const session = useSelector((state) => state.chat.entities.sessions[sessionId]);
    const dispatch = useDispatch();

    const prevMsgId = session?.prevMsgId;
    const oldestSeq = Number(session?.oldestSeq || 0);
    const messages = session?.messages || [];
    const firstItemIndex = session?.firstItemIndex ?? DEFAULT_FIRST_ITEM_INDEX;
    const hasMore = session?.hasMore !== undefined ? session.hasMore : true;
    const messageInit = Boolean(session?.messageInit);

    const loadingMoreRef = useRef(false);
    const [loadingMore, setLoadingMore] = useState(false);

    const [quoteMessageId, setQuoteMessageId] = useState(null);
    const [contextDrawerState, setContextDrawerState] = useState({
        open: false,
        quote: null
    });

    // 初始加载会话历史消息
    useEffect(() => {
        if (!session || session.messageInit) {
            return;
        }
        let cancelled = false;
        const fetchData = async () => {
            try {
                const data = await fetchMessageByUserSessionId(sessionId, null, 1, PAGE_SIZE);
                if (cancelled) {
                    return;
                }
                const messageList = data?.list || [];
                const total = Number(data?.total || 0);
                const nextHasMore =
                    total > 0 ? total > messageList.length : messageList.length >= PAGE_SIZE;
                const newMessageList = messageList.map((item) => ({
                    ...item,
                    self: String(userInfo.id) === String(item.senderUserId)
                }));
                dispatch(
                    loadMessage({
                        sessionId,
                        messages: newMessageList,
                        more: false,
                        hasMore: nextHasMore
                    })
                );
            } catch (err) {
                console.error('[ChatItem] initial message load failed:', err);
            }
        };
        fetchData();
        return () => {
            cancelled = true;
        };
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [sessionId]);

    // 向上滚动加载更早的历史消息
    const loadMoreData = useCallback(async () => {
        const latestSession = reduxStore.getState().chat.entities.sessions[sessionId];
        const curHasMore = latestSession?.hasMore !== undefined ? latestSession.hasMore : hasMore;
        const curOldestSeq = Number(latestSession?.oldestSeq || oldestSeq || 0);
        const curPrevMsgId = latestSession?.prevMsgId || prevMsgId;
        if (loadingMoreRef.current || !curHasMore || (!curOldestSeq && !curPrevMsgId)) {
            return 0;
        }
        loadingMoreRef.current = true;
        setLoadingMore(true);
        try {
            const data = await fetchMessageByUserSessionId(
                sessionId,
                curPrevMsgId,
                1,
                PAGE_SIZE,
                curOldestSeq || null
            );
            const messageList = data?.list || [];
            const total = Number(data?.total || 0);
            const nextHasMore =
                total > 0 ? total > messageList.length : messageList.length >= PAGE_SIZE;
            const newMessageList = messageList.map((item) => ({
                ...item,
                self: String(userInfo.id) === String(item.senderUserId)
            }));
            dispatch(
                loadMessage({
                    sessionId,
                    messages: newMessageList,
                    more: true,
                    hasMore: nextHasMore
                })
            );
            return newMessageList.length;
        } catch (err) {
            console.error('[ChatItem] loadMoreData failed:', err);
            return 0;
        } finally {
            loadingMoreRef.current = false;
            setLoadingMore(false);
        }
    }, [dispatch, hasMore, oldestSeq, prevMsgId, sessionId, userInfo.id]);

    // 跨页引用消息：主窗口不动，打开右侧上下文抽屉查看
    const openQuoteContextDrawer = useCallback((quote) => {
        setContextDrawerState({
            open: true,
            quote: { ...quote }
        });
    }, []);

    const closeQuoteContextDrawer = useCallback(() => {
        setContextDrawerState((prev) => ({ ...prev, open: false }));
    }, []);

    // 右键菜单
    const [rightMenu, setRightMenu] = useState({
        visible: false,
        x: 0,
        y: 0,
        messageId: null,
        index: null
    });

    const handleContextMenu = useCallback((event, messageId, index) => {
        event.preventDefault();
        const { clientX, clientY } = event;
        setRightMenu({
            visible: true,
            x: clientX,
            y: clientY,
            messageId,
            index
        });
    }, []);

    const handleRightMenuClose = useCallback(() => {
        setRightMenu({
            visible: false,
            x: 0,
            y: 0,
            messageId: null,
            index: null
        });
    }, []);

    const handleAfterRightMenu = useCallback(() => {}, []);

    const openQuote = useCallback((msgId) => {
        setQuoteMessageId(msgId);
    }, []);

    const closeQuote = useCallback(() => {
        setQuoteMessageId(null);
    }, []);

    const handleStartCall = useCallback(
        (callType) => {
            dispatch(
                startVoiceCall({
                    sessionId: session.id,
                    callOperation: CallOperation.INVITE,
                    callType
                })
            );
        },
        [dispatch, session?.id]
    );

    if (!session) {
        return null;
    }

    const isGroup = session.deliveryMethod === DeliveryMethod.GROUP;

    return (
        <div className="oxygen-chat-room">
            {/* 顶部会话栏 */}
            <header className="oxygen-room-header">
                <div className="oxygen-room-header-left">
                    <SmartAvatar
                        size={38}
                        src={session.avatar}
                        name={session.name}
                        seed={session.id || session.name}
                        shape="square"
                        className="oxygen-room-avatar"
                    />
                    <div className="oxygen-room-title-group">
                        <div className="oxygen-room-title-row">
                            <span className="oxygen-room-title">{session.name}</span>
                            <span className="oxygen-room-tag">{isGroup ? '群聊' : '私聊'}</span>
                        </div>
                    </div>
                </div>

                <div className="oxygen-room-header-actions">
                    <Tooltip title="语音通话">
                        <button
                            type="button"
                            className="oxygen-header-icon-btn"
                            onClick={() => handleStartCall(CallType.VOICE)}
                            aria-label="语音通话"
                        >
                            <PhoneOutlined />
                        </button>
                    </Tooltip>
                    <Tooltip title="视频通话">
                        <button
                            type="button"
                            className="oxygen-header-icon-btn"
                            onClick={() => handleStartCall(CallType.VIDEO)}
                            aria-label="视频通话"
                        >
                            <VideoCameraOutlined />
                        </button>
                    </Tooltip>
                </div>
            </header>

            {/* 消息流主区（占 ~78% 纵向空间） */}
            <div
                className="oxygen-room-messages"
                onContextMenu={(event) => event.preventDefault()}
            >
                <MessageList
                    sessionId={sessionId}
                    messages={messages}
                    firstItemIndex={firstItemIndex}
                    hasMore={hasMore}
                    loadingMore={loadingMore}
                    ready={messageInit}
                    onLoadMore={loadMoreData}
                    onOpenQuoteContext={openQuoteContextDrawer}
                    onMessageContextMenu={handleContextMenu}
                    onQuoteMessage={openQuote}
                />
            </div>

            {/* 底部悬浮输入卡片 */}
            <div className="oxygen-room-composer">
                <ChatItemFooter
                    session={session}
                    messageId={quoteMessageId}
                    closeContentFooter={closeQuote}
                />
            </div>

            {rightMenu.visible && (
                <ChatItemRightClickMenu
                    messageId={rightMenu.messageId}
                    index={rightMenu.index}
                    sessionId={sessionId}
                    x={rightMenu.x}
                    y={rightMenu.y}
                    openContentFooter={openQuote}
                    onBefore={handleRightMenuClose}
                    onAfter={handleAfterRightMenu}
                    close={handleRightMenuClose}
                />
            )}

            <QuoteContextDrawer
                open={contextDrawerState.open}
                session={session}
                userInfo={userInfo}
                quote={contextDrawerState.quote}
                onClose={closeQuoteContextDrawer}
            />
        </div>
    );
});

export default ChatItem;
