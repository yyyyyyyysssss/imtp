package org.imtp.desktop.store;

import io.netty.channel.Channel;
import javafx.application.Platform;
import javafx.beans.property.*;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.scene.image.Image;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.CallStatus;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.enums.MessageState;
import org.imtp.common.enums.MessageType;
import org.imtp.common.enums.SignalingType;
import org.imtp.common.packet.*;
import org.imtp.common.packet.base.Packet;
import org.imtp.common.packet.body.*;
import org.imtp.common.utils.ConversationIdUtil;
import org.imtp.desktop.Client;
import org.imtp.desktop.component.ChunkedUploader;
import org.imtp.desktop.context.ClientContext;
import org.imtp.desktop.context.ClientContextHolder;
import org.imtp.desktop.enums.MessageStatus;
import org.imtp.desktop.handler.ClientCmdHandlerHandler;
import org.imtp.desktop.idwork.IdGen;
import org.imtp.desktop.media.MediaCache;
import org.imtp.desktop.media.VideoMetadataExtractor;
import org.imtp.desktop.model.Observer;
import org.imtp.desktop.service.ApiService;
import org.imtp.desktop.storage.LocalDatabase;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 全局单一状态中心（Single Source of Truth）：
 * - 统一收口 Netty 收发、REST 拉取/分页/断线同步、会话与消息列表
 * - 严格保证所有 Observable 变更均在 JavaFX Application Thread 执行
 */
@Slf4j
public class ChatStore implements Observer {

    private static final int PAGE_SIZE = 20;
    private static final ChatStore INSTANCE = new ChatStore();

    public static ChatStore getInstance() {
        return INSTANCE;
    }

    @Getter
    private final ObjectProperty<UserInfo> currentUser = new SimpleObjectProperty<>();
    @Getter
    private final ObjectProperty<Client.ConnectionState> connectionState =
            new SimpleObjectProperty<>(Client.ConnectionState.CONNECTING);
    @Getter
    private final ObservableList<SessionModel> sessions = FXCollections.observableArrayList();
    @Getter
    private final ObservableList<UserFriendInfo> friends = FXCollections.observableArrayList();
    @Getter
    private final ObservableList<UserGroupInfo> groups = FXCollections.observableArrayList();
    @Getter
    private final ObjectProperty<SessionModel> selectedSession = new SimpleObjectProperty<>();
    @Getter
    private final IntegerProperty totalUnreadCount = new SimpleIntegerProperty(0);

    private final Map<Long, SessionModel> sessionById = new ConcurrentHashMap<>();
    private final Map<Long, SessionModel> sessionByReceiver = new ConcurrentHashMap<>();
    private final Map<Long, UserFriendInfo> friendById = new ConcurrentHashMap<>();
    private final Map<Long, UserGroupInfo> groupById = new ConcurrentHashMap<>();
    private final Map<Long, MessageItemModel> pendingAckMap = new ConcurrentHashMap<>();
    private final Map<Long, ScheduledFuture<?>> ackTimeoutMap = new ConcurrentHashMap<>();

