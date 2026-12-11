import { Flex, Layout } from "antd";
import React, { useCallback, useEffect, useRef, useState } from 'react';
import { useDispatch, useSelector } from 'react-redux';
import { fetchMessageByUserSessionId } from '../../../api/ApiService';
import ChatItemFooter from '../../../components/chat-item-footer';
import MessageList from '../../../components/message-list';
import { DEFAULT_FIRST_ITEM_INDEX, loadMessage } from '../../../redux/slices/chatSlice';
import './index.less';
import ChatItemRightClickMenu from "../../../components/chat-item-right-click-menu";
import ChatItemContentFooter from "../../../components/chat-item-content-footer";

const { Content } = Layout;
const PAGE_SIZE = 20;

const ChatItem = React.memo(({ sessionId }) => {
    const userInfo = useSelector((state) => state.chat.userInfo) || {};
    const session = useSelector((state) => state.chat.entities.sessions[sessionId]);
    const dispatch = useDispatch();

    const prevMsgId = session?.prevMsgId;
    const messages = session?.messages || [];
    const firstItemIndex = session?.firstItemIndex ?? DEFAULT_FIRST_ITEM_INDEX;
    const hasMore = session?.hasMore !== undefined ? session.hasMore : true;
    const messageInit = Boolean(session?.messageInit);

    const loadingMoreRef = useRef(false);
    const [loadingMore, setLoadingMore] = useState(false);

    const [contentFooter, setContentFooter] = useState({
        height: 0,
        attr: null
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
                    total > 0
                        ? total > messageList.length
                        : messageList.length >= PAGE_SIZE;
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

    // 向上滚动加载更早的历史消息（带并发互斥锁与 hasMore 守卫）
    const loadMoreData = useCallback(async () => {
        if (loadingMoreRef.current || !hasMore || !prevMsgId) {
            return;
        }
        loadingMoreRef.current = true;
        setLoadingMore(true);
        try {
            const data = await fetchMessageByUserSessionId(sessionId, prevMsgId, 1, PAGE_SIZE);
            const messageList = data?.list || [];
            const total = Number(data?.total || 0);
            const nextHasMore =
                total > 0
                    ? total > messageList.length
                    : messageList.length >= PAGE_SIZE;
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
        } catch (err) {
            console.error('[ChatItem] loadMoreData failed:', err);
        } finally {
            loadingMoreRef.current = false;
            setLoadingMore(false);
        }
    }, [dispatch, hasMore, prevMsgId, sessionId, userInfo.id]);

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

    const handleBeforeRightMenu = useCallback(() => {
        setRightMenu({
            visible: false,
            x: 0,
            y: 0,
            messageId: null,
            index: null
        });
    }, []);

    const handleAfterRightMenu = useCallback(() => {
        // react-virtuoso 自动通过 ResizeObserver 重排，无需清除高度缓存
    }, []);

    const openContentFooter = useCallback((attr, footerHeight = 64) => {
        setContentFooter({
            height: footerHeight,
            attr
        });
    }, []);

    const closeContentFooter = useCallback(() => {
        setContentFooter({
            height: 0,
            attr: null
        });
    }, []);

    if (!session) {
        return null;
    }

    return (
        <>
            <div style={{ width: '100%', height: '100%' }}>
                <Content style={{ height: '100%' }}>
                    <Layout style={{ height: '100%' }}>
                        {/* 聊天内容展示 */}
                        <Content
                            onContextMenu={(event) => event.preventDefault()}
                            className="content-chat"
                            style={{ height: '62%' }}
                        >
                            <Flex flex={1} style={{ height: '100%', minHeight: 0 }} vertical>
                                <MessageList
                                    messages={messages}
                                    firstItemIndex={firstItemIndex}
                                    hasMore={hasMore}
                                    loadingMore={loadingMore}
                                    ready={messageInit}
                                    onLoadMore={loadMoreData}
                                    onMessageContextMenu={handleContextMenu}
                                />
                                {contentFooter.height > 0 && (
                                    <div
                                        style={{
                                            height: contentFooter.height,
                                            flexShrink: 0,
                                            boxShadow: '0 -5px 10px rgba(0, 0, 0, 0.06)',
                                            textAlign: 'center'
                                        }}
                                    >
                                        <ChatItemContentFooter
                                            messageId={contentFooter.attr}
                                            closeContentFooter={closeContentFooter}
                                        />
                                    </div>
                                )}
                            </Flex>
                        </Content>
                        <Content style={{ height: '38%' }}>
                            <ChatItemFooter
                                session={session}
                                messageId={contentFooter.attr}
                                closeContentFooter={closeContentFooter}
                            />
                        </Content>
                    </Layout>
                </Content>
                {rightMenu.visible && (
                    <ChatItemRightClickMenu
                        messageId={rightMenu.messageId}
                        index={rightMenu.index}
                        sessionId={sessionId}
                        x={rightMenu.x}
                        y={rightMenu.y}
                        openContentFooter={openContentFooter}
                        onBefore={handleBeforeRightMenu}
                        onAfter={handleAfterRightMenu}
                        close={handleRightMenuClose}
                    />
                )}
            </div>
        </>
    );
});

export default ChatItem;
