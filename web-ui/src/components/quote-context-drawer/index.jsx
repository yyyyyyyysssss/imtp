import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Drawer, Empty, Spin, message as antdMessage } from 'antd';
import { UpOutlined, DownOutlined } from '@ant-design/icons';
import {
    fetchMessageByUserSessionId,
    fetchMessagesAround,
    syncMessages
} from '../../api/ApiService';
import { DeliveryMethod, MessageType } from '../../enum';
import { formatChatDate } from '../../utils';
import SmartAvatar from '../smart-avatar';
import MessageQuote from '../message-quote';
import TextMessage from '../message/text-message';
import ImageMessage from '../message/image-message';
import VideoMessage from '../message/video-message';
import VoiceMessage from '../message/voice-message';
import FileMessage from '../message/file-message';
import VoiceCallMessage from '../message/voice-call-message';
import VideoCallMessage from '../message/video-call-message';
import './index.less';

const TIME_DIVIDER_GAP_MS = 5 * 60 * 1000;
const PAGE_SIZE = 20;

const resolveConversationId = (session, selfUserId) => {
    if (session?.conversationId) {
        return session.conversationId;
    }
    if (!session?.receiverUserId) {
        return null;
    }
    if (session.deliveryMethod === DeliveryMethod.GROUP) {
        return `G:${session.receiverUserId}`;
    }
    if (!selfUserId) {
        return null;
    }
    const u1 = String(selfUserId);
    const u2 = String(session.receiverUserId);
    const le = u1.length !== u2.length ? u1.length < u2.length : u1 <= u2;
    return le ? `S:${u1}_${u2}` : `S:${u2}_${u1}`;
};

