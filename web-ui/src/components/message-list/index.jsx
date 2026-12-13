import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Virtuoso } from 'react-virtuoso';
import { Spin, message as antdMessage } from 'antd';
import { DownOutlined } from '@ant-design/icons';
import Message from '../message';
import reduxStore from '../../redux/store';
import { DEFAULT_FIRST_ITEM_INDEX } from '../../redux/slices/chatSlice';
import './index.less';

// 按会话记忆滚动位置（切换会话后切回精准恢复，刷新页面自然清空）
const sessionScrollCache = new Map();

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

const VIRTUOSO_COMPONENTS = {
    Header: VirtuosoHeader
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
        onOpenQuoteContext,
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
        const [highlightedMessageId, setHighlightedMessageId] = useState(null);
        const [scrollerEl, setScrollerEl] = useState(null);
        const highlightTimerRef = useRef(null);
        const jumpingRef = useRef(false);
        const jumpTokenRef = useRef(0);
        const jumpSettleTimerRef = useRef(null);
        const jumpFinalSettleTimerRef = useRef(null);
        const jumpReleaseTimerRef = useRef(null);

        const prevTailIdRef = useRef(
            messages.length > 0 ? messages[messages.length - 1] : null
        );
        const mountedReadyRef = useRef(ready);

        // 若该会话此前滚离底部并被切走，计算精确恢复锚点（消息 ID + 视口内像素偏移）
        const restoreTargetRef = useRef(null);
        const initialTopMostItemIndex = useMemo(() => {
            if (messages.length === 0) {
                restoreTargetRef.current = null;
                return 0;
            }
            const saved = sessionScrollCache.get(String(sessionId));
            if (saved && !saved.atBottom && saved.anchorMessageId) {
                const anchorIdx = messages.findIndex(
                    (id) => String(id) === String(saved.anchorMessageId)
                );
                if (anchorIdx >= 0) {
                    restoreTargetRef.current = {
                        index: anchorIdx,
                        messageId: saved.anchorMessageId,
                        offsetTop: Number(saved.anchorOffsetTop || 0)
                    };
                    return {
                        index: anchorIdx,
                        align: 'start'
                    };
                }
            }
            restoreTargetRef.current = null;
            return {
                index: messages.length - 1,
                align: 'end'
            };
            // 仅在 ready 变为 true 时计算一次初始位置
            // eslint-disable-next-line react-hooks/exhaustive-deps
        }, [ready]);

        const saveCurrentScrollPosition = useCallback(() => {
            if (!revealedRef.current || !sessionId) {
                return;
            }
            const key = String(sessionId);
            if (isAtBottomRef.current) {
                sessionScrollCache.set(key, { atBottom: true });
                return;
            }
            const scroller = scrollerElRef.current;
            if (!scroller) {
                return;
            }
            const scrollerRect = scroller.getBoundingClientRect();
            const nodes = scroller.querySelectorAll('[data-msg-id]');
            for (let i = 0; i < nodes.length; i++) {
                const elRect = nodes[i].getBoundingClientRect();
                if (elRect.bottom > scrollerRect.top + 4) {
                    sessionScrollCache.set(key, {
                        atBottom: false,
                        anchorMessageId: nodes[i].getAttribute('data-msg-id'),
                        anchorOffsetTop: elRect.top - scrollerRect.top,
                        scrollTop: scroller.scrollTop
                    });
                    return;
                }
            }
        }, [sessionId]);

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

        const snapToRestoreSync = useCallback(() => {
            const target = restoreTargetRef.current;
            if (!target) {
                snapToBottomSync();
                return;
            }
            const scroller = scrollerElRef.current;
            if (scroller && target.messageId) {
                const targetId = String(target.messageId);
                const nodes = scroller.querySelectorAll('[data-msg-id]');
                for (let i = 0; i < nodes.length; i++) {
                    if (nodes[i].getAttribute('data-msg-id') === targetId) {
                        const scrollerRect = scroller.getBoundingClientRect();
                        const elRect = nodes[i].getBoundingClientRect();
                        const desiredTop =
                            scroller.scrollTop +
                            (elRect.top - scrollerRect.top) -
                            target.offsetTop;
                        scroller.scrollTop = Math.max(0, desiredTop);
                        return;
                    }
                }
            }
            virtuosoRef.current?.scrollToIndex({
                index: target.index,
                align: 'start',
                behavior: 'auto'
            });
        }, [snapToBottomSync]);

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
            snapToRestoreSync();
            requestAnimationFrame(() => {
                snapToRestoreSync();
                if (restoreTargetRef.current) {
                    const scroller = scrollerElRef.current;
                    const atBottomNow = scroller
                        ? scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight <= 60
                        : false;
                    isAtBottomRef.current = atBottomNow;
                    setIsAtBottom(atBottomNow);
                }
                revealedRef.current = true;
                setIsRevealed(true);
                armTimerRef.current = setTimeout(() => {
                    loadMoreArmedRef.current = true;
                }, 150);
            });
        }, [snapToRestoreSync]);

        const scrollToBottom = useCallback(
            (behavior = 'auto') => {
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
                    if (sessionId) {
                        sessionScrollCache.set(String(sessionId), { atBottom: true });
                    }
                });
            },
            [sessionId]
        );

        // 首屏隐式定位：未滚离则贴底，有记忆位置则精准恢复到原消息偏移，稳定后再展示避免闪烁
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
                snapToRestoreSync();
                revealDebounceTimerRef.current = setTimeout(completeReveal, 36);
            });
            revealCapTimerRef.current = setTimeout(completeReveal, 140);

            return () => {
                cancelAnimationFrame(rafId);
                clearRevealTimers();
            };
            // 仅在 ready 状态变化时执行首屏定位流程
            // eslint-disable-next-line react-hooks/exhaustive-deps
        }, [ready]);

        const handleTotalListHeightChanged = useCallback(() => {
            if (!ready || revealedRef.current) {
                return;
            }
            snapToRestoreSync();
            if (revealDebounceTimerRef.current) {
                clearTimeout(revealDebounceTimerRef.current);
            }
            revealDebounceTimerRef.current = setTimeout(completeReveal, 36);
        }, [ready, snapToRestoreSync, completeReveal]);

        const handleScrollerRef = useCallback((el) => {
            const next = el || null;
            scrollerElRef.current = next;
            setScrollerEl((prev) => (prev === next ? prev : next));
        }, []);

        // 实时记录滚动位置 & 组件卸载时兜底保存
        useEffect(() => {
            if (!scrollerEl) {
                return undefined;
            }
            const onScroll = () => {
                saveCurrentScrollPosition();
            };
            scrollerEl.addEventListener('scroll', onScroll, { passive: true });
            return () => {
                saveCurrentScrollPosition();
                scrollerEl.removeEventListener('scroll', onScroll);
            };
        }, [scrollerEl, saveCurrentScrollPosition]);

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

        const handleAtBottomStateChange = useCallback(
            (atBottom) => {
                isAtBottomRef.current = atBottom;
                setIsAtBottom(atBottom);
                if (atBottom) {
                    setNewIncomingCount(0);
                    if (revealedRef.current && sessionId) {
                        sessionScrollCache.set(String(sessionId), { atBottom: true });
                    }
                }
            },
            [sessionId]
        );

        const handleStartReached = useCallback(() => {
            if (
                !ready ||
                !loadMoreArmedRef.current ||
                jumpingRef.current ||
                !hasMore ||
                loadingMore ||
                messages.length === 0
            ) {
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
            return atBottom ? 'auto' : false;
        }, []);

        const computeItemKey = useCallback((_index, messageId) => {
            return String(messageId);
        }, []);

        const findQuotedIndexInState = useCallback(
            (quote) => {
                const state = reduxStore.getState().chat;
                const sessionMsgs = state.entities.sessions[sessionId]?.messages || [];
                const msgEntities = state.entities.messages || {};
                if (!sessionMsgs.length || !quote) {
                    return { index: -1, messageId: null };
                }
                if (quote.id !== undefined && quote.id !== null && String(quote.id) !== '') {
                    const targetIdStr = String(quote.id);
                    for (let i = sessionMsgs.length - 1; i >= 0; i--) {
                        const mid = sessionMsgs[i];
                        const m = msgEntities[mid];
                        if (
                            String(mid) === targetIdStr ||
                            (m?.serverMsgId && String(m.serverMsgId) === targetIdStr)
                        ) {
                            return { index: i, messageId: mid };
                        }
                    }
                }
                const quoteSeq = Number(quote.seq || 0);
                if (quoteSeq > 0) {
                    for (let i = sessionMsgs.length - 1; i >= 0; i--) {
                        const mid = sessionMsgs[i];
                        const m = msgEntities[mid];
                        if (Number(m?.seq || 0) === quoteSeq) {
                            return { index: i, messageId: mid };
                        }
                    }
                }
                return { index: -1, messageId: null };
            },
            [sessionId]
        );

        const centerMessageInDom = useCallback((index, messageId) => {
            const scroller = scrollerElRef.current;
            if (scroller && messageId !== null && messageId !== undefined) {
                const targetId = String(messageId);
                const nodes = scroller.querySelectorAll('[data-msg-id]');
                for (let i = 0; i < nodes.length; i++) {
                    if (nodes[i].getAttribute('data-msg-id') === targetId) {
                        const scrollerRect = scroller.getBoundingClientRect();
                        const elRect = nodes[i].getBoundingClientRect();
                        const desiredTop =
                            scroller.scrollTop +
                            (elRect.top - scrollerRect.top) -
                            Math.max(0, (scrollerRect.height - elRect.height) / 2);
                        scroller.scrollTop = Math.max(0, desiredTop);
                        return true;
                    }
                }
            }
            virtuosoRef.current?.scrollToIndex({
                index,
                align: 'center',
                behavior: 'auto'
            });
            return false;
        }, []);

        // 方案一（Web 端）：
        // - 内存中已加载：主窗口瞬时精准居中 + 高亮
        // - 未加载（历史久远）：主窗口保持不动，右侧抽屉加载前后上下文
        const handleJumpToQuote = useCallback(
            (quote) => {
                if (!quote) {
                    return;
                }
                const hit = findQuotedIndexInState(quote);
                if (hit.index < 0) {
                    const hasKey =
                        (quote.id !== undefined && quote.id !== null && String(quote.id) !== '') ||
                        Number(quote.seq || 0) > 0;
                    if (!hasKey) {
                        antdMessage.info('该引用消息缺少定位标识');
                        return;
                    }
                    onOpenQuoteContext?.(quote);
                    return;
                }

                const token = ++jumpTokenRef.current;
                jumpingRef.current = true;
                if (jumpSettleTimerRef.current) {
                    clearTimeout(jumpSettleTimerRef.current);
                    jumpSettleTimerRef.current = null;
                }
                if (jumpFinalSettleTimerRef.current) {
                    clearTimeout(jumpFinalSettleTimerRef.current);
                    jumpFinalSettleTimerRef.current = null;
                }
                if (jumpReleaseTimerRef.current) {
                    clearTimeout(jumpReleaseTimerRef.current);
                    jumpReleaseTimerRef.current = null;
                }
                if (highlightTimerRef.current) {
                    clearTimeout(highlightTimerRef.current);
                }
                setHighlightedMessageId(hit.messageId);

                if (!centerMessageInDom(hit.index, hit.messageId)) {
                    requestAnimationFrame(() => {
                        if (token !== jumpTokenRef.current) {
                            return;
                        }
                        centerMessageInDom(hit.index, hit.messageId);
                        jumpSettleTimerRef.current = setTimeout(() => {
                            if (token === jumpTokenRef.current) {
                                centerMessageInDom(hit.index, hit.messageId);
                            }
                        }, 90);
                        jumpFinalSettleTimerRef.current = setTimeout(() => {
                            if (token === jumpTokenRef.current) {
                                centerMessageInDom(hit.index, hit.messageId);
                            }
                        }, 210);
                    });
                }

                jumpReleaseTimerRef.current = setTimeout(() => {
                    if (token === jumpTokenRef.current) {
                        jumpingRef.current = false;
                        saveCurrentScrollPosition();
                    }
                }, 320);

                highlightTimerRef.current = setTimeout(() => {
                    setHighlightedMessageId(null);
                    highlightTimerRef.current = null;
                }, 1600);
            },
            [findQuotedIndexInState, onOpenQuoteContext, centerMessageInDom, saveCurrentScrollPosition]
        );

        useEffect(() => {
            return () => {
                if (highlightTimerRef.current) {
                    clearTimeout(highlightTimerRef.current);
                }
                if (jumpSettleTimerRef.current) {
                    clearTimeout(jumpSettleTimerRef.current);
                }
                if (jumpFinalSettleTimerRef.current) {
                    clearTimeout(jumpFinalSettleTimerRef.current);
                }
                if (jumpReleaseTimerRef.current) {
                    clearTimeout(jumpReleaseTimerRef.current);
                }
            };
        }, []);

        const renderItem = useCallback(
            (index, messageId) => {
                if (!messageId) {
                    return null;
                }
                const localIndex = index - firstItemIndex;
                const prevMessageId = localIndex > 0 ? messages[localIndex - 1] : null;
                return (
                    <div className="chat-item" data-msg-id={String(messageId)}>
                        <Message
                            sessionId={sessionId}
                            messageId={messageId}
                            prevMessageId={prevMessageId}
                            localIndex={localIndex}
                            onQuote={onQuoteMessage}
                            onJumpToQuote={handleJumpToQuote}
                            highlighted={
                                highlightedMessageId !== null &&
                                String(highlightedMessageId) === String(messageId)
                            }
                            onContextMenu={onMessageContextMenu}
                        />
                    </div>
                );
            },
            [
                sessionId,
                messages,
                onMessageContextMenu,
                onQuoteMessage,
                handleJumpToQuote,
                highlightedMessageId,
                firstItemIndex
            ]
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
                    increaseViewportBy={{ top: 600, bottom: 600 }}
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
