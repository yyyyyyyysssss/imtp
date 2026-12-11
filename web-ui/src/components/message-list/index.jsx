import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Virtuoso } from 'react-virtuoso';
import { Spin } from 'antd';
import { DownOutlined } from '@ant-design/icons';
import Message from '../message';
import reduxStore from '../../redux/store';
import { DEFAULT_FIRST_ITEM_INDEX } from '../../redux/slices/chatSlice';
import './index.less';

const VirtuosoHeader = ({ context }) => {
    const { loadingMore, hasMore, hasMessages } = context || {};
    if (loadingMore) {
        return (
            <div className="message-list-header">
                <Spin size="small" />
                <span className="message-list-header-text">加载历史消息...</span>
            </div>
        );
    }
    if (!hasMore && hasMessages) {
        return (
            <div className="message-list-header">
                <span className="message-list-header-text">没有更多消息了</span>
            </div>
        );
    }
    return <div className="message-list-spacer" />;
};

const VirtuosoFooter = () => <div className="message-list-spacer" />;

const VIRTUOSO_COMPONENTS = {
    Header: VirtuosoHeader,
    Footer: VirtuosoFooter
};

const MessageList = React.memo(
    ({
        sessionId,
        messages = [],
        firstItemIndex = DEFAULT_FIRST_ITEM_INDEX,
        hasMore = true,
        loadingMore = false,
        ready = false,
        onLoadMore,
        onMessageContextMenu,
        onQuoteMessage
    }) => {
        const virtuosoRef = useRef(null);
        const scrollerElRef = useRef(null);
        const isAtBottomRef = useRef(true);
        const revealedRef = useRef(false);
        const loadMoreArmedRef = useRef(false);
        const revealDebounceTimerRef = useRef(null);
        const revealCapTimerRef = useRef(null);
        const armTimerRef = useRef(null);

        const [isRevealed, setIsRevealed] = useState(false);
        const [isAtBottom, setIsAtBottom] = useState(true);
        const [newIncomingCount, setNewIncomingCount] = useState(0);

        const prevTailIdRef = useRef(
            messages.length > 0 ? messages[messages.length - 1] : null
        );
        const mountedReadyRef = useRef(ready);

        // 列表挂载时直接定位到最后一条
        const initialTopMostItemIndex = useMemo(() => {
            if (messages.length === 0) {
                return 0;
            }
            return {
                index: messages.length - 1,
                align: 'end'
            };
            // 仅在 ready 从 false -> true 时计算一次初始位置
            // eslint-disable-next-line react-hooks/exhaustive-deps
        }, [ready]);

        const snapToBottomSync = useCallback(() => {
            virtuosoRef.current?.scrollToIndex({
                index: 'LAST',
                align: 'end',
                behavior: 'auto'
            });
            const scroller = scrollerElRef.current;
            if (scroller) {
                scroller.scrollTop = scroller.scrollHeight;
            }
        }, []);

        const clearRevealTimers = useCallback(() => {
            if (revealDebounceTimerRef.current) {
                clearTimeout(revealDebounceTimerRef.current);
                revealDebounceTimerRef.current = null;
            }
            if (revealCapTimerRef.current) {
                clearTimeout(revealCapTimerRef.current);
                revealCapTimerRef.current = null;
            }
            if (armTimerRef.current) {
                clearTimeout(armTimerRef.current);
                armTimerRef.current = null;
            }
        }, []);

        const completeReveal = useCallback(() => {
            if (revealedRef.current) {
                return;
            }
            if (revealDebounceTimerRef.current) {
                clearTimeout(revealDebounceTimerRef.current);
                revealDebounceTimerRef.current = null;
            }
            if (revealCapTimerRef.current) {
                clearTimeout(revealCapTimerRef.current);
                revealCapTimerRef.current = null;
            }
            snapToBottomSync();
            requestAnimationFrame(() => {
                snapToBottomSync();
                revealedRef.current = true;
                setIsRevealed(true);
                armTimerRef.current = setTimeout(() => {
                    loadMoreArmedRef.current = true;
                }, 150);
            });
        }, [snapToBottomSync]);

        const scrollToBottom = useCallback((behavior = 'auto') => {
            setNewIncomingCount(0);
            requestAnimationFrame(() => {
                virtuosoRef.current?.scrollToIndex({
                    index: 'LAST',
                    align: 'end',
                    behavior
                });
                if (behavior === 'auto' && scrollerElRef.current) {
                    scrollerElRef.current.scrollTop = scrollerElRef.current.scrollHeight;
                }
            });
        }, []);

        // 首屏隐式贴底：列表以不可见态完成首轮真实高度测量与底对齐，稳定后再瞬间展示，避免顶部闪烁
        useEffect(() => {
            clearRevealTimers();
            if (!ready) {
                revealedRef.current = false;
                loadMoreArmedRef.current = false;
                setIsRevealed(false);
                return;
            }
            if (messages.length === 0) {
                revealedRef.current = true;
                loadMoreArmedRef.current = true;
                setIsRevealed(true);
                return;
            }
            revealedRef.current = false;
            loadMoreArmedRef.current = false;
            setIsRevealed(false);

            const rafId = requestAnimationFrame(() => {
                snapToBottomSync();
                // 若高度已稳定（无额外测量变化），约 2 帧后直接展示
                revealDebounceTimerRef.current = setTimeout(completeReveal, 36);
            });
            // 最长等待兜底，避免慢图或极端场景长时间隐藏
            revealCapTimerRef.current = setTimeout(completeReveal, 140);

            return () => {
                cancelAnimationFrame(rafId);
                clearRevealTimers();
            };
            // 仅在 ready 状态变化时执行首屏隐式贴底流程
            // eslint-disable-next-line react-hooks/exhaustive-deps
        }, [ready]);

        // 首屏展示前，若 Virtuoso 实测总高度发生变化，立即重新贴底并顺延稳定窗口
        const handleTotalListHeightChanged = useCallback(() => {
            if (!ready || revealedRef.current) {
                return;
            }
            snapToBottomSync();
            if (revealDebounceTimerRef.current) {
                clearTimeout(revealDebounceTimerRef.current);
            }
            revealDebounceTimerRef.current = setTimeout(completeReveal, 36);
        }, [ready, snapToBottomSync, completeReveal]);

        const handleScrollerRef = useCallback((el) => {
            scrollerElRef.current = el || null;
        }, []);

        // 区分“头部加载历史”和“尾部新增消息”：
        // - 自己发出的消息：无论当前是否滚离底部，立即滚动到底部
        // - 对方发来的消息：在底部时由 followOutput 自动粘底；滚离底部时累加未读提示计数
        useEffect(() => {
            if (!ready) {
                return;
            }
            const currentTailId = messages.length > 0 ? messages[messages.length - 1] : null;
            if (!mountedReadyRef.current) {
                mountedReadyRef.current = true;
                prevTailIdRef.current = currentTailId;
                return;
            }
            const prevTailId = prevTailIdRef.current;
            prevTailIdRef.current = currentTailId;

            if (!currentTailId || String(currentTailId) === String(prevTailId)) {
                return;
            }

            const entities = reduxStore.getState().chat.entities.messages || {};
            const tailMsg = entities[currentTailId];
            if (tailMsg?.self) {
                scrollToBottom('auto');
                return;
            }

            if (revealedRef.current && !isAtBottomRef.current) {
                let appended = 1;
                if (prevTailId !== null && prevTailId !== undefined) {
                    const prevIdx = messages.findIndex((id) => String(id) === String(prevTailId));
                    if (prevIdx >= 0 && prevIdx < messages.length - 1) {
                        appended = messages.length - 1 - prevIdx;
                    }
                }
                setNewIncomingCount((prev) => prev + appended);
            }
        }, [messages, ready, scrollToBottom]);

        const handleAtBottomStateChange = useCallback((atBottom) => {
            isAtBottomRef.current = atBottom;
            setIsAtBottom(atBottom);
            if (atBottom) {
                setNewIncomingCount(0);
            }
        }, []);

        const handleStartReached = useCallback(() => {
            if (!ready || !loadMoreArmedRef.current || !hasMore || loadingMore || messages.length === 0) {
                return;
            }
            onLoadMore?.();
        }, [ready, hasMore, loadingMore, messages.length, onLoadMore]);

        const handleAtTopStateChange = useCallback(
            (atTop) => {
                if (atTop) {
                    handleStartReached();
                }
            },
            [handleStartReached]
        );

        const handleFollowOutput = useCallback((atBottom) => {
            // 使用 'auto'（瞬时定位）而非 'smooth'，避免高频消息到达时平滑动画滞后掉队
            return atBottom ? 'auto' : false;
        }, []);

        const computeItemKey = useCallback((_index, messageId) => {
            return String(messageId);
        }, []);

        const renderItem = useCallback(
            (index, messageId) => {
                if (!messageId) {
                    return null;
                }
                const localIndex = index - firstItemIndex;
                const prevMessageId = localIndex > 0 ? messages[localIndex - 1] : null;
                return (
                    <div className="chat-item">
                        <Message
                            sessionId={sessionId}
                            messageId={messageId}
                            prevMessageId={prevMessageId}
                            onQuote={onQuoteMessage}
                            onContextMenu={(event) =>
                                onMessageContextMenu?.(event, messageId, localIndex)
                            }
                        />
                    </div>
                );
            },
            [sessionId, messages, onMessageContextMenu, onQuoteMessage, firstItemIndex]
        );

        const virtuosoContext = useMemo(
            () => ({
                loadingMore,
                hasMore,
                hasMessages: messages.length > 0
            }),
            [loadingMore, hasMore, messages.length]
        );

        if (!ready) {
            return (
                <div className="message-list-wrapper message-list-loading">
                    <Spin />
                </div>
            );
        }

        const showScrollButton = isRevealed && (!isAtBottom || newIncomingCount > 0);

        return (
            <div className="message-list-wrapper">
                <Virtuoso
                    ref={virtuosoRef}
                    scrollerRef={handleScrollerRef}
                    className={
                        isRevealed
                            ? 'message-list-scroller'
                            : 'message-list-scroller message-list-scroller--hidden'
                    }
                    style={{ height: '100%', width: '100%' }}
                    data={messages}
                    firstItemIndex={firstItemIndex}
                    initialTopMostItemIndex={initialTopMostItemIndex}
                    computeItemKey={computeItemKey}
                    itemContent={renderItem}
                    context={virtuosoContext}
                    components={VIRTUOSO_COMPONENTS}
                    totalListHeightChanged={handleTotalListHeightChanged}
                    startReached={handleStartReached}
                    atTopThreshold={60}
                    atTopStateChange={handleAtTopStateChange}
                    atBottomThreshold={60}
                    atBottomStateChange={handleAtBottomStateChange}
                    followOutput={handleFollowOutput}
                    increaseViewportBy={{ top: 240, bottom: 240 }}
                    defaultItemHeight={68}
                />

                {showScrollButton && (
                    <button
                        type="button"
                        className="message-list-scroll-bottom-btn"
                        onClick={() => scrollToBottom('smooth')}
                    >
                        <DownOutlined className="message-list-scroll-bottom-icon" />
                        <span>
                            {newIncomingCount > 0
                                ? `${newIncomingCount > 99 ? '99+' : newIncomingCount} 条新消息`
                                : '回到底部'}
                        </span>
                    </button>
                )}
            </div>
        );
    }
);

export default MessageList;