    private final ScheduledExecutorService ackScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "imtp-ack-timer");
        t.setDaemon(true);
        return t;
    });
    private final Semaphore offlineSyncPermits = new Semaphore(3);
    private volatile long localHighWaterTs = 0L;

    private volatile ClientCmdHandlerHandler cmdHandler;
    private volatile BiConsumer<SessionModel, SignalingPacket> signalingHandler;
    private volatile BiConsumer<SessionModel, MessageItemModel> onMessageAppended;
    private volatile BiConsumer<SessionModel, MessageItemModel> onIncomingMessage;

    private ChatStore() {
    }

    public void setSignalingHandler(BiConsumer<SessionModel, SignalingPacket> handler) {
        this.signalingHandler = handler;
    }

    public void setOnMessageAppended(BiConsumer<SessionModel, MessageItemModel> listener) {
        this.onMessageAppended = listener;
    }

    public void setOnIncomingMessage(BiConsumer<SessionModel, MessageItemModel> listener) {
        this.onIncomingMessage = listener;
    }

    public void bindToSession(UserInfo user, ClientCmdHandlerHandler handler) {
        reset();
        this.cmdHandler = handler;
        if (handler != null) {
            handler.registerObserver(this);
        }
        ClientContext ctx = ClientContextHolder.clientContext();
        if (ctx != null && ctx.client() != null) {
            ctx.client().setStateListener(state -> Platform.runLater(() -> connectionState.set(state)));
            ctx.client().setReconnectListener(this::syncAllOnReconnect);
        }
        Platform.runLater(() -> {
            currentUser.set(user);
            connectionState.set(Client.ConnectionState.AUTHENTICATED);
        });
        if (user != null && user.getId() != null) {
            LocalDatabase.getInstance().openForUser(user.getId())
                    .thenRun(this::loadInitialData);
        } else {
            loadInitialData();
        }
    }

    public void loadInitialData() {
        // Step 1: 本地 SQLite 秒开预加载（从本地 messages 表精确校准 localSeq / localLastMsgTime）
        CompletableFuture<List<SessionModel>> localSessionsFuture = LocalDatabase.getInstance().loadSessions()
                .exceptionally(e -> Collections.emptyList());

        localSessionsFuture.thenAccept(cachedSessions -> {
            if (cachedSessions == null || cachedSessions.isEmpty()) {
                return;
            }
            long maxLocalTs = 0L;
            for (SessionModel model : cachedSessions) {
                maxLocalTs = Math.max(maxLocalTs, Math.max(model.getLocalLastMsgTime(), model.getLastMsgTime()));
            }
            localHighWaterTs = Math.max(localHighWaterTs, maxLocalTs);

            Platform.runLater(() -> {
                if (!sessions.isEmpty()) {
                    return;
                }
                for (SessionModel model : cachedSessions) {
                    if (model.getId() != null) {
                        sessionById.put(model.getId(), model);
                    }
                    if (model.getReceiverUserId() != null) {
                        sessionByReceiver.put(model.getReceiverUserId(), model);
                    }
                }
                sessions.setAll(cachedSessions);
                recalcTotalUnread();
            });
        });

        CompletableFuture<List<UserFriendInfo>> friendsFuture = ApiService.fetchUserFriends()
                .exceptionally(e -> {
                    log.error("Fetch friends failed", e);
                    return Collections.emptyList();
                });
        CompletableFuture<List<UserGroupInfo>> groupsFuture = ApiService.fetchUserGroups()
                .exceptionally(e -> {
                    log.error("Fetch groups failed", e);
                    return Collections.emptyList();
                });
        CompletableFuture<List<UserSessionInfo>> sessionsFuture = ApiService.fetchUserSessions()
                .exceptionally(e -> {
                    log.error("Fetch sessions failed", e);
                    return Collections.emptyList();
                });

        // Step 2: 等待本地库校准与服务端列表同时就绪，彻底杜绝本地/远端竞态
        CompletableFuture.allOf(localSessionsFuture, friendsFuture, groupsFuture, sessionsFuture).thenRun(() -> {
            List<SessionModel> localList = localSessionsFuture.join();
            List<UserFriendInfo> friendList = friendsFuture.join();
            List<UserGroupInfo> groupList = groupsFuture.join();
            List<UserSessionInfo> sessionList = sessionsFuture.join();

            Platform.runLater(() -> {
                friends.setAll(friendList);
                friendById.clear();
                for (UserFriendInfo f : friendList) {
                    if (f.getId() != null) {
                        friendById.put(f.getId(), f);
                    }
                }

                groups.setAll(groupList);
                groupById.clear();
                for (UserGroupInfo g : groupList) {
                    if (g.getId() != null) {
                        groupById.put(g.getId(), g);
                    }
                }

                reconcileServerSessionsAndSync(localList, sessionList);
            });
        });
    }

    /**
     * Step 2 & Step 3 统一收敛：合并服务端会话水位并对所有存在离线缺口的会话主动发起后台增量同步
     */
    private void reconcileServerSessionsAndSync(List<SessionModel> localFallbackList, List<UserSessionInfo> serverList) {
        Map<Long, SessionModel> existingById = new HashMap<>(sessionById);
        if (localFallbackList != null) {
            for (SessionModel local : localFallbackList) {
                if (local != null && local.getId() != null) {
                    existingById.putIfAbsent(local.getId(), local);
                }
            }
        }

        List<SessionModel> models = new ArrayList<>();
        sessionById.clear();
        sessionByReceiver.clear();
        for (UserSessionInfo info : serverList) {
            SessionModel existing = info.getId() != null ? existingById.get(info.getId()) : null;
            SessionModel model = existing != null ? mergeServerSessionInto(existing, info) : toSessionModel(info);
            ensureConversationId(model);
            models.add(model);
            if (model.getId() != null) {
                sessionById.put(model.getId(), model);
            }
            if (model.getReceiverUserId() != null) {
                sessionByReceiver.put(model.getReceiverUserId(), model);
            }
        }
        models.sort((a, b) -> Long.compare(b.getLastMsgTime(), a.getLastMsgTime()));
        sessions.setAll(models);
        recalcTotalUnread();
        LocalDatabase.getInstance().upsertSessionsAsync(models);

        // Step 3: 后台主动增量拉齐所有有离线缺口的会话（不依赖用户先点开会话）
        runActiveOfflineSync(models);
    }

    private void runActiveOfflineSync(List<SessionModel> models) {
        if (models == null || models.isEmpty()) {
            return;
        }
        List<SessionModel> pending = new ArrayList<>();
        SessionModel current = selectedSession.get();
        if (current != null && current.needsOfflineSync()) {
            pending.add(current);
        }
        for (SessionModel m : models) {
            if (m != null && m != current && m.needsOfflineSync()) {
                pending.add(m);
            }
        }
        if (pending.isEmpty()) {
            return;
        }
        log.info("Starting active offline sync for {} session(s)", pending.size());
        for (SessionModel target : pending) {
            Thread.ofVirtual().name("oxygen-offline-sync-" + target.getId()).start(() -> {
                try {
                    offlineSyncPermits.acquire();
                    syncSessionOfflineBlocking(target);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    offlineSyncPermits.release();
                }
            });
        }
    }

    private void ensureConversationId(SessionModel model) {
        if (model == null || (model.getConversationId() != null && !model.getConversationId().isBlank())) {
            return;
        }
        Long uid = model.getUserId() != null ? model.getUserId() : currentUserId();
        if (uid != null && uid > 0 && model.getReceiverUserId() != null && model.getDeliveryMethod() != null) {
            model.setConversationId(ConversationIdUtil.of(uid, model.getReceiverUserId(), model.getDeliveryMethod()));
        }
    }

    public void selectSession(SessionModel session) {
        Platform.runLater(() -> {
            selectedSession.set(session);
            if (session != null) {
                session.setUnreadCount(0);
                recalcTotalUnread();
                LocalDatabase.getInstance().upsertSessionAsync(session);
                if (!session.isMessageInit()) {
                    loadInitialMessages(session);
                } else if (session.needsOfflineSync() && !session.isSyncingDelta()) {
                    Thread.ofVirtual().name("oxygen-session-sync-" + session.getId())
                            .start(() -> syncSessionOfflineBlocking(session));
                }
            }
        });
    }

    /**
     * Local-First 会话初始化：
     * 1. 先从本地 SQLite 读取最近一页消息立即渲染；
     * 2. 若仍存在离线水位差（needsOfflineSync），立刻触发增量/首屏补齐；
     * 3. 若本地已有数据且已追平服务端，则零 API 请求直接完成。
     */
    public void loadInitialMessages(SessionModel session) {
        if (session == null || session.getId() == null || session.isLoadingMore()) {
            return;
        }
        session.setLoadingMore(true);

        LocalDatabase.getInstance().loadRecentMessages(session.getId(), PAGE_SIZE).whenComplete((cached, dbErr) -> {
            Platform.runLater(() -> {
                if (cached != null && !cached.isEmpty()) {
                    List<MessageItemModel> toAdd = deduplicateAgainstSession(session, cached);
                    if (!toAdd.isEmpty()) {
                        session.getMessages().addAll(toAdd);
                        session.getMessages().sort(Comparator.comparingLong(MessageItemModel::getTimestamp));
                    }
                    session.setPrevMsgId(session.getMessages().get(0).getId());
                    for (MessageItemModel m : session.getMessages()) {
                        session.advanceLocalSeq(m.getSeq());
                        session.advanceLocalLastMsgTime(m.getTimestamp());
                    }
                    session.setLocalMsgCount(Math.max(session.getLocalMsgCount(), session.getMessages().size()));
                    session.setHasMore(!session.isHistoryExhausted() || cached.size() >= PAGE_SIZE);
                    session.setMessageInit(true);
                    session.setLoadingMore(false);

                    if (session.needsOfflineSync() && !session.isSyncingDelta()) {
                        Thread.ofVirtual().name("oxygen-session-sync-" + session.getId())
                                .start(() -> syncSessionOfflineBlocking(session));
                    }
                    return;
                }

                // 本地库尚无该会话记录：拉取服务端首屏并落盘
                ApiService.fetchMessages(session.getId(), null, PAGE_SIZE).whenComplete((page, err) -> {
                    Platform.runLater(() -> {
                        session.setLoadingMore(false);
                        if (err != null || page == null) {
                            log.error("Failed to load initial messages for session {}", session.getId(), err);
                            session.setMessageInit(true);
                            return;
                        }
                        List<MessageInfo> rawList = page.getList() != null ? page.getList() : Collections.emptyList();
                        List<MessageItemModel> items = convertMessageInfos(session, rawList);
                        items.sort(Comparator.comparingLong(MessageItemModel::getTimestamp));
                        session.getMessages().setAll(items);
                        if (!items.isEmpty()) {
                            session.setPrevMsgId(items.get(0).getId());
                            for (MessageItemModel m : items) {
                                session.advanceLocalSeq(m.getSeq());
                                session.advanceLocalLastMsgTime(m.getTimestamp());
                            }
                            session.setLocalMsgCount(Math.max(session.getLocalMsgCount(), items.size()));
                            LocalDatabase.getInstance().upsertMessagesAsync(items, session.getConversationId());
                        }
                        boolean more = page.getTotal() > 0
                                ? page.getTotal() > rawList.size()
                                : rawList.size() >= PAGE_SIZE;
                        session.setHasMore(more);
                        session.setHistoryExhausted(!more);
                        session.setMessageInit(true);
                        LocalDatabase.getInstance().upsertSessionAsync(session);
                    });
                });
            });
        });
    }

    /**
     * 在后台虚拟线程对单个会话执行离线增量拉齐（支持循环翻页追平 + seq=0 兜底 + 自动计算离线未读数）
     */
    private void syncSessionOfflineBlocking(SessionModel session) {
        if (session == null || session.getId() == null) {
            return;
        }
        synchronized (session) {
            if (session.isSyncingDelta()) {
                return;
            }
            session.setSyncingDelta(true);
        }
        try {
            ensureConversationId(session);
            long beforeLocalSeq = session.getLocalSeq();
            long beforeLocalTs = session.getLocalLastMsgTime();
            int beforeLocalCount = session.getLocalMsgCount();
            long targetMaxSeq = session.getServerMaxSeq();
            String convId = session.getConversationId();

            List<MessageItemModel> fetched = new ArrayList<>();
            boolean usedFetchFallback = false;

            // 路径 A：本地已有 seq 水位且服务端有更大 seq -> 循环增量拉取 syncMessages 追平
            if (beforeLocalCount > 0 && beforeLocalSeq > 0 && targetMaxSeq > beforeLocalSeq && convId != null) {
                try {
                    long cursor = beforeLocalSeq;
                    for (int round = 0; round < 5; round++) {
                        List<MessageInfo> batch = ApiService.syncMessages(convId, cursor, 100).join();
                        if (batch == null || batch.isEmpty()) {
                            break;
                        }
                        List<MessageItemModel> converted = convertMessageInfos(session, batch);
                        fetched.addAll(converted);
                        long batchMaxSeq = cursor;
                        for (MessageItemModel m : converted) {
                            if (m.getSeq() > batchMaxSeq) {
                                batchMaxSeq = m.getSeq();
                            }
                        }
                        if (batchMaxSeq <= cursor || batch.size() < 100 || batchMaxSeq >= targetMaxSeq) {
                            break;
                        }
                        cursor = batchMaxSeq;
                    }
                } catch (Exception syncErr) {
                    log.warn("syncMessages failed for session {} (conv={}), falling back to fetchMessages: {}",
                            session.getId(), convId, syncErr.getMessage());
                }
            }

            // 路径 B：本地为空、seq=0 历史数据，或 syncMessages 异常/未返回但服务端水位更高 -> 兜底拉取最新一页
            if (fetched.isEmpty() && (beforeLocalCount == 0
                    || session.getServerLastMsgTime() > beforeLocalTs
                    || targetMaxSeq > beforeLocalSeq)) {
                ApiService.MessagePage page = ApiService.fetchMessages(session.getId(), null, PAGE_SIZE).join();
                if (page != null && page.getList() != null && !page.getList().isEmpty()) {
                    fetched.addAll(convertMessageInfos(session, page.getList()));
                    usedFetchFallback = true;
                    boolean more = page.getTotal() > 0
                            ? page.getTotal() > page.getList().size()
                            : page.getList().size() >= PAGE_SIZE;
                    Platform.runLater(() -> {
                        session.setHasMore(more);
                        session.setHistoryExhausted(!more);
                    });
                }
            }

            if (fetched.isEmpty()) {
                return;
            }
            fetched.sort(Comparator.comparingLong(MessageItemModel::getTimestamp));
            LocalDatabase.getInstance().upsertMessagesAsync(fetched, convId);

            // 计算本次离线新增且属于对方发来的未读条数（新设备首次冷启动不刷满屏假红点）
            long unreadThresholdTs = beforeLocalTs > 0 ? beforeLocalTs : localHighWaterTs;
            int offlineUnreadDelta = 0;
            for (MessageItemModel m : fetched) {
                if (m.isSelf()) continue;
                boolean isNewBySeq = beforeLocalSeq > 0 && m.getSeq() > beforeLocalSeq;
                boolean isNewByTs = unreadThresholdTs > 0 && m.getTimestamp() > unreadThresholdTs;
                if (isNewBySeq || (!usedFetchFallback && beforeLocalCount > 0) || isNewByTs) {
                    offlineUnreadDelta++;
                }
            }

            final int unreadAdd = offlineUnreadDelta;
            Platform.runLater(() -> {
                for (MessageItemModel m : fetched) {
                    session.advanceLocalSeq(m.getSeq());
                    session.advanceLocalLastMsgTime(m.getTimestamp());
                    localHighWaterTs = Math.max(localHighWaterTs, m.getTimestamp());
                }
                session.setLocalMsgCount(Math.max(session.getLocalMsgCount(), fetched.size()));

                MessageItemModel newest = fetched.get(fetched.size() - 1);
                if (newest.getTimestamp() >= session.getLastMsgTime()) {
                    session.setLastMsgType(newest.getType());
                    session.setLastMsgContent(newest.getContent());
                    session.setLastUserName(newest.getName());
                    session.setLastMsgTime(newest.getTimestamp());
                    session.refreshPreview();
                }

                // 若该会话已经初始化或正在展示，将增量消息去重并入当前消息列表
                if (session.isMessageInit() || selectedSession.get() == session) {
                    List<MessageItemModel> toAdd = deduplicateAgainstSession(session, fetched);
                    if (!toAdd.isEmpty()) {
                        session.getMessages().addAll(toAdd);
                        session.getMessages().sort(Comparator.comparingLong(MessageItemModel::getTimestamp));
                        session.setPrevMsgId(session.getMessages().get(0).getId());
                        session.setLocalMsgCount(Math.max(session.getLocalMsgCount(), session.getMessages().size()));
                        BiConsumer<SessionModel, MessageItemModel> listener = this.onMessageAppended;
                        if (listener != null) {
                            listener.accept(session, toAdd.get(toAdd.size() - 1));
                        }
                    }
                }

                if (unreadAdd > 0 && selectedSession.get() != session) {
                    session.setUnreadCount(session.getUnreadCount() + unreadAdd);
                    recalcTotalUnread();
                }

                // 按最新消息时间保持会话列表顺序
                sessions.sort((a, b) -> Long.compare(b.getLastMsgTime(), a.getLastMsgTime()));
                LocalDatabase.getInstance().upsertSessionAsync(session);
            });
        } catch (Exception e) {
            log.warn("Offline sync failed for session {}: {}", session.getId(), e.getMessage());
        } finally {
            session.setSyncingDelta(false);
        }
    }

    /**
     * Local-First 上滑触顶加载更早历史消息：
     * 1. 优先查询本地 SQLite（零网络延迟）；
     * 2. 仅当本地已无更早消息且尚未拉完服务端全量历史时，才穿透请求服务端分页并落盘 SQLite。
     */
    public void loadMoreMessages(SessionModel session, Consumer<Integer> onDone) {
        if (session == null || !session.isHasMore() || session.isLoadingMore() || session.getMessages().isEmpty()) {
            if (onDone != null) {
                onDone.accept(0);
            }
            return;
        }
        session.setLoadingMore(true);
        MessageItemModel oldest = session.getMessages().get(0);
        long beforeTs = oldest.getTimestamp();
        long beforeId = oldest.getId() != null ? oldest.getId() : Long.MAX_VALUE;

        LocalDatabase.getInstance().loadOlderMessages(session.getId(), beforeTs, beforeId, PAGE_SIZE)
                .whenComplete((localOlder, dbErr) -> Platform.runLater(() -> {
                    List<MessageItemModel> dedupLocal = deduplicateAgainstSession(session, localOlder);
                    if (!dedupLocal.isEmpty()) {
                        session.getMessages().addAll(0, dedupLocal);
                        session.setPrevMsgId(session.getMessages().get(0).getId());
                        session.setLoadingMore(false);
                        log.debug("Session {} loaded {} older messages from local SQLite, skipped API",
                                session.getId(), dedupLocal.size());
                        if (onDone != null) {
                            onDone.accept(dedupLocal.size());
                        }
                        return;
                    }

                    // 本地库已无更早记录：若已知服务端历史已拉完则直接结束
                    if (session.isHistoryExhausted() || session.getPrevMsgId() == null) {
                        session.setHasMore(false);
                        session.setLoadingMore(false);
                        if (onDone != null) {
                            onDone.accept(0);
                        }
                        return;
                    }

                    // 穿透拉取服务端更早一页并持久化到本地 SQLite
                    ApiService.fetchMessages(session.getId(), session.getPrevMsgId(), PAGE_SIZE).whenComplete((page, err) -> {
                        Platform.runLater(() -> {
                            session.setLoadingMore(false);
                            if (err != null || page == null) {
                                if (onDone != null) {
                                    onDone.accept(0);
                                }
                                return;
                            }
                            List<MessageInfo> rawList = page.getList() != null ? page.getList() : Collections.emptyList();
                            if (rawList.isEmpty()) {
                                session.setHasMore(false);
                                session.setHistoryExhausted(true);
                                LocalDatabase.getInstance().upsertSessionAsync(session);
                                if (onDone != null) {
                                    onDone.accept(0);
                                }
                                return;
                            }
                            List<MessageItemModel> converted = convertMessageInfos(session, rawList);
                            List<MessageItemModel> older = deduplicateAgainstSession(session, converted);
                            older.sort(Comparator.comparingLong(MessageItemModel::getTimestamp));
                            if (!older.isEmpty()) {
                                session.getMessages().addAll(0, older);
                                session.setPrevMsgId(session.getMessages().get(0).getId());
                                for (MessageItemModel m : older) {
                                    session.advanceLocalSeq(m.getSeq());
                                }
                                LocalDatabase.getInstance().upsertMessagesAsync(older, session.getConversationId());
                            }
                            boolean more = page.getTotal() > 0
                                    ? page.getTotal() > rawList.size()
                                    : rawList.size() >= PAGE_SIZE;
                            session.setHasMore(more);
                            session.setHistoryExhausted(!more);
                            LocalDatabase.getInstance().upsertSessionAsync(session);
                            if (onDone != null) {
                                onDone.accept(older.size());
                            }
                        });
                    });
                }));
    }

    private List<MessageItemModel> deduplicateAgainstSession(SessionModel session, List<MessageItemModel> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return Collections.emptyList();
        }
        Set<Long> existingIds = new HashSet<>();
        Set<Long> existingSeqs = new HashSet<>();
        for (MessageItemModel m : session.getMessages()) {
            if (m.getId() != null) {
                existingIds.add(m.getId());
            }
            if (m.getSeq() > 0) {
                existingSeqs.add(m.getSeq());
            }
        }
        List<MessageItemModel> filtered = new ArrayList<>(candidates.size());
        for (MessageItemModel m : candidates) {
            if (m == null) continue;
            if (m.getId() != null && existingIds.contains(m.getId())) continue;
            if (m.getSeq() > 0 && existingSeqs.contains(m.getSeq())) continue;
            filtered.add(m);
            if (m.getId() != null) existingIds.add(m.getId());
            if (m.getSeq() > 0) existingSeqs.add(m.getSeq());
        }
        return filtered;
    }

    public CompletableFuture<SessionModel> openOrCreateSession(Long receiverId, DeliveryMethod method) {
        SessionModel existing = sessionByReceiver.get(receiverId);
        if (existing != null) {
            selectSession(existing);
            return CompletableFuture.completedFuture(existing);
        }
        return ApiService.createUserSession(receiverId, method).thenApply(sessionId -> {
            UserInfo me = currentUser.get();
            SessionModel model = new SessionModel();
            model.setId(sessionId);
            model.setUserId(me != null ? me.getId() : null);
            model.setReceiverUserId(receiverId);
            model.setDeliveryMethod(method);
            if (me != null && me.getId() != null) {
                model.setConversationId(ConversationIdUtil.of(me.getId(), receiverId, method == DeliveryMethod.GROUP));
            }
            if (method == DeliveryMethod.GROUP) {
                UserGroupInfo g = groupById.get(receiverId);
                model.setName(g != null ? (g.getNote() != null && !g.getNote().isBlank() ? g.getNote() : g.getGroupName()) : "群聊");
                model.setAvatar(g != null ? g.getAvatar() : "");
            } else {
                UserFriendInfo f = friendById.get(receiverId);
                model.setName(f != null ? (f.getNote() != null && !f.getNote().isBlank() ? f.getNote() : f.getNickname()) : "联系人");
                model.setAvatar(f != null ? f.getAvatar() : "");
            }
            model.setLastMsgTime(System.currentTimeMillis());
            model.refreshPreview();

            CompletableFuture<SessionModel> fxDone = new CompletableFuture<>();
            Platform.runLater(() -> {
                SessionModel doubleCheck = sessionByReceiver.get(receiverId);
                if (doubleCheck != null) {
                    selectSession(doubleCheck);
                    fxDone.complete(doubleCheck);
                    return;
                }
                if (model.getId() != null) {
                    sessionById.put(model.getId(), model);
                }
                sessionByReceiver.put(receiverId, model);
                sessions.add(0, model);
                selectSession(model);
                fxDone.complete(model);
            });
            return fxDone.join();
        });
    }

    public void deleteSession(SessionModel session) {
        if (session == null || session.getId() == null) {
            return;
        }
        ApiService.deleteUserSession(session.getId());
        LocalDatabase.getInstance().deleteSessionAsync(session.getId());
        Platform.runLater(() -> {
            sessions.remove(session);
            sessionById.remove(session.getId());
            if (session.getReceiverUserId() != null) {
                sessionByReceiver.remove(session.getReceiverUserId());
            }
            if (selectedSession.get() == session) {
                selectedSession.set(null);
            }
            recalcTotalUnread();
        });
    }

    /**
     * 同步删除消息：
     * 1. 立即更新当前会话列表、prevMsgId 与最新消息摘要（同步执行以配合 UI 锁定滚动锚点）；
     * 2. 同步删除本地 SQLite 消息（按 id + (session_id, seq) 双重匹配）；
     * 3. 同步调用远程 DELETE 接口删除服务端收件箱/发件箱记录（兼容 box.id 与 msg_id）。
     */
    public void deleteMessage(SessionModel session, MessageItemModel message) {
        if (session == null || message == null) {
            return;
        }
        Runnable applyLocalRemoval = () -> {
            int size = session.getMessages().size();
            boolean wasLatest = size > 0 && session.getMessages().get(size - 1) == message;
            session.getMessages().remove(message);

            if (!session.getMessages().isEmpty()) {
                session.setPrevMsgId(session.getMessages().get(0).getId());
                if (wasLatest) {
                    MessageItemModel latest = session.getMessages().get(session.getMessages().size() - 1);
                    applyLatestPreview(session, latest);
                }
            } else {
                session.setPrevMsgId(null);
                if (wasLatest) {
                    // 当前内存列表删空后，回查本地 SQLite 是否还有更早消息作为摘要
                    LocalDatabase.getInstance().loadLatestMessage(session.getId())
                            .thenAccept(latest -> Platform.runLater(() -> applyLatestPreview(session, latest)));
                }
            }
        };

        if (Platform.isFxApplicationThread()) {
            applyLocalRemoval.run();
        } else {
            Platform.runLater(applyLocalRemoval);
        }

        if (message.getId() != null) {
            LocalDatabase.getInstance().deleteMessageAsync(session.getId(), message.getId(), message.getSeq());
            if (message.getStatus() != MessageStatus.FAILED) {
                ApiService.deleteMessage(message.getId()).whenComplete((ok, err) -> {
                    if (err != null || !Boolean.TRUE.equals(ok)) {
                        log.warn("Remote delete message {} returned ok={}, err={}",
                                message.getId(), ok, err != null ? err.getMessage() : "none");
                    }
                });
            }
        }
    }

    private void applyLatestPreview(SessionModel session, MessageItemModel latest) {
        if (latest != null) {
            session.setLastMsgType(latest.getType());
            session.setLastMsgContent(latest.getContent());
            session.setLastUserName(latest.getName());
            session.setLastMsgTime(latest.getTimestamp());
        } else {
            session.setLastMsgType(null);
            session.setLastMsgContent("");
            session.setLastUserName(null);
        }
        session.refreshPreview();
        LocalDatabase.getInstance().upsertSessionAsync(session);
    }

    // ==================== 发送消息 ====================

    public void sendTextMessage(SessionModel session, String text, MessageQuote quote) {
        if (session == null || text == null || text.isBlank()) {
            return;
        }
        Long ackId = IdGen.genId();
        MessageMetadata meta = null;
        if (quote != null) {
            meta = new MessageMetadata();
            meta.setQuoteMessage(quote);
        }
        MessageItemModel item = createLocalMessage(session, ackId, MessageType.TEXT, text, meta, MessageStatus.PENDING);
        appendAndPromote(session, item);

        ChatMessagePacket packet = new ChatMessagePacket(
                MessageType.TEXT,
                text,
                meta,
                currentUserId(),
                session.getReceiverUserId(),
                ackId,
                session.getDeliveryMethod() == DeliveryMethod.GROUP);
        sendPacketWithAck(packet, item, ackId);
    }

    public void sendFileOrMedia(SessionModel session, File file, MessageQuote quote) {
        if (session == null || file == null || !file.exists()) {
            return;
        }
        String mime = probeMime(file);
        if (mime.startsWith("image/")) {
            sendImageFile(session, file, quote);
        } else if (mime.startsWith("video/")) {
            sendVideoFile(session, file, quote);
        } else {
            sendGenericFile(session, file, mime, quote);
        }
    }

    private void sendImageFile(SessionModel session, File file, MessageQuote quote) {
        Long ackId = IdGen.genId();
        MessageMetadata meta = baseFileMetadata(file, probeMime(file));
        if (quote != null) {
            meta.setQuoteMessage(quote);
        }
        String localUri = file.toURI().toString();
        Image localImg = new Image(localUri, 0, 0, true, true, false);
        if (!localImg.isError() && localImg.getWidth() > 0) {
            meta.setWidth(localImg.getWidth());
            meta.setHeight(localImg.getHeight());
        } else {
            meta.setWidth(240.0);
            meta.setHeight(180.0);
        }

        MessageItemModel item = createLocalMessage(session, ackId, MessageType.IMAGE, localUri, meta, MessageStatus.PENDING);
        appendAndPromote(session, item);

        ChunkedUploader.uploadFile(file.getAbsolutePath()).whenComplete((remoteUrl, err) -> {
            if (err != null || remoteUrl == null) {
                log.error("Upload image failed", err);
                Platform.runLater(() -> item.setStatus(MessageStatus.FAILED));
                return;
            }
            MediaCache.putLocalImage(remoteUrl, localImg, false, 240, 220);
            item.setContent(remoteUrl);
            ChatMessagePacket packet = new ChatMessagePacket(
                    MessageType.IMAGE,
                    remoteUrl,
                    meta,
                    currentUserId(),
                    session.getReceiverUserId(),
                    ackId,
                    session.getDeliveryMethod() == DeliveryMethod.GROUP);
            Platform.runLater(() -> item.setStatus(MessageStatus.SENT));
            sendPacketWithAck(packet, item, ackId);
        });
    }

    private void sendVideoFile(SessionModel session, File file, MessageQuote quote) {
        Long ackId = IdGen.genId();
        MessageMetadata meta = baseFileMetadata(file, probeMime(file));
        if (quote != null) {
            meta.setQuoteMessage(quote);
        }
        String localUri = file.toURI().toString();
        MessageItemModel item = createLocalMessage(session, ackId, MessageType.VIDEO, localUri, meta, MessageStatus.PENDING);

        // 零 JavaCV：使用 JavaFX 原生 Media 异步提取宽高、时长与首帧截图
        VideoMetadataExtractor.extract(file).thenAccept(info -> {
            meta.setWidth(info.getWidth());
            meta.setHeight(info.getHeight());
            meta.setDuration(info.getDurationSeconds());
            meta.setDurationDesc(info.getDurationDesc());
            Platform.runLater(() -> {
                item.setLocalThumbnail(info.getThumbnail());
                appendAndPromote(session, item);
            });

            ChunkedUploader.uploadFile(file.getAbsolutePath()).whenComplete((videoUrl, err) -> {
                if (err != null || videoUrl == null) {
                    log.error("Upload video failed", err);
                    Platform.runLater(() -> item.setStatus(MessageStatus.FAILED));
                    return;
                }
                CompletableFuture<String> thumbFuture;
                if (info.getThumbnailPngBytes() != null && info.getThumbnailPngBytes().length > 0) {
                    String thumbName = UUID.randomUUID().toString().replace("-", "") + ".png";
                    thumbFuture = ChunkedUploader.uploadFile(
                            new ByteArrayInputStream(info.getThumbnailPngBytes()), thumbName, "image/png");
                } else {
                    thumbFuture = CompletableFuture.completedFuture(null);
                }

                thumbFuture.whenComplete((thumbUrl, thumbErr) -> {
                    if (thumbUrl != null) {
                        meta.setThumbnailUrl(thumbUrl);
                        if (info.getThumbnail() != null) {
                            MediaCache.putLocalImage(thumbUrl, info.getThumbnail(), false, 220, 200);
                        }
                    }
                    MediaCache.cacheLocalVideoFile(videoUrl, file);
                    item.setContent(videoUrl);
                    ChatMessagePacket packet = new ChatMessagePacket(
                            MessageType.VIDEO,
                            videoUrl,
                            meta,
                            currentUserId(),
                            session.getReceiverUserId(),
                            ackId,
                            session.getDeliveryMethod() == DeliveryMethod.GROUP);
                    Platform.runLater(() -> item.setStatus(MessageStatus.SENT));
                    sendPacketWithAck(packet, item, ackId);
                });
            });
        });
    }

    private void sendGenericFile(SessionModel session, File file, String mime, MessageQuote quote) {
        Long ackId = IdGen.genId();
        MessageMetadata meta = baseFileMetadata(file, mime);
        if (quote != null) {
            meta.setQuoteMessage(quote);
        }
        MessageItemModel item = createLocalMessage(session, ackId, MessageType.FILE, file.getAbsolutePath(), meta, MessageStatus.PENDING);
        appendAndPromote(session, item);

        ChunkedUploader.uploadFile(file.getAbsolutePath()).whenComplete((remoteUrl, err) -> {
            if (err != null || remoteUrl == null) {
                log.error("Upload file failed", err);
                Platform.runLater(() -> item.setStatus(MessageStatus.FAILED));
                return;
            }
            item.setContent(remoteUrl);
            ChatMessagePacket packet = new ChatMessagePacket(
                    MessageType.FILE,
                    remoteUrl,
                    meta,
                    currentUserId(),
                    session.getReceiverUserId(),
                    ackId,
                    session.getDeliveryMethod() == DeliveryMethod.GROUP);
            Platform.runLater(() -> item.setStatus(MessageStatus.SENT));
            sendPacketWithAck(packet, item, ackId);
        });
    }

    public void sendCallRecordMessage(SessionModel session, boolean video, CallStatus callStatus, long durationSec, String durationDesc) {
        if (session == null) {
            return;
        }
        Long ackId = IdGen.genId();
        MessageType type = video ? MessageType.VIDEO_CALL : MessageType.VOICE_CALL;
        MessageMetadata meta = new MessageMetadata();
        meta.setCallStatus(callStatus);
        meta.setDuration(callStatus == CallStatus.COMPLETED ? durationSec : 0L);
        meta.setDurationDesc(callStatus == CallStatus.COMPLETED ? durationDesc : "00:00");

        MessageItemModel item = createLocalMessage(session, ackId, type, null, meta, MessageStatus.PENDING);
        appendAndPromote(session, item);

        ChatMessagePacket packet = new ChatMessagePacket(
                type,
                null,
                meta,
                currentUserId(),
                session.getReceiverUserId(),
                ackId,
                session.getDeliveryMethod() == DeliveryMethod.GROUP);
        sendPacketWithAck(packet, item, ackId);
    }

    public void sendSignaling(SessionModel session, SignalingType signalingType, String content) {
        if (session == null || signalingType == null) {
            return;
        }
        SignalingPacket packet = new SignalingPacket(
                signalingType,
                content,
                currentUserId(),
                session.getReceiverUserId(),
                session.getDeliveryMethod() == DeliveryMethod.GROUP);
        writePacket(packet);
    }

    // ==================== 接收 Netty 数据包 ====================

    @Override
    public void update(Object object) {
        if (!(object instanceof Packet packet)) {
            return;
        }
        switch (packet.getHeader().getCmd()) {
            case MSG_RES -> handleAck((MessageStateResponse) packet);
            case CHAT_MESSAGE -> handleIncomingChat((ChatMessagePacket) packet);
            case SIGNALING -> handleIncomingSignaling((SignalingPacket) packet);
            default -> {
            }
        }
    }

    private void handleAck(MessageStateResponse ack) {
        Long ackId = ack.getAckId();
        MessageItemModel item = pendingAckMap.remove(ackId);
        ScheduledFuture<?> future = ackTimeoutMap.remove(ackId);
        if (future != null) {
            future.cancel(false);
        }
        if (item == null) {
            return;
        }
        Platform.runLater(() -> {
            if (ack.getMsgId() != null && ack.getMsgId() > 0) {
                item.setId(ack.getMsgId());
            }
            SessionModel s = sessionById.get(item.getSessionId());
            if (ack.getSeq() != null && ack.getSeq() > 0) {
                item.setSeq(ack.getSeq());
                if (s != null) {
                    s.advanceLocalSeq(ack.getSeq());
                }
            }
            if (ack.getState() == MessageState.DELIVERED) {
                item.setStatus(MessageStatus.DELIVERED);
                LocalDatabase.getInstance().upsertMessageAsync(item, s != null ? s.getConversationId() : null);
                if (s != null) {
                    LocalDatabase.getInstance().upsertSessionAsync(s);
                }
            } else {
                item.setStatus(MessageStatus.FAILED);
            }
        });
    }

    private void handleIncomingChat(ChatMessagePacket packet) {
        boolean isGroup = packet.isGroup();
        DeliveryMethod method = isGroup ? DeliveryMethod.GROUP : DeliveryMethod.SINGLE;
        long myId = currentUserId();
        boolean isSelf = packet.getSender() == myId;
        long peerKey = isGroup ? packet.getReceiver() : (isSelf ? packet.getReceiver() : packet.getSender());

        ensureSessionForIncoming(peerKey, method).thenAccept(session -> {
            if (session == null) {
                return;
            }
            long incomingSeq = packet.getSeq();
            long localSeq = session.getLocalSeq();
            if (incomingSeq > 0 && localSeq > 0 && incomingSeq <= localSeq) {
                return; // 幂等去重
            }

            MessageItemModel item = new MessageItemModel();
            item.setId(packet.getMsgId() > 0 ? packet.getMsgId() : IdGen.genId());
            item.setSeq(incomingSeq);
            item.setSessionId(session.getId());
            item.setSenderId(packet.getSender());
            item.setReceiverId(packet.getReceiver());
            item.setSelf(isSelf);
            item.setType(packet.getMessageType());
            item.setDeliveryMethod(method);
            item.setContent(packet.getContent());
            item.setMetadata(packet.getContentMetadata());
            item.setTimestamp(packet.getTimestamp() > 0 ? packet.getTimestamp() : System.currentTimeMillis());
            item.setStatus(MessageStatus.DELIVERED);
            fillSenderMeta(item, session, packet.getSender(), isSelf, isGroup);

            // 检测 seq 空洞则先补拉漏消息
            if (incomingSeq > 0 && localSeq > 0 && incomingSeq > localSeq + 1 && session.getConversationId() != null) {
                ApiService.syncMessages(session.getConversationId(), localSeq, 100).whenComplete((missed, err) -> {
                    if (err == null && missed != null && !missed.isEmpty()) {
                        List<MessageItemModel> models = convertMessageInfos(session, missed);
                        boolean containsCurrent = models.stream().anyMatch(m -> m.getSeq() == incomingSeq);
                        if (!containsCurrent) {
                            models.add(item);
                        }
                        Platform.runLater(() -> mergeSynced(session, models));
                    } else {
                        appendAndPromote(session, item);
                    }
                });
            } else {
                appendAndPromote(session, item);
            }
        });
    }

    private void handleIncomingSignaling(SignalingPacket packet) {
        boolean isGroup = packet.isGroup();
        DeliveryMethod method = isGroup ? DeliveryMethod.GROUP : DeliveryMethod.SINGLE;
        long myId = currentUserId();
        boolean isSelf = packet.getSender() == myId;
        long peerKey = isGroup ? packet.getReceiver() : (isSelf ? packet.getReceiver() : packet.getSender());

        ensureSessionForIncoming(peerKey, method).thenAccept(session -> {
            BiConsumer<SessionModel, SignalingPacket> handler = this.signalingHandler;
            if (session != null && handler != null) {
                Platform.runLater(() -> handler.accept(session, packet));
            }
        });
    }

    private CompletableFuture<SessionModel> ensureSessionForIncoming(long receiverId, DeliveryMethod method) {
        SessionModel existing = sessionByReceiver.get(receiverId);
        if (existing != null) {
            return CompletableFuture.completedFuture(existing);
        }
        return openOrCreateSessionWithoutSelect(receiverId, method);
    }

    private CompletableFuture<SessionModel> openOrCreateSessionWithoutSelect(Long receiverId, DeliveryMethod method) {
        return ApiService.createUserSession(receiverId, method).thenApply(sessionId -> {
            UserInfo me = currentUser.get();
            SessionModel model = new SessionModel();
            model.setId(sessionId);
            model.setUserId(me != null ? me.getId() : null);
            model.setReceiverUserId(receiverId);
            model.setDeliveryMethod(method);
            if (me != null && me.getId() != null) {
                model.setConversationId(ConversationIdUtil.of(me.getId(), receiverId, method == DeliveryMethod.GROUP));
            }
            if (method == DeliveryMethod.GROUP) {
                UserGroupInfo g = groupById.get(receiverId);
                model.setName(g != null ? (g.getNote() != null && !g.getNote().isBlank() ? g.getNote() : g.getGroupName()) : "群聊");
                model.setAvatar(g != null ? g.getAvatar() : "");
            } else {
                UserFriendInfo f = friendById.get(receiverId);
                model.setName(f != null ? (f.getNote() != null && !f.getNote().isBlank() ? f.getNote() : f.getNickname()) : "联系人");
                model.setAvatar(f != null ? f.getAvatar() : "");
            }
            model.setLastMsgTime(System.currentTimeMillis());
            model.refreshPreview();

            CompletableFuture<SessionModel> fxDone = new CompletableFuture<>();
            Platform.runLater(() -> {
                SessionModel doubleCheck = sessionByReceiver.get(receiverId);
                if (doubleCheck != null) {
                    fxDone.complete(doubleCheck);
                    return;
                }
                if (model.getId() != null) {
                    sessionById.put(model.getId(), model);
                }
                sessionByReceiver.put(receiverId, model);
                sessions.add(0, model);
                fxDone.complete(model);
            });
            return fxDone.join();
        });
    }

    private void syncAllOnReconnect() {
        ApiService.fetchUserSessions().thenAccept(serverList -> {
            if (serverList == null) {
                return;
            }
            Platform.runLater(() -> reconcileServerSessionsAndSync(null, serverList));
        }).exceptionally(e -> {
            log.error("Reconnect sync failed", e);
            return null;
        });
    }

    private void mergeSynced(SessionModel session, List<MessageItemModel> incoming) {
        List<MessageItemModel> toAdd = deduplicateAgainstSession(session, incoming);
        for (MessageItemModel m : incoming) {
            if (m != null) {
                session.advanceLocalSeq(m.getSeq());
            }
        }
        toAdd.sort(Comparator.comparingLong(MessageItemModel::getTimestamp));
        for (MessageItemModel m : toAdd) {
            appendAndPromote(session, m);
        }
    }

    private void appendAndPromote(SessionModel session, MessageItemModel item) {
        Platform.runLater(() -> {
            if (session.isMessageInit() || selectedSession.get() == session) {
                session.getMessages().add(item);
            }
            session.advanceLocalSeq(item.getSeq());
            session.advanceLocalLastMsgTime(item.getTimestamp());
            session.setLocalMsgCount(session.getLocalMsgCount() + 1);
            localHighWaterTs = Math.max(localHighWaterTs, item.getTimestamp());
            session.setLastMsgType(item.getType());
            session.setLastMsgContent(item.getContent());
            session.setLastUserName(item.getName());
            session.setLastMsgTime(item.getTimestamp());
            session.refreshPreview();

            if (!item.isSelf() && selectedSession.get() != session) {
                session.setUnreadCount(session.getUnreadCount() + 1);
                recalcTotalUnread();
            }

            // 将活跃会话置顶
            int idx = sessions.indexOf(session);
            if (idx > 0) {
                sessions.remove(idx);
                sessions.add(0, session);
            }

            LocalDatabase.getInstance().upsertSessionAsync(session);
            if (item.getStatus() == MessageStatus.DELIVERED) {
                LocalDatabase.getInstance().upsertMessageAsync(item, session.getConversationId());
            }

            BiConsumer<SessionModel, MessageItemModel> listener = this.onMessageAppended;
            if (listener != null) {
                listener.accept(session, item);
            }
            if (!item.isSelf()) {
                BiConsumer<SessionModel, MessageItemModel> incomingListener = this.onIncomingMessage;
                if (incomingListener != null) {
                    incomingListener.accept(session, item);
                }
            }
        });
    }

    private void sendPacketWithAck(ChatMessagePacket packet, MessageItemModel item, Long ackId) {
        pendingAckMap.put(ackId, item);
        ScheduledFuture<?> timeout = ackScheduler.schedule(() -> {
            MessageItemModel pending = pendingAckMap.remove(ackId);
            ackTimeoutMap.remove(ackId);
            if (pending != null) {
                Platform.runLater(() -> pending.setStatus(MessageStatus.FAILED));
            }
        }, 12, TimeUnit.SECONDS);
        ackTimeoutMap.put(ackId, timeout);

        if (!writePacket(packet)) {
            timeout.cancel(false);
            pendingAckMap.remove(ackId);
            ackTimeoutMap.remove(ackId);
            Platform.runLater(() -> item.setStatus(MessageStatus.FAILED));
        }
    }

    private boolean writePacket(Packet packet) {
        ClientContext ctx = ClientContextHolder.clientContext();
        if (ctx == null || ctx.channel() == null || !ctx.channel().isActive()) {
            return false;
        }
        Channel ch = ctx.channel();
        ch.writeAndFlush(packet);
        return true;
    }

    private MessageItemModel createLocalMessage(
            SessionModel session,
            Long ackId,
            MessageType type,
            String content,
            MessageMetadata meta,
            MessageStatus status) {
        UserInfo me = currentUser.get();
        MessageItemModel item = new MessageItemModel();
        item.setId(ackId);
        item.setAckId(ackId);
        item.setSessionId(session.getId());
        item.setSenderId(me != null ? me.getId() : 0L);
        item.setReceiverId(session.getReceiverUserId());
        item.setSelf(true);
        item.setName(me != null ? me.getNickname() : "");
        item.setAvatar(me != null ? me.getAvatar() : "");
        item.setType(type);
        item.setDeliveryMethod(session.getDeliveryMethod());
        item.setContent(content);
        item.setMetadata(meta);
        item.setTimestamp(System.currentTimeMillis());
        item.setStatus(status);
        return item;
    }

    private List<MessageItemModel> convertMessageInfos(SessionModel session, List<MessageInfo> list) {
        long myId = currentUserId();
        UserInfo me = currentUser.get();
        List<MessageItemModel> result = new ArrayList<>(list.size());
        for (MessageInfo info : list) {
            MessageItemModel item = new MessageItemModel();
            item.setId(info.getId());
            item.setSeq(info.getSeq() != null ? info.getSeq() : 0L);
            item.setSessionId(session.getId());
            item.setSenderId(info.getSenderUserId());
            item.setReceiverId(info.getReceiverUserId());
            boolean isSelf = info.getSenderUserId() != null && info.getSenderUserId() == myId;
            item.setSelf(isSelf);
            item.setType(info.getType() != null ? MessageType.findMessageTypeByValue(info.getType()) : MessageType.TEXT);
            item.setDeliveryMethod(info.getDeliveryMethod() != null ? info.getDeliveryMethod() : session.getDeliveryMethod());
            item.setContent(info.getContent());
            item.setMetadata(info.getContentMetadata());
            item.setTimestamp(info.getSendTime() != null ? info.getSendTime() : 0L);
            item.setStatus(MessageStatus.DELIVERED);
            if (isSelf) {
                item.setName(me != null ? me.getNickname() : info.getName());
                item.setAvatar(me != null ? me.getAvatar() : info.getAvatar());
            } else {
                item.setName(info.getName() != null ? info.getName() : session.getName());
                item.setAvatar(info.getAvatar() != null ? info.getAvatar() : session.getAvatar());
            }
            result.add(item);
        }
        return result;
    }

    private void fillSenderMeta(MessageItemModel item, SessionModel session, long senderId, boolean isSelf, boolean isGroup) {
        if (isSelf) {
            UserInfo me = currentUser.get();
            item.setName(me != null ? me.getNickname() : "");
            item.setAvatar(me != null ? me.getAvatar() : "");
        } else if (isGroup) {
            UserGroupInfo g = groupById.get(session.getReceiverUserId());
            GroupUserInfo member = null;
            if (g != null && g.getGroupUserInfos() != null) {
                for (GroupUserInfo u : g.getGroupUserInfos()) {
                    if (u.getId() != null && u.getId() == senderId) {
                        member = u;
                        break;
                    }
                }
            }
            item.setName(member != null ? (member.getNote() != null && !member.getNote().isBlank() ? member.getNote() : member.getNickname()) : String.valueOf(senderId));
            item.setAvatar(member != null ? member.getAvatar() : "");
        } else {
            item.setName(session.getName());
            item.setAvatar(session.getAvatar());
        }
    }

    private SessionModel mergeServerSessionInto(SessionModel existing, UserSessionInfo info) {
        existing.setUserId(info.getUserId());
        existing.setReceiverUserId(info.getReceiverUserId());
        if (info.getConversationId() != null) {
            existing.setConversationId(info.getConversationId());
        }
        existing.setDeliveryMethod(info.getDeliveryMethod());
        existing.setName(info.getName());
        existing.setAvatar(info.getAvatar());
        long srvTime = info.getLastMsgTime() != null ? info.getLastMsgTime() : 0L;
        existing.advanceServerLastMsgTime(srvTime);
        if (srvTime >= existing.getLastMsgTime()) {
            existing.setLastMsgType(info.getLastMsgType());
            existing.setLastMsgContent(info.getLastMsgContent());
            existing.setLastUserName(info.getLastUserName());
            existing.setLastMessageMetadata(info.getLastMessageMetadata());
            existing.setLastMsgTime(srvTime);
        }
        if (selectedSession.get() != existing) {
            int srvUnread = info.getUnreadMessageCount() != null ? info.getUnreadMessageCount() : 0;
            existing.setUnreadCount(Math.max(existing.getUnreadCount(), srvUnread));
        }
        if (info.getMaxSeq() != null) {
            existing.advanceServerMaxSeq(info.getMaxSeq());
        }
        existing.refreshPreview();
        return existing;
    }

    private SessionModel toSessionModel(UserSessionInfo info) {
        SessionModel m = new SessionModel();
        m.setId(info.getId());
        m.setUserId(info.getUserId());
        m.setReceiverUserId(info.getReceiverUserId());
        m.setConversationId(info.getConversationId());
        m.setDeliveryMethod(info.getDeliveryMethod());
        m.setName(info.getName());
        m.setAvatar(info.getAvatar());
        m.setLastMsgType(info.getLastMsgType());
        m.setLastMsgContent(info.getLastMsgContent());
        m.setLastUserName(info.getLastUserName());
        m.setLastMessageMetadata(info.getLastMessageMetadata());
        long srvTime = info.getLastMsgTime() != null ? info.getLastMsgTime() : 0L;
        m.setLastMsgTime(srvTime);
        m.advanceServerLastMsgTime(srvTime);
        m.setUnreadCount(info.getUnreadMessageCount() != null ? info.getUnreadMessageCount() : 0);
        if (info.getMaxSeq() != null) {
            m.advanceServerMaxSeq(info.getMaxSeq());
        }
        m.refreshPreview();
        return m;
    }

    private void recalcTotalUnread() {
        int sum = 0;
        for (SessionModel s : sessions) {
            sum += s.getUnreadCount();
        }
        totalUnreadCount.set(sum);
    }

    public long currentUserId() {
        UserInfo u = currentUser.get();
        return u != null && u.getId() != null ? u.getId() : 0L;
    }

    private MessageMetadata baseFileMetadata(File file, String mime) {
        MessageMetadata meta = new MessageMetadata();
        meta.setName(file.getName());
        long size = file.length();
        meta.setSize(size);
        meta.setSizeDesc(formatSize(size));
        meta.setMediaType(mime);
        return meta;
    }

    private static String formatSize(long size) {
        if (size >= 1024L * 1024L) {
            return String.format("%.1f MB", size / (1024.0 * 1024.0));
        }
        if (size >= 1024L) {
            return String.format("%.1f KB", size / 1024.0);
        }
        return size + " B";
    }

    private static String probeMime(File file) {
        try {
            String mime = Files.probeContentType(file.toPath());
            if (mime != null) {
                return mime;
            }
        } catch (Exception ignored) {
        }
        String name = file.getName().toLowerCase(Locale.ROOT);
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) return "image/jpeg";
        if (name.endsWith(".gif")) return "image/gif";
        if (name.endsWith(".webp")) return "image/webp";
        if (name.endsWith(".mp4") || name.endsWith(".mov") || name.endsWith(".mkv")) return "video/mp4";
        return "application/octet-stream";
    }

    public void reset() {
        if (cmdHandler != null) {
            cmdHandler.removeObserver(this.getClass());
            cmdHandler = null;
        }
        LocalDatabase.getInstance().close();
        for (ScheduledFuture<?> f : ackTimeoutMap.values()) {
            f.cancel(false);
        }
        ackTimeoutMap.clear();
        pendingAckMap.clear();
        sessionById.clear();
        sessionByReceiver.clear();
        friendById.clear();
        groupById.clear();
        localHighWaterTs = 0L;
        Platform.runLater(() -> {
            selectedSession.set(null);
            sessions.clear();
            friends.clear();
            groups.clear();
            currentUser.set(null);
            totalUnreadCount.set(0);
            connectionState.set(Client.ConnectionState.CLOSED);
        });
    }
}