const QuoteContextDrawer = React.memo(({ open, session, userInfo, quote, onClose }) => {
    const [messages, setMessages] = useState([]);
    const [loading, setLoading] = useState(false);
    const [loadingOlder, setLoadingOlder] = useState(false);
    const [loadingNewer, setLoadingNewer] = useState(false);
    const [hasOlder, setHasOlder] = useState(false);
    const [hasNewer, setHasNewer] = useState(false);
    const [highlightedId, setHighlightedId] = useState(null);

    const scrollerRef = useRef(null);
    const requestTokenRef = useRef(0);
    const loadingOlderRef = useRef(false);
    const loadingNewerRef = useRef(false);
    const settlingRef = useRef(false);
    const highlightTimerRef = useRef(null);
    const settleTimerRef = useRef(null);
    const messagesRef = useRef([]);
    messagesRef.current = messages;

    const sessionId = session?.id;
    const isGroup = session?.deliveryMethod === DeliveryMethod.GROUP;

    const formatItem = useCallback(
        (item) => ({
            ...item,
            seq: Number(item.seq || 0),
            timestamp: item.timestamp || item.sendTime,
            self: String(userInfo?.id) === String(item.senderUserId)
        }),
        [userInfo?.id]
    );

    const centerTargetMessage = useCallback((targetId) => {
        const scroller = scrollerRef.current;
        if (!scroller || targetId === null || targetId === undefined) {
            return;
        }
        const idStr = String(targetId);
        const nodes = scroller.querySelectorAll('[data-ctx-msg-id]');
        for (let i = 0; i < nodes.length; i++) {
            if (nodes[i].getAttribute('data-ctx-msg-id') === idStr) {
                const scrollerRect = scroller.getBoundingClientRect();
                const elRect = nodes[i].getBoundingClientRect();
                const desiredTop =
                    scroller.scrollTop +
                    (elRect.top - scrollerRect.top) -
                    Math.max(0, (scrollerRect.height - elRect.height) / 2);
                scroller.scrollTop = Math.max(0, desiredTop);
                return;
            }
        }
    }, []);

    const flashHighlight = useCallback((targetId) => {
        if (highlightTimerRef.current) {
            clearTimeout(highlightTimerRef.current);
        }
        setHighlightedId(targetId);
        highlightTimerRef.current = setTimeout(() => {
            setHighlightedId(null);
            highlightTimerRef.current = null;
        }, 1800);
    }, []);

    const loadAroundQuote = useCallback(
        async (targetQuote) => {
            if (!sessionId || !targetQuote) {
                return;
            }
            const targetSeq = Number(targetQuote.seq || 0) || null;
            const targetMsgId = targetQuote.id || null;
            if (!targetSeq && !targetMsgId) {
                antdMessage.info('该引用消息缺少定位标识');
                return;
            }

            const token = ++requestTokenRef.current;
            settlingRef.current = true;
            setLoading(true);
            try {
                const resp = await fetchMessagesAround(sessionId, targetSeq, targetMsgId, 15, 15);
                if (token !== requestTokenRef.current) {
                    return;
                }
                const list = (resp?.messages || [])
                    .map(formatItem)
                    .sort((a, b) => Number(a.seq || 0) - Number(b.seq || 0));

                setMessages(list);
                setHasOlder(Boolean(resp?.hasOlder));
                setHasNewer(Boolean(resp?.hasNewer));

                if (list.length === 0) {
                    settlingRef.current = false;
                    return;
                }

                const resolvedSeq = Number(resp?.targetSeq || targetSeq || 0);
                let hit = list.find(
                    (m) =>
                        (resolvedSeq > 0 && Number(m.seq || 0) === resolvedSeq) ||
                        (targetMsgId && String(m.id) === String(targetMsgId))
                );
                if (!hit) {
                    for (let i = 0; i < list.length; i++) {
                        if (Number(list[i].seq || 0) <= resolvedSeq) {
                            hit = list[i];
                        }
                    }
                    if (!hit) {
                        hit = list[0];
                    }
                }
                if (resp && resp.targetExists === false) {
                    antdMessage.info('原消息已删除，已定位到附近上下文');
                }
                flashHighlight(hit.id);

                if (settleTimerRef.current) {
                    clearTimeout(settleTimerRef.current);
                }
                requestAnimationFrame(() => {
                    if (token !== requestTokenRef.current) {
                        return;
                    }
                    centerTargetMessage(hit.id);
                    settleTimerRef.current = setTimeout(() => {
                        if (token === requestTokenRef.current) {
                            centerTargetMessage(hit.id);
                            settlingRef.current = false;
                        }
                    }, 120);
                });
            } catch (err) {
                if (token === requestTokenRef.current) {
                    settlingRef.current = false;
                    console.error('[QuoteContextDrawer] loadAround failed:', err);
                    antdMessage.error('加载消息上下文失败');
                }
            } finally {
                if (token === requestTokenRef.current) {
                    setLoading(false);
                }
            }
        },
        [sessionId, formatItem, flashHighlight, centerTargetMessage]
    );

    useEffect(() => {
        if (open && sessionId && quote) {
            loadAroundQuote(quote);
        } else if (!open) {
            requestTokenRef.current += 1;
            setMessages([]);
            setHasOlder(false);
            setHasNewer(false);
            setHighlightedId(null);
            settlingRef.current = false;
        }
    }, [open, sessionId, quote, loadAroundQuote]);

    useEffect(() => {
        return () => {
            if (highlightTimerRef.current) {
                clearTimeout(highlightTimerRef.current);
            }
            if (settleTimerRef.current) {
                clearTimeout(settleTimerRef.current);
            }
        };
    }, []);

    const handleLoadOlder = useCallback(async () => {
        const curList = messagesRef.current;
        if (!sessionId || loadingOlderRef.current || !hasOlder || curList.length === 0) {
            return;
        }
        const oldest = curList[0];
        const beforeSeq = Number(oldest.seq || 0) || null;
        if (!beforeSeq && !oldest.id) {
            return;
        }
        loadingOlderRef.current = true;
        setLoadingOlder(true);
        const token = requestTokenRef.current;
        const scroller = scrollerRef.current;
        const prevScrollHeight = scroller ? scroller.scrollHeight : 0;
        const prevScrollTop = scroller ? scroller.scrollTop : 0;
        try {
            const data = await fetchMessageByUserSessionId(sessionId, oldest.id, 1, PAGE_SIZE, beforeSeq);
            if (token !== requestTokenRef.current) {
                return;
            }
            const raw = data?.list || [];
            const total = Number(data?.total || 0);
            const nextHasOlder = total > 0 ? total > raw.length : raw.length >= PAGE_SIZE;
            const formatted = raw
                .map(formatItem)
                .sort((a, b) => Number(a.seq || 0) - Number(b.seq || 0));

            const existingIds = new Set(messagesRef.current.map((m) => String(m.id)));
            const toPrepend = formatted.filter((m) => !existingIds.has(String(m.id)));

            setHasOlder(nextHasOlder);
            if (toPrepend.length > 0) {
                setMessages((prev) => [...toPrepend, ...prev]);
                requestAnimationFrame(() => {
                    if (scrollerRef.current) {
                        const delta = scrollerRef.current.scrollHeight - prevScrollHeight;
                        scrollerRef.current.scrollTop = prevScrollTop + delta;
                    }
                });
            }
        } catch (err) {
            console.error('[QuoteContextDrawer] loadOlder failed:', err);
        } finally {
            loadingOlderRef.current = false;
            setLoadingOlder(false);
        }
    }, [sessionId, hasOlder, formatItem]);

    const handleLoadNewer = useCallback(async () => {
        const curList = messagesRef.current;
        if (!sessionId || loadingNewerRef.current || !hasNewer || curList.length === 0) {
            return;
        }
        const convId = resolveConversationId(session, userInfo?.id);
        const newestSeq = Number(curList[curList.length - 1]?.seq || 0);
        if (!convId || newestSeq <= 0) {
            return;
        }
        loadingNewerRef.current = true;
        setLoadingNewer(true);
        const token = requestTokenRef.current;
        try {
            const batch = (await syncMessages(convId, newestSeq, PAGE_SIZE + 1)) || [];
            if (token !== requestTokenRef.current) {
                return;
            }
            const moreNewer = batch.length > PAGE_SIZE;
            const trimmed = moreNewer ? batch.slice(0, PAGE_SIZE) : batch;
            const formatted = trimmed
                .map(formatItem)
                .sort((a, b) => Number(a.seq || 0) - Number(b.seq || 0));

            const existingIds = new Set(messagesRef.current.map((m) => String(m.id)));
            const toAppend = formatted.filter((m) => !existingIds.has(String(m.id)));

            setHasNewer(moreNewer);
            if (toAppend.length > 0) {
                setMessages((prev) => [...prev, ...toAppend]);
            }
        } catch (err) {
            console.error('[QuoteContextDrawer] loadNewer failed:', err);
        } finally {
            loadingNewerRef.current = false;
            setLoadingNewer(false);
        }
    }, [sessionId, session, userInfo?.id, hasNewer, formatItem]);

    const handleScroll = useCallback(() => {
        const scroller = scrollerRef.current;
        if (!scroller || settlingRef.current || loading) {
            return;
        }
        if (scroller.scrollTop <= 60 && hasOlder && !loadingOlderRef.current) {
            handleLoadOlder();
            return;
        }
        const distToBottom = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight;
        if (distToBottom <= 60 && hasNewer && !loadingNewerRef.current) {
            handleLoadNewer();
        }
    }, [loading, hasOlder, hasNewer, handleLoadOlder, handleLoadNewer]);

    const handleNestedQuoteJump = useCallback(
        (nestedQuote) => {
            if (!nestedQuote) {
                return;
            }
            const targetId = nestedQuote.id !== undefined && nestedQuote.id !== null ? String(nestedQuote.id) : null;
            const targetSeq = Number(nestedQuote.seq || 0);
            const localHit = messagesRef.current.find(
                (m) =>
                    (targetId && String(m.id) === targetId) ||
                    (targetSeq > 0 && Number(m.seq || 0) === targetSeq)
            );
            if (localHit) {
                centerTargetMessage(localHit.id);
                flashHighlight(localHit.id);
                return;
            }
            loadAroundQuote(nestedQuote);
        },
        [centerTargetMessage, flashHighlight, loadAroundQuote]
    );

    const renderBubble = (msg) => {
        const meta = msg.contentMetadata;
        switch (msg.type) {
            case MessageType.TEXT_MESSAGE:
                return (
                    <TextMessage
                        content={msg.content}
                        direction={msg.self ? 'RIGHT' : 'LEFT'}
                        quoteMessage={meta?.quoteMessage}
                        onJumpToQuote={handleNestedQuoteJump}
                    />
                );
            case MessageType.IMAGE_MESSAGE:
                return <ImageMessage content={msg.content} contentMetadata={meta} status={msg.status} />;
            case MessageType.VIDEO_MESSAGE:
                return <VideoMessage content={msg.content} contentMetadata={meta} status={msg.status} />;
            case MessageType.VOICE_MESSAGE:
                return (
                    <VoiceMessage
                        content={msg.content}
                        status={msg.status}
                        duration={meta?.duration}
                        direction={msg.self ? 'RIGHT' : 'LEFT'}
                    />
                );
            case MessageType.FILE_MESSAGE:
                return (
                    <FileMessage
                        content={msg.content}
                        status={msg.status}
                        filename={meta?.name}
                        fileSize={meta?.sizeDesc}
                        direction={msg.self ? 'RIGHT' : 'LEFT'}
                    />
                );
            case MessageType.VOICE_CALL_MESSAGE:
                return (
                    <VoiceCallMessage
                        callStatus={meta?.callStatus}
                        duration={meta?.duration}
                        durationDesc={meta?.durationDesc}
                        self={msg.self}
                    />
                );
            case MessageType.VIDEO_CALL_MESSAGE:
                return (
                    <VideoCallMessage
                        callStatus={meta?.callStatus}
                        duration={meta?.duration}
                        durationDesc={meta?.durationDesc}
                        self={msg.self}
                    />
                );
            default:
                return null;
        }
    };

    return (
        <Drawer
            className="ox-context-drawer"
            placement="right"
            width={720}
            open={open}
            onClose={onClose}
            maskClosable={true}
            title={
                <div className="ox-context-drawer-title">
                    <span>消息上下文</span>
                    {session?.name && (
                        <span className="ox-context-drawer-session">{session.name}</span>
                    )}
                </div>
            }
        >
            <div
                ref={scrollerRef}
                className="ox-context-drawer-body"
                onScroll={handleScroll}
            >
                {loading ? (
                    <div className="ox-context-drawer-center">
                        <Spin />
                    </div>
                ) : messages.length === 0 ? (
                    <div className="ox-context-drawer-center">
                        <Empty description="原消息可能已被删除" image={Empty.PRESENTED_IMAGE_SIMPLE} />
                    </div>
                ) : (
                    <>
                        <div className="ox-context-drawer-edge">
                            {loadingOlder ? (
                                <Spin size="small" />
                            ) : hasOlder ? (
                                <button
                                    type="button"
                                    className="ox-context-drawer-more-btn"
                                    onClick={handleLoadOlder}
                                >
                                    <UpOutlined />
                                    <span>加载更早消息</span>
                                </button>
                            ) : (
                                <span className="ox-context-drawer-end-text">没有更早的消息了</span>
                            )}
                        </div>

                        <div className="ox-context-drawer-list">
                            {messages.map((msg, idx) => {
                                const prevMsg = idx > 0 ? messages[idx - 1] : null;
                                const curTs = Number(msg.timestamp || 0);
                                const prevTs = Number(prevMsg?.timestamp || 0);
                                const showTime =
                                    curTs > 0 && (!prevMsg || (prevTs > 0 && curTs - prevTs > TIME_DIVIDER_GAP_MS));
                                const displayName =
                                    msg.name || (msg.self ? userInfo?.nickname : (!isGroup ? session?.name : '')) || '';
                                const isHighlighted =
                                    highlightedId !== null && String(highlightedId) === String(msg.id);

                                return (
                                    <div
                                        key={String(msg.id)}
                                        className="ox-context-drawer-item"
                                        data-ctx-msg-id={String(msg.id)}
                                    >
                                        <div className="oxygen-message-block">
                                            {showTime && (
                                                <div className="oxygen-time-divider">
                                                    <span className="oxygen-time-pill">{formatChatDate(curTs)}</span>
                                                </div>
                                            )}

                                            <div className={`oxygen-message-row ${msg.self ? 'is-self' : 'is-other'}`}>
                                                <SmartAvatar
                                                    size={34}
                                                    shape="square"
                                                    src={msg.avatar}
                                                    name={displayName}
                                                    seed={msg.senderUserId || displayName}
                                                    className="oxygen-msg-avatar"
                                                />

                                                <div className={`oxygen-msg-col ${msg.self ? 'is-self' : 'is-other'}`}>
                                                    {!msg.self && isGroup && msg.name && (
                                                        <span className="oxygen-msg-sender">{msg.name}</span>
                                                    )}

                                                    {msg.contentMetadata?.quoteMessage &&
                                                        msg.type !== MessageType.TEXT_MESSAGE && (
                                                            <MessageQuote
                                                                message={msg.contentMetadata.quoteMessage}
                                                                variant="standalone"
                                                                onJump={handleNestedQuoteJump}
                                                            />
                                                        )}

                                                    <div className={`oxygen-msg-bubble-line ${msg.self ? 'is-self' : 'is-other'}`}>
                                                        <div
                                                            className={`oxygen-msg-content-wrap ox-context-drawer-bubble ${isHighlighted ? 'is-highlighted' : ''
                                                                }`}
                                                        >
                                                            {renderBubble(msg)}
                                                        </div>
                                                    </div>
                                                </div>
                                            </div>
                                        </div>
                                    </div>
                                );
                            })}
                        </div>

                        <div className="ox-context-drawer-edge">
                            {loadingNewer ? (
                                <Spin size="small" />
                            ) : hasNewer ? (
                                <button
                                    type="button"
                                    className="ox-context-drawer-more-btn"
                                    onClick={handleLoadNewer}
                                >
                                    <DownOutlined />
                                    <span>加载更新消息</span>
                                </button>
                            ) : (
                                <span className="ox-context-drawer-end-text">已到达最新消息</span>
                            )}
                        </div>
                    </>
                )}
            </div>
        </Drawer>
    );
});

export default QuoteContextDrawer;
