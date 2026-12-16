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
import org.imtp.common.enums.SystemNotifyType;
import org.imtp.common.packet.*;
import org.imtp.common.packet.base.Packet;
import org.imtp.common.packet.body.*;
import org.imtp.common.utils.ConversationIdUtil;
import org.imtp.common.utils.JsonUtil;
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
    private static final int SESSION_PAGE_SIZE = 50;
    private static final int BIG_GAP_THRESHOLD = 200;
    private static final int BATCH_SYNC_CHUNK_SIZE = 25;
    /** 分级 ACK 超时重试阶梯：首传等 4s -> 重试1等 6s -> 重试2等 8s（总窗口 18s，全程复用原 ackId 幂等） */
    static final long[] ACK_RETRY_DELAYS_MS = {4000L, 6000L, 8000L};
    private static final int MAX_FAILED_OUTBOX_SIZE = 128;
    private static final Comparator<SessionModel> SESSION_ORDER = (a, b) -> {
        int cmp = Long.compare(b.getLastMsgTime(), a.getLastMsgTime());
        if (cmp != 0) {
            return cmp;
        }
        long idA = a.getId() != null ? a.getId() : 0L;
        long idB = b.getId() != null ? b.getId() : 0L;
        return Long.compare(idB, idA);
    };
    private static final Comparator<MessageItemModel> MESSAGE_ORDER = (a, b) -> {
        long seqA = a != null ? a.getSeq() : 0L;
        long seqB = b != null ? b.getSeq() : 0L;
        if (seqA > 0 && seqB > 0) {
            int seqCmp = Long.compare(seqA, seqB);
            if (seqCmp != 0) {
                return seqCmp;
            }
        }
        long tsA = a != null ? a.getTimestamp() : 0L;
        long tsB = b != null ? b.getTimestamp() : 0L;
        int tsCmp = Long.compare(tsA, tsB);
        if (tsCmp != 0) {
            return tsCmp;
        }
        long idA = a != null && a.getId() != null ? a.getId() : 0L;
        long idB = b != null && b.getId() != null ? b.getId() : 0L;
        return Long.compare(idA, idB);
    };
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
    private final Map<Long, PendingAckEntry> pendingAckMap = new ConcurrentHashMap<>();
    private final Map<Long, ChatMessagePacket> failedOutboxMap = new ConcurrentHashMap<>();
    private final Map<Long, ScheduledFuture<?>> pendingReadReportMap = new ConcurrentHashMap<>();
    private final Map<Long, Long> lastReportedReadSeqMap = new ConcurrentHashMap<>();

    private final ScheduledExecutorService ackScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "imtp-ack-timer");
        t.setDaemon(true);
        return t;
    });
    private final Semaphore offlineSyncPermits = new Semaphore(3);
    private volatile long localHighWaterTs = 0L;
    private volatile boolean sessionsHasMore = true;
    private volatile boolean sessionsLoadingMore = false;
    private volatile Long sessionCursorTime = null;
    private volatile Long sessionCursorId = null;
    @Getter
    private boolean reorderingSessions = false;

    private void mutateSessions(Runnable action) {
        reorderingSessions = true;
        try {
            action.run();
        } finally {
            reorderingSessions = false;
        }
    }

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
                mutateSessions(() -> sessions.setAll(cachedSessions));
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
        CompletableFuture<List<UserSessionInfo>> sessionsFuture = ApiService.fetchUserSessions(null, null, SESSION_PAGE_SIZE)
                .exceptionally(e -> {
                    log.error("Fetch sessions failed, keeping local SQLite cache", e);
                    return null;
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

                reconcileServerSessionsAndSync(localList, sessionList, false);
            });
        });
    }

    /**
     * 滚动触底继续按 (cursorTime, cursorId) 游标加载下一页 50 条会话
     */
    public void loadMoreSessions() {
        if (!sessionsHasMore || sessionsLoadingMore || sessionCursorTime == null || sessionCursorId == null) {
            return;
        }
        sessionsLoadingMore = true;
        final Long cTime = sessionCursorTime;
        final Long cId = sessionCursorId;
        ApiService.fetchUserSessions(cTime, cId, SESSION_PAGE_SIZE).whenComplete((page, err) -> {
            Platform.runLater(() -> {
                sessionsLoadingMore = false;
                if (err != null || page == null) {
                    log.warn("Load more sessions failed: {}", err != null ? err.getMessage() : "null page");
                    return;
                }
                reconcileServerSessionsAndSync(null, page, true);
            });
        });
    }

    /**
     * Step 2 & Step 3 统一收敛：合并服务端会话水位并对存在离线缺口的会话主动发起后台增量同步
     * - serverList == null 代表网络/服务端失败，严格保留本地 SQLite 缓存不清空
     */
    private void reconcileServerSessionsAndSync(
            List<SessionModel> localFallbackList,
            List<UserSessionInfo> serverList,
            boolean isAppendPage) {
        if (serverList == null) {
            log.warn("Skip reconciling sessions because server fetch failed; preserving local cache");
            return;
        }

        boolean pageHasMore = serverList.size() >= SESSION_PAGE_SIZE;
        if (isAppendPage) {
            sessionsHasMore = pageHasMore;
            if (!serverList.isEmpty()) {
                UserSessionInfo last = serverList.get(serverList.size() - 1);
                sessionCursorTime = last.getLastMsgTime() != null ? last.getLastMsgTime() : 0L;
                sessionCursorId = last.getId();
            }
        } else if (sessionCursorTime == null) {
            sessionsHasMore = pageHasMore;
            if (!serverList.isEmpty()) {
                UserSessionInfo last = serverList.get(serverList.size() - 1);
                sessionCursorTime = last.getLastMsgTime() != null ? last.getLastMsgTime() : 0L;
                sessionCursorId = last.getId();
            }
        }

        Map<Long, SessionModel> existingById = new HashMap<>(sessionById);
        if (localFallbackList != null) {
            for (SessionModel local : localFallbackList) {
                if (local != null && local.getId() != null) {
                    existingById.putIfAbsent(local.getId(), local);
                }
            }
        }

        // 若服务端第一页已返回全部会话（< SESSION_PAGE_SIZE），则移除已在其他端被删除的旧本地会话
        boolean fullSnapshot = !isAppendPage && !pageHasMore;
        Map<Long, SessionModel> mergedById = new HashMap<>();
        if (!fullSnapshot) {
            mergedById.putAll(existingById);
        }

        List<SessionModel> touchedModels = new ArrayList<>(serverList.size());
        for (UserSessionInfo info : serverList) {
            if (info == null) {
                continue;
            }
            SessionModel existing = info.getId() != null ? existingById.get(info.getId()) : null;
            SessionModel model = existing != null ? mergeServerSessionInto(existing, info) : toSessionModel(info);
            ensureConversationId(model);
            if (model.getId() != null) {
                mergedById.put(model.getId(), model);
            }
            touchedModels.add(model);
        }

        if (fullSnapshot) {
            for (Long oldId : existingById.keySet()) {
                if (!mergedById.containsKey(oldId)) {
                    LocalDatabase.getInstance().deleteSessionAsync(oldId);
                }
            }
        }

        List<SessionModel> allModels = new ArrayList<>(mergedById.values());
        allModels.sort(SESSION_ORDER);
        sessionById.clear();
        sessionByReceiver.clear();
        for (SessionModel m : allModels) {
            if (m.getId() != null) {
                sessionById.put(m.getId(), m);
            }
            if (m.getReceiverUserId() != null) {
                sessionByReceiver.put(m.getReceiverUserId(), m);
            }
        }

        mutateSessions(() -> sessions.setAll(allModels));
        recalcTotalUnread();
        if (!touchedModels.isEmpty()) {
            LocalDatabase.getInstance().upsertSessionsAsync(touchedModels);
        }

        // Step 3: 后台主动增量拉齐本批存在离线缺口的会话（小缺口批量打包，大缺口/冷启动单会话拉最新屏）
        runActiveOfflineSync(touchedModels);
    }

    private void runActiveOfflineSync(List<SessionModel> models) {
        if (models == null || models.isEmpty()) {
            return;
        }
        List<SessionModel> pending = new ArrayList<>();
        SessionModel current = selectedSession.get();
        if (current != null && models.contains(current) && current.needsOfflineSync()) {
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

        List<SessionModel> batchCandidates = new ArrayList<>();
        List<SessionModel> singleCandidates = new ArrayList<>();
        for (SessionModel s : pending) {
            ensureConversationId(s);
            long gap = s.getServerMaxSeq() - s.getLocalSeq();
            if (s.getLocalMsgCount() > 0
                    && s.getLocalSeq() > 0
                    && gap > 0
                    && gap <= BIG_GAP_THRESHOLD
                    && s.getConversationId() != null) {
                batchCandidates.add(s);
            } else {
                singleCandidates.add(s);
            }
        }

        log.info("Starting active offline sync: batch={}, single={}", batchCandidates.size(), singleCandidates.size());

        if (!batchCandidates.isEmpty()) {
            for (int i = 0; i < batchCandidates.size(); i += BATCH_SYNC_CHUNK_SIZE) {
                List<SessionModel> chunk = new ArrayList<>(
                        batchCandidates.subList(i, Math.min(i + BATCH_SYNC_CHUNK_SIZE, batchCandidates.size())));
                Thread.ofVirtual().name("oxygen-batch-sync-" + i).start(() -> runBatchOfflineSyncChunk(chunk));
            }
        }

        for (SessionModel target : singleCandidates) {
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

    private void runBatchOfflineSyncChunk(List<SessionModel> chunk) {
        List<SessionModel> locked = new ArrayList<>(chunk.size());
        Map<String, SessionModel> byConv = new LinkedHashMap<>();
        Map<Long, long[]> snapshots = new HashMap<>();
        List<BatchSyncRequest.Item> items = new ArrayList<>(chunk.size());

        for (SessionModel s : chunk) {
            synchronized (s) {
                if (s.isSyncingDelta()) {
                    continue;
                }
                s.setSyncingDelta(true);
            }
            locked.add(s);
            byConv.put(s.getConversationId(), s);
            snapshots.put(s.getId(), new long[]{s.getLocalSeq(), s.getLocalLastMsgTime(), s.getLocalMsgCount()});
            int needLimit = (int) Math.min(100L, Math.max(20L, s.getServerMaxSeq() - s.getLocalSeq()));
            items.add(new BatchSyncRequest.Item(s.getId(), s.getConversationId(), s.getLocalSeq(), needLimit));
        }

        if (items.isEmpty()) {
            return;
        }

        List<SessionModel> needFollowUp = new ArrayList<>();
        try {
            BatchSyncResponse resp = ApiService.batchSyncMessages(new BatchSyncRequest(items)).join();
            Map<String, BatchSyncResponse.ConversationSyncResult> results =
                    resp != null && resp.getResults() != null ? resp.getResults() : Map.of();

            for (Map.Entry<String, SessionModel> entry : byConv.entrySet()) {
                SessionModel s = entry.getValue();
                BatchSyncResponse.ConversationSyncResult r = results.get(entry.getKey());
                long[] snap = snapshots.get(s.getId());
                if (r != null && r.getMessages() != null && !r.getMessages().isEmpty()) {
                    List<MessageItemModel> converted = convertMessageInfos(s, r.getMessages());
                    applyOfflineMessages(s, converted, false, snap[0], snap[1], (int) snap[2]);
                    if (r.isHasMore() && r.getMaxSeq() != null && r.getMaxSeq() < s.getServerMaxSeq()) {
                        needFollowUp.add(s);
                    }
                } else if (s.needsOfflineSync()) {
                    needFollowUp.add(s);
                }
            }
        } catch (Exception e) {
            log.warn("Batch offline sync failed, falling back to single session sync: {}", e.getMessage());
            needFollowUp.addAll(locked);
        } finally {
            for (SessionModel s : locked) {
                boolean pendingRerun;
                synchronized (s) {
                    s.setSyncingDelta(false);
                    pendingRerun = s.isGapSyncPending() && s.needsOfflineSync();
                    s.setGapSyncPending(false);
                }
                if (pendingRerun && !needFollowUp.contains(s)) {
                    needFollowUp.add(s);
                }
            }
        }

        for (SessionModel s : needFollowUp) {
            try {
                offlineSyncPermits.acquire();
                syncSessionOfflineBlocking(s);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } finally {
                offlineSyncPermits.release();
            }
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
                scheduleReadReport(session);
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

    private void scheduleReadReport(SessionModel session) {
        if (session == null || session.getId() == null) {
            return;
        }
        ensureConversationId(session);
        // 已读水位仅推进到已连续同步并可见的水位，避免存在未拉取空洞时提前把漏消息标为已读
        long targetSeq = session.getLocalSeq() > 0 ? session.getLocalSeq() : session.getServerMaxSeq();
        if (targetSeq <= 0) {
            return;
        }
        session.advanceReadSeq(targetSeq);
        long sid = session.getId();
        Long alreadyReported = lastReportedReadSeqMap.get(sid);
        if (alreadyReported != null && alreadyReported >= targetSeq) {
            return;
        }
        ScheduledFuture<?> prev = pendingReadReportMap.remove(sid);
        if (prev != null) {
            prev.cancel(false);
        }
        String convId = session.getConversationId();
        ScheduledFuture<?> task = ackScheduler.schedule(() -> {
            pendingReadReportMap.remove(sid);
            long syncedTarget = session.getLocalSeq() > 0 ? session.getLocalSeq() : session.getServerMaxSeq();
            long latestSeq = Math.max(session.getReadSeq(), syncedTarget);
            Long prevSent = lastReportedReadSeqMap.get(sid);
            if (latestSeq <= 0 || (prevSent != null && prevSent >= latestSeq)) {
                return;
            }
            lastReportedReadSeqMap.put(sid, latestSeq);
            ApiService.markSessionRead(sid, convId, latestSeq).whenComplete((resp, err) -> {
                if (err != null) {
                    lastReportedReadSeqMap.remove(sid, latestSeq);
                    log.debug("Mark session {} read failed: {}", sid, err.getMessage());
                }
            });
        }, 300, TimeUnit.MILLISECONDS);
        pendingReadReportMap.put(sid, task);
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
                        session.getMessages().sort(MESSAGE_ORDER);
                    }
                    session.setPrevMsgId(session.getMessages().get(0).getId());
                    session.setOldestSeq(session.getMessages().get(0).getSeq());
                    for (MessageItemModel m : session.getMessages()) {
                        session.advanceLocalSeqContinuous(m.getSeq());
                        session.advanceLocalLastMsgTime(m.getTimestamp());
                    }
                    session.reconcileContiguousLocalSeq();
                    session.setLocalMsgCount(Math.max(session.getLocalMsgCount(), session.getMessages().size()));
                    session.setHasMore(!session.isHistoryExhausted() || cached.size() >= PAGE_SIZE);
                    session.setMessageInit(true);
                    session.setLoadingMore(false);

                    if (selectedSession.get() == session) {
                        scheduleReadReport(session);
                    }
                    if (session.needsOfflineSync() && !session.isSyncingDelta()) {
                        Thread.ofVirtual().name("oxygen-session-sync-" + session.getId())
                                .start(() -> syncSessionOfflineBlocking(session));
                    }
                    return;
                }

                // 本地库尚无该会话记录：拉取服务端首屏并落盘
                ApiService.fetchMessages(session.getId(), null, null, PAGE_SIZE).whenComplete((page, err) -> {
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
                            session.setOldestSeq(items.get(0).getSeq());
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
                        if (selectedSession.get() == session) {
                            scheduleReadReport(session);
                        }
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
                session.setGapSyncPending(true);
                return;
            }
            session.setSyncingDelta(true);
            session.setGapSyncPending(false);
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
            long seqGap = targetMaxSeq - beforeLocalSeq;

            // 路径 A：本地已有连续同步水位且缺口 <= BIG_GAP_THRESHOLD -> 单一串行分页补拉 syncMessages
            // 每页严格按服务端实际返回批次的最大 seq 推进游标，绝不混入乱序实时帧导致跳过中间页
            if (beforeLocalCount > 0 && beforeLocalSeq > 0 && seqGap > 0 && seqGap <= BIG_GAP_THRESHOLD && convId != null) {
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
                        // 按单页即时落库并推进连续游标，防止多页补拉中途失败时丢失已拉完页进度
                        applyOfflineMessages(session, converted, false, cursor, beforeLocalTs, beforeLocalCount);
                        long latestTarget = session.getServerMaxSeq();
                        if (batchMaxSeq <= cursor || batch.size() < 100 || batchMaxSeq >= latestTarget) {
                            break;
                        }
                        cursor = batchMaxSeq;
                    }
                } catch (Exception syncErr) {
                    log.warn("syncMessages failed for session {} (conv={}), falling back to fetchMessages: {}",
                            session.getId(), convId, syncErr.getMessage());
                }
            }

            // 路径 B：大缺口（> BIG_GAP_THRESHOLD 直接截断拉最新一屏，上滑时自动按 seq 断层补齐）、本地为空或兜底
            if (fetched.isEmpty() && (beforeLocalCount == 0
                    || session.getServerLastMsgTime() > beforeLocalTs
                    || session.getServerMaxSeq() > session.getLocalSeq())) {
                ApiService.MessagePage page = ApiService.fetchMessages(session.getId(), null, null, PAGE_SIZE).join();
                if (page != null && page.getList() != null && !page.getList().isEmpty()) {
                    fetched.addAll(convertMessageInfos(session, page.getList()));
                    usedFetchFallback = true;
                    boolean isBigGap = beforeLocalCount > 0 && seqGap > BIG_GAP_THRESHOLD;
                    boolean more = isBigGap || (page.getTotal() > 0
                            ? page.getTotal() > page.getList().size()
                            : page.getList().size() >= PAGE_SIZE);
                    Platform.runLater(() -> {
                        session.setHasMore(more);
                        if (!isBigGap) {
                            session.setHistoryExhausted(!more);
                        } else {
                            session.setHistoryExhausted(false);
                        }
                    });
                    applyOfflineMessages(session, fetched, true, beforeLocalSeq, beforeLocalTs, beforeLocalCount);
                }
            }
        } catch (Exception e) {
            log.warn("Offline sync failed for session {}: {}", session.getId(), e.getMessage());
        } finally {
            boolean rerun;
            synchronized (session) {
                session.setSyncingDelta(false);
                rerun = session.isGapSyncPending() && session.needsOfflineSync();
                session.setGapSyncPending(false);
            }
            if (rerun) {
                requestGapSync(session);
            }
        }
    }

    private void applyOfflineMessages(
            SessionModel session,
            List<MessageItemModel> fetched,
            boolean usedFetchFallback,
            long beforeLocalSeq,
            long beforeLocalTs,
            int beforeLocalCount) {
        if (fetched == null || fetched.isEmpty()) {
            return;
        }
        String convId = session.getConversationId();
        fetched.sort(Comparator.comparingLong(MessageItemModel::getTimestamp));
        LocalDatabase.getInstance().upsertMessagesAsync(fetched, convId);

        Platform.runLater(() -> {
            long pageMaxSeq = 0L;
            for (MessageItemModel m : fetched) {
                if (m.getSeq() > pageMaxSeq) {
                    pageMaxSeq = m.getSeq();
                }
                session.advanceLocalLastMsgTime(m.getTimestamp());
                localHighWaterTs = Math.max(localHighWaterTs, m.getTimestamp());
            }
            if (pageMaxSeq > 0) {
                session.advanceLocalSeq(pageMaxSeq);
                session.reconcileContiguousLocalSeq();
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

            // 若该会话已经初始化或正在展示且未处于历史空降窗口，将增量消息去重并入当前消息列表
            if (!session.isDetachedHistory() && (session.isMessageInit() || selectedSession.get() == session)) {
                List<MessageItemModel> toAdd = deduplicateAgainstSession(session, fetched);
                if (!toAdd.isEmpty()) {
                    session.getMessages().addAll(toAdd);
                    session.getMessages().sort(MESSAGE_ORDER);
                    session.setPrevMsgId(session.getMessages().get(0).getId());
                    session.setOldestSeq(session.getMessages().get(0).getSeq());
                    session.setLocalMsgCount(Math.max(session.getLocalMsgCount(), session.getMessages().size()));
                    BiConsumer<SessionModel, MessageItemModel> listener = this.onMessageAppended;
                    if (listener != null) {
                        listener.accept(session, toAdd.get(toAdd.size() - 1));
                    }
                }
            }

            if (selectedSession.get() == session) {
                session.setUnreadCount(0);
                scheduleReadReport(session);
            } else {
                long highSeq = Math.max(session.getLocalSeq(), session.getServerMaxSeq());
                if (highSeq > 0) {
                    int exactUnread = highSeq > session.getReadSeq()
                            ? (int) Math.min(Integer.MAX_VALUE, highSeq - session.getReadSeq())
                            : 0;
                    session.setUnreadCount(exactUnread);
                }
            }
            recalcTotalUnread();

            // 按最新消息时间保持会话列表顺序
            mutateSessions(() -> sessions.sort(SESSION_ORDER));
            LocalDatabase.getInstance().upsertSessionAsync(session);
        });
    }

    /**
     * Local-First 上滑触顶加载更早历史消息（统一 beforeSeq + 免建表大缺口自动检测）：
     * 1. 优先查询本地 SQLite（seq < currentMinSeq）；
     * 2. 若本地第一条与 currentMinSeq - 1 连续，零网络延迟直接返回；
     * 3. 若本地为空或检测到 seq 断层（大缺口截断场景），穿透服务端 beforeSeq 拉齐并落盘。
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
        long currentMinSeq = oldest.getSeq();
        long beforeTs = oldest.getTimestamp();
        long beforeId = oldest.getId() != null ? oldest.getId() : Long.MAX_VALUE;

        CompletableFuture<List<MessageItemModel>> localFuture = currentMinSeq > 0
                ? LocalDatabase.getInstance().loadOlderMessagesBySeq(session.getId(), currentMinSeq, PAGE_SIZE)
                : LocalDatabase.getInstance().loadOlderMessages(session.getId(), beforeTs, beforeId, PAGE_SIZE);

        localFuture.whenComplete((localOlder, dbErr) -> Platform.runLater(() -> {
            List<MessageItemModel> dedupLocal = deduplicateAgainstSession(session, localOlder);
            // 检测大缺口断层：本地更早一条的 seq 小于 currentMinSeq - 1 时，需穿透服务端按 beforeSeq 填补空洞
            boolean hasSeqGap = currentMinSeq > 1
                    && !dedupLocal.isEmpty()
                    && dedupLocal.get(dedupLocal.size() - 1).getSeq() > 0
                    && dedupLocal.get(dedupLocal.size() - 1).getSeq() < currentMinSeq - 1;

            if (!dedupLocal.isEmpty() && !hasSeqGap) {
                session.getMessages().addAll(0, dedupLocal);
                session.setPrevMsgId(session.getMessages().get(0).getId());
                session.setOldestSeq(session.getMessages().get(0).getSeq());
                session.setLoadingMore(false);
                log.debug("Session {} loaded {} older messages from local SQLite, skipped API",
                        session.getId(), dedupLocal.size());
                if (onDone != null) {
                    onDone.accept(dedupLocal.size());
                }
                return;
            }

            // 无断层且本地已无更早记录：若已知服务端历史已拉完则直接结束
            if (!hasSeqGap && (session.isHistoryExhausted() || (currentMinSeq <= 0 && session.getPrevMsgId() == null))) {
                session.setHasMore(false);
                session.setLoadingMore(false);
                if (onDone != null) {
                    onDone.accept(0);
                }
                return;
            }

            Long reqBeforeSeq = currentMinSeq > 0 ? currentMinSeq : null;
            Long reqPrevMsgId = reqBeforeSeq == null ? session.getPrevMsgId() : null;

            // 穿透拉取服务端更早一页并持久化到本地 SQLite
            ApiService.fetchMessages(session.getId(), reqBeforeSeq, reqPrevMsgId, PAGE_SIZE).whenComplete((page, err) -> {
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
                        session.setOldestSeq(session.getMessages().get(0).getSeq());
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

    public record JumpResult(int index, Long messageId, boolean found, boolean targetExists, boolean detached) {
    }

    /**
     * 方案一：按目标 seq/msgId 直接空降上下文窗口（优先命中内存/SQLite，缺失则一次请求 /around）
     */
    public void jumpToMessage(SessionModel session, MessageQuote quote, Consumer<JumpResult> onDone) {
        if (session == null || session.getId() == null || quote == null) {
            if (onDone != null) {
                onDone.accept(new JumpResult(-1, null, false, false, false));
            }
            return;
        }
        int memIdx = findQuotedMessageIndex(session.getMessages(), quote);
        if (memIdx >= 0) {
            MessageItemModel hit = session.getMessages().get(memIdx);
            if (onDone != null) {
                onDone.accept(new JumpResult(memIdx, hit.getId(), true, true, session.isDetachedHistory()));
            }
            return;
        }

        Long targetSeq = quote.getSeq();
        Long targetMsgId = quote.getId();
        if ((targetSeq == null || targetSeq <= 0) && (targetMsgId == null || targetMsgId <= 0)) {
            if (onDone != null) {
                onDone.accept(new JumpResult(-1, null, false, false, session.isDetachedHistory()));
            }
            return;
        }

        final int beforeCount = 15;
        final int afterCount = 15;
        long knownHighSeq = Math.max(session.getLocalSeq(), session.getServerMaxSeq());

        if (targetSeq != null && targetSeq > 0) {
            LocalDatabase.getInstance().loadMessagesAroundSeq(session.getId(), targetSeq, beforeCount, afterCount)
                    .whenComplete((local, dbErr) -> {
                        boolean localUsable = dbErr == null && local != null && local.targetExists()
                                && !local.messages().isEmpty()
                                && (local.olderCount() >= beforeCount || session.isHistoryExhausted())
                                && (local.newerCount() >= afterCount || targetSeq >= knownHighSeq);
                        if (localUsable) {
                            Platform.runLater(() -> {
                                JumpResult jr = applyAroundWindow(
                                        session, local.messages(), local.hasOlder(), local.hasNewer(), true, targetSeq, targetMsgId);
                                if (onDone != null) {
                                    onDone.accept(jr);
                                }
                            });
                            return;
                        }
                        fetchAroundFromServer(session, targetSeq, targetMsgId, beforeCount, afterCount, onDone);
                    });
        } else {
            fetchAroundFromServer(session, null, targetMsgId, beforeCount, afterCount, onDone);
        }
    }

    private void fetchAroundFromServer(
            SessionModel session,
            Long targetSeq,
            Long targetMsgId,
            int beforeCount,
            int afterCount,
            Consumer<JumpResult> onDone) {
        ApiService.fetchMessagesAround(session.getId(), targetSeq, targetMsgId, beforeCount, afterCount)
                .whenComplete((resp, err) -> Platform.runLater(() -> {
                    if (err != null || resp == null || resp.getMessages() == null || resp.getMessages().isEmpty()) {
                        if (onDone != null) {
                            onDone.accept(new JumpResult(-1, null, false, false, session.isDetachedHistory()));
                        }
                        return;
                    }
                    List<MessageItemModel> items = convertMessageInfos(session, resp.getMessages());
                    LocalDatabase.getInstance().upsertMessagesAsync(items, session.getConversationId());
                    long resolvedSeq = resp.getTargetSeq() != null && resp.getTargetSeq() > 0
                            ? resp.getTargetSeq()
                            : (targetSeq != null ? targetSeq : 0L);
                    JumpResult jr = applyAroundWindow(
                            session, items, resp.isHasOlder(), resp.isHasNewer(), resp.isTargetExists(), resolvedSeq, targetMsgId);
                    if (onDone != null) {
                        onDone.accept(jr);
                    }
                }));
    }

    private JumpResult applyAroundWindow(
            SessionModel session,
            List<MessageItemModel> rawItems,
            boolean hasOlder,
            boolean hasNewer,
            boolean targetExists,
            long targetSeq,
            Long targetMsgId) {
        List<MessageItemModel> items = new ArrayList<>(rawItems);
        items.sort(Comparator.comparingLong(MessageItemModel::getSeq)
                .thenComparingLong(MessageItemModel::getTimestamp));
        session.getMessages().setAll(items);
        if (!items.isEmpty()) {
            session.setPrevMsgId(items.get(0).getId());
            session.setOldestSeq(items.get(0).getSeq());
            for (MessageItemModel m : items) {
                session.advanceLocalSeq(m.getSeq());
                session.advanceLocalLastMsgTime(m.getTimestamp());
            }
        }
        session.setHasMore(hasOlder);
        session.setHistoryExhausted(!hasOlder);
        session.setHasNewer(hasNewer);
        session.setDetachedHistory(hasNewer);
        session.setLoadingMore(false);
        session.setLoadingNewer(false);
        session.setMessageInit(true);

        int hitIdx = -1;
        for (int i = 0; i < items.size(); i++) {
            MessageItemModel m = items.get(i);
            if ((targetSeq > 0 && m.getSeq() == targetSeq)
                    || (targetMsgId != null && targetMsgId.equals(m.getId()))) {
                hitIdx = i;
                break;
            }
        }
        if (hitIdx < 0 && !items.isEmpty()) {
            // 原消息被删时定位到最接近 targetSeq 的邻近消息
            hitIdx = 0;
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).getSeq() <= targetSeq) {
                    hitIdx = i;
                } else {
                    break;
                }
            }
        }
        Long hitId = hitIdx >= 0 ? items.get(hitIdx).getId() : null;
        return new JumpResult(hitIdx, hitId, hitIdx >= 0, targetExists, hasNewer);
    }

    /**
     * 历史窗口态向下滚动加载更新消息，追平最新消息后自动退出 detachedHistory
     */
    public void loadNewerMessages(SessionModel session, Consumer<Integer> onDone) {
        if (session == null || !session.isDetachedHistory() || !session.isHasNewer()
                || session.isLoadingNewer() || session.getMessages().isEmpty()) {
            if (onDone != null) {
                onDone.accept(0);
            }
            return;
        }
        session.setLoadingNewer(true);
        MessageItemModel newest = session.getMessages().get(session.getMessages().size() - 1);
        long afterSeq = newest.getSeq();
        long knownHighSeq = Math.max(session.getLocalSeq(), session.getServerMaxSeq());

        LocalDatabase.getInstance().loadNewerMessagesBySeq(session.getId(), afterSeq, PAGE_SIZE + 1)
                .whenComplete((localNewer, dbErr) -> Platform.runLater(() -> {
                    boolean localContinuous = dbErr == null && localNewer != null && !localNewer.isEmpty()
                            && localNewer.get(0).getSeq() == afterSeq + 1
                            && (localNewer.size() > PAGE_SIZE
                                || localNewer.get(localNewer.size() - 1).getSeq() >= knownHighSeq);
                    if (localContinuous) {
                        boolean moreNewer = localNewer.size() > PAGE_SIZE;
                        List<MessageItemModel> slice = moreNewer
                                ? new ArrayList<>(localNewer.subList(0, PAGE_SIZE))
                                : localNewer;
                        List<MessageItemModel> toAdd = deduplicateAgainstSession(session, slice);
                        if (!toAdd.isEmpty()) {
                            session.getMessages().addAll(toAdd);
                        }
                        session.setHasNewer(moreNewer);
                        if (!moreNewer) {
                            session.setDetachedHistory(false);
                        }
                        session.setLoadingNewer(false);
                        if (onDone != null) {
                            onDone.accept(toAdd.size());
                        }
                        return;
                    }

                    ensureConversationId(session);
                    if (session.getConversationId() == null) {
                        session.setLoadingNewer(false);
                        if (onDone != null) {
                            onDone.accept(0);
                        }
                        return;
                    }
                    ApiService.syncMessages(session.getConversationId(), afterSeq, PAGE_SIZE + 1)
                            .whenComplete((batch, err) -> Platform.runLater(() -> {
                                session.setLoadingNewer(false);
                                if (err != null || batch == null) {
                                    if (onDone != null) {
                                        onDone.accept(0);
                                    }
                                    return;
                                }
                                boolean moreNewer = batch.size() > PAGE_SIZE;
                                List<MessageInfo> trimmed = moreNewer
                                        ? new ArrayList<>(batch.subList(0, PAGE_SIZE))
                                        : batch;
                                List<MessageItemModel> converted = convertMessageInfos(session, trimmed);
                                List<MessageItemModel> toAdd = deduplicateAgainstSession(session, converted);
                                if (!toAdd.isEmpty()) {
                                    session.getMessages().addAll(toAdd);
                                    for (MessageItemModel m : toAdd) {
                                        session.advanceLocalSeq(m.getSeq());
                                        session.advanceLocalLastMsgTime(m.getTimestamp());
                                    }
                                    LocalDatabase.getInstance().upsertMessagesAsync(toAdd, session.getConversationId());
                                }
                                session.setHasNewer(moreNewer);
                                if (!moreNewer) {
                                    session.setDetachedHistory(false);
                                }
                                if (onDone != null) {
                                    onDone.accept(toAdd.size());
                                }
                            }));
                }));
    }

    /**
     * 一键退出历史浏览窗口，恢复至最新一屏消息
     */
    public void returnToLatestMessages(SessionModel session, Runnable onDone) {
        if (session == null || session.getId() == null) {
            if (onDone != null) {
                onDone.run();
            }
            return;
        }
        if (!session.isDetachedHistory()) {
            if (onDone != null) {
                onDone.run();
            }
            return;
        }
        session.setDetachedHistory(false);
        session.setHasNewer(false);
        session.setLoadingNewer(false);
        session.setLoadingMore(true);

        LocalDatabase.getInstance().loadRecentMessages(session.getId(), PAGE_SIZE).whenComplete((cached, dbErr) ->
                Platform.runLater(() -> {
                    if (cached != null && !cached.isEmpty() && !session.needsOfflineSync()) {
                        cached.sort(Comparator.comparingLong(MessageItemModel::getTimestamp));
                        session.getMessages().setAll(cached);
                        session.setPrevMsgId(cached.get(0).getId());
                        session.setOldestSeq(cached.get(0).getSeq());
                        session.setHasMore(!session.isHistoryExhausted() || cached.size() >= PAGE_SIZE);
                        session.setLoadingMore(false);
                        if (onDone != null) {
                            onDone.run();
                        }
                        return;
                    }
                    ApiService.fetchMessages(session.getId(), null, null, PAGE_SIZE).whenComplete((page, err) ->
                            Platform.runLater(() -> {
                                session.setLoadingMore(false);
                                if (err == null && page != null && page.getList() != null) {
                                    List<MessageItemModel> items = convertMessageInfos(session, page.getList());
                                    items.sort(Comparator.comparingLong(MessageItemModel::getTimestamp));
                                    session.getMessages().setAll(items);
                                    if (!items.isEmpty()) {
                                        session.setPrevMsgId(items.get(0).getId());
                                        session.setOldestSeq(items.get(0).getSeq());
                                        for (MessageItemModel m : items) {
                                            session.advanceLocalSeq(m.getSeq());
                                            session.advanceLocalLastMsgTime(m.getTimestamp());
                                        }
                                        LocalDatabase.getInstance().upsertMessagesAsync(items, session.getConversationId());
                                    }
                                    boolean more = page.getTotal() > 0
                                            ? page.getTotal() > page.getList().size()
                                            : page.getList().size() >= PAGE_SIZE;
                                    session.setHasMore(more);
                                    session.setHistoryExhausted(!more);
                                }
                                if (onDone != null) {
                                    onDone.run();
                                }
                            }));
                }));
    }

    public int findQuotedMessageIndex(List<MessageItemModel> list, MessageQuote quote) {
        if (list == null || list.isEmpty() || quote == null) {
            return -1;
        }
        if (quote.getId() != null) {
            for (int i = list.size() - 1; i >= 0; i--) {
                if (quote.getId().equals(list.get(i).getId())) {
                    return i;
                }
            }
        }
        if (quote.getSeq() != null && quote.getSeq() > 0) {
            for (int i = list.size() - 1; i >= 0; i--) {
                if (list.get(i).getSeq() == quote.getSeq()) {
                    return i;
                }
            }
        }
        return -1;
    }

    private List<MessageItemModel> deduplicateAgainstSession(SessionModel session, List<MessageItemModel> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return Collections.emptyList();
        }
        Set<Long> existingIds = new HashSet<>();
        Set<Long> existingSeqs = new HashSet<>();
        Map<Long, MessageItemModel> existingSelfByAckId = new HashMap<>();
        for (MessageItemModel m : session.getMessages()) {
            if (m.getId() != null) {
                existingIds.add(m.getId());
            }
            if (m.getSeq() > 0) {
                existingSeqs.add(m.getSeq());
            }
            if (m.isSelf() && m.getAckId() != null && m.getAckId() > 0) {
                existingSelfByAckId.put(m.getAckId(), m);
            }
        }
        List<MessageItemModel> filtered = new ArrayList<>(candidates.size());
        for (MessageItemModel m : candidates) {
            if (m == null) continue;
            if (m.getId() != null && existingIds.contains(m.getId())) continue;
            if (m.getSeq() > 0 && existingSeqs.contains(m.getSeq())) continue;
            // 若 ACK 丢失、本人发送的消息先经 HTTP 历史/增量同步回来：按 (sender/self, clientMsgId/ackId) 原地合并到本地记录
            if (m.isSelf() && m.getAckId() != null && m.getAckId() > 0) {
                MessageItemModel localPending = existingSelfByAckId.get(m.getAckId());
                if (localPending != null) {
                    if (m.getId() != null && m.getId() > 0) {
                        localPending.setId(m.getId());
                        existingIds.add(m.getId());
                    }
                    if (m.getSeq() > 0) {
                        localPending.setSeq(m.getSeq());
                        existingSeqs.add(m.getSeq());
                    }
                    localPending.setStatus(MessageStatus.DELIVERED);
                    PendingAckEntry inFlight = pendingAckMap.remove(m.getAckId());
                    if (inFlight != null) {
                        inFlight.cancelTimeout();
                    }
                    failedOutboxMap.remove(m.getAckId());
                    LocalDatabase.getInstance().upsertMessageAsync(localPending, session.getConversationId());
                    continue;
                }
            }
            filtered.add(m);
            if (m.getId() != null) existingIds.add(m.getId());
            if (m.getSeq() > 0) existingSeqs.add(m.getSeq());
            if (m.isSelf() && m.getAckId() != null && m.getAckId() > 0) {
                existingSelfByAckId.put(m.getAckId(), m);
            }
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
                mutateSessions(() -> sessions.add(0, model));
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
            mutateSessions(() -> sessions.remove(session));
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

    /**
     * 手动重发发送失败的消息：严格复用原 ackId，确保即便服务端此前已落库（仅 ACK 丢失）也能命中 DB 幂等不产生重复消息
     */
    public void resendFailedMessage(MessageItemModel item) {
        if (item == null || item.getStatus() != MessageStatus.FAILED) {
            return;
        }
        Long ackId = item.getAckId();
        if (ackId == null || ackId <= 0) {
            ackId = item.getId() != null && item.getId() > 0 ? item.getId() : IdGen.genId();
            item.setAckId(ackId);
        }
        ChatMessagePacket packet = failedOutboxMap.remove(ackId);
        if (packet == null) {
            SessionModel session = item.getSessionId() != null ? sessionById.get(item.getSessionId()) : null;
            Long receiverId = item.getReceiverId() != null
                    ? item.getReceiverId()
                    : (session != null ? session.getReceiverUserId() : null);
            if (receiverId == null || item.getType() == null) {
                return;
            }
            boolean isGroup = item.getDeliveryMethod() == DeliveryMethod.GROUP
                    || (session != null && session.getDeliveryMethod() == DeliveryMethod.GROUP);
            packet = new ChatMessagePacket(
                    item.getType(),
                    item.getContent(),
                    item.getMetadata(),
                    currentUserId(),
                    receiverId,
                    ackId,
                    isGroup
            );
        }
        final Long finalAckId = ackId;
        final ChatMessagePacket finalPacket = packet;
        Platform.runLater(() -> item.setStatus(MessageStatus.SENT));
        sendPacketWithAck(finalPacket, item, finalAckId);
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
            case SYSTEM_NOTIFY -> handleSystemNotify((SystemNotifyPacket) packet);
            default -> {
            }
        }
    }

    private void handleSystemNotify(SystemNotifyPacket packet) {
        if (packet == null || packet.getNotifyType() == null || packet.getContent() == null) {
            return;
        }
        if (packet.getNotifyType() == SystemNotifyType.SESSION_READ) {
            SessionReadInfo info = JsonUtil.parseObject(packet.getContent(), SessionReadInfo.class);
            if (info == null) {
                return;
            }
            Platform.runLater(() -> {
                SessionModel target = info.getSessionId() != null ? sessionById.get(info.getSessionId()) : null;
                if (target == null && info.getConversationId() != null) {
                    for (SessionModel s : sessions) {
                        if (info.getConversationId().equals(s.getConversationId())) {
                            target = s;
                            break;
                        }
                    }
                }
                if (target == null) {
                    return;
                }
                long incomingReadSeq = info.getReadSeq() != null ? info.getReadSeq() : 0L;
                if (incomingReadSeq > target.getReadSeq()) {
                    target.advanceReadSeq(incomingReadSeq);
                }
                long highSeq = Math.max(target.getLocalSeq(), target.getServerMaxSeq());
                int unread = highSeq > target.getReadSeq()
                        ? (int) Math.min(Integer.MAX_VALUE, highSeq - target.getReadSeq())
                        : 0;
                target.setUnreadCount(unread);
                recalcTotalUnread();
                LocalDatabase.getInstance().upsertSessionAsync(target);
            });
        } else if (packet.getNotifyType() == SystemNotifyType.SESSION_DELETE) {
            Map<?, ?> map = JsonUtil.parseObject(packet.getContent(), Map.class);
            if (map == null || map.get("sessionId") == null) {
                return;
            }
            long sid;
            try {
                sid = Long.parseLong(String.valueOf(map.get("sessionId")));
            } catch (NumberFormatException ignored) {
                return;
            }
            LocalDatabase.getInstance().deleteSessionAsync(sid);
            Platform.runLater(() -> {
                SessionModel removed = sessionById.remove(sid);
                if (removed != null) {
                    mutateSessions(() -> sessions.remove(removed));
                    if (removed.getReceiverUserId() != null) {
                        sessionByReceiver.remove(removed.getReceiverUserId());
                    }
                    if (selectedSession.get() == removed) {
                        selectedSession.set(null);
                    }
                    recalcTotalUnread();
                }
            });
        }
    }

    private void handleAck(MessageStateResponse ack) {
        Long ackId = ack.getAckId();
        if (ackId == null) {
            return;
        }
        PendingAckEntry entry = pendingAckMap.remove(ackId);
        if (entry != null) {
            entry.cancelTimeout();
        }
        failedOutboxMap.remove(ackId);
        if (entry == null) {
            return;
        }
        MessageItemModel item = entry.item;
        Platform.runLater(() -> {
            SessionModel s = sessionById.get(item.getSessionId());
            if (ack.getState() == MessageState.DELIVERED) {
                if (ack.getMsgId() != null && ack.getMsgId() > 0) {
                    item.setId(ack.getMsgId());
                }
                long ackSeq = ack.getSeq() != null ? ack.getSeq() : 0L;
                if (ackSeq > 0) {
                    item.setSeq(ackSeq);
                }
                item.setStatus(MessageStatus.DELIVERED);
                LocalDatabase.getInstance().upsertMessageAsync(item, s != null ? s.getConversationId() : null);

                if (s != null && ackSeq > 0) {
                    // 三游标独立推进：
                    // - 始终更新 maxKnownSeq (serverMaxSeq)
                    // - 仅连续（如 localSeq=100 收到 101）时推进 syncedSeq (localSeq) 与 readSeq
                    // - 若出现跳号（如 localSeq=100 先收到 102 ACK），保持 localSeq=100 不动并立刻补拉缺失区间 (100, 102]
                    boolean contiguous = s.advanceLocalSeqContinuous(ackSeq);
                    if (contiguous) {
                        s.reconcileContiguousLocalSeq();
                        s.advanceReadSeq(s.getLocalSeq());
                    } else {
                        log.info("Seq gap detected on ACK: session={}, syncedSeq={}, ackSeq={}, requesting gap sync",
                                s.getId(), s.getLocalSeq(), ackSeq);
                        requestGapSync(s);
                    }
                    LocalDatabase.getInstance().upsertSessionAsync(s);
                }
            } else {
                // 服务端显式返回 FAILED（非网络超时）：不再自动重试，保留原包供用户点击红感叹号手动重发
                recordFailedOutbox(ackId, entry.packet);
                item.setStatus(MessageStatus.FAILED);
            }
        });
    }

    /**
     * 统一分页补洞入口（与实时推送路径完全解耦）：
     * 按会话 syncingDelta 互斥 + gapSyncPending 合并，避免多条跳号实时推送并发触发重复 HTTP 拉取。
     */
    private void requestGapSync(SessionModel session) {
        if (session == null || session.getId() == null) {
            return;
        }
        synchronized (session) {
            if (session.isSyncingDelta()) {
                session.setGapSyncPending(true);
                return;
            }
        }
        Thread.ofVirtual().name("oxygen-gap-sync-" + session.getId())
                .start(() -> syncSessionOfflineBlocking(session));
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
            long msgId = packet.getMsgId() > 0 ? packet.getMsgId() : IdGen.genId();

            // 仅按真实 msgId / 已存在精确 seq 去重（绝不以 incomingSeq <= localSeq 一刀切丢弃迟到的空洞消息）
            if (hasMessageInSession(session, msgId, incomingSeq)) {
                return;
            }

            MessageItemModel item = new MessageItemModel();
            item.setId(msgId);
            if (isSelf && packet.getAckId() > 0) {
                item.setAckId(packet.getAckId());
            }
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

            // 实时路径只做轻量入库/上屏与水位检测；若存在空洞，由 appendAndPromote 统一投递给串行分页补拉器，绝不混杂 HTTP 拉取
            appendAndPromote(session, item);
        });
    }

    private boolean hasMessageInSession(SessionModel session, long msgId, long seq) {
        if (session == null) {
            return false;
        }
        for (MessageItemModel m : session.getMessages()) {
            if (m == null) {
                continue;
            }
            if (msgId > 0 && m.getId() != null && m.getId() == msgId) {
                return true;
            }
            if (seq > 0 && m.getSeq() == seq) {
                return true;
            }
        }
        return false;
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
                mutateSessions(() -> sessions.add(0, model));
                fxDone.complete(model);
            });
            return fxDone.join();
        });
    }

    private void syncAllOnReconnect() {
        // 重连并鉴权通过后，立即按发送顺序补发断链期间挂起的待确认消息（复用原 ackId）
        flushPendingAcksOnReconnect();
        ApiService.fetchUserSessions(null, null, SESSION_PAGE_SIZE).thenAccept(serverList -> {
            if (serverList == null) {
                return;
            }
            Platform.runLater(() -> reconcileServerSessionsAndSync(null, serverList, false));
        }).exceptionally(e -> {
            log.error("Reconnect sync failed", e);
            return null;
        });
    }

    private void flushPendingAcksOnReconnect() {
        if (pendingAckMap.isEmpty()) {
            return;
        }
        List<PendingAckEntry> pendingList = new ArrayList<>(pendingAckMap.values());
        pendingList.sort(Comparator.comparingLong(e -> e.createdAt));
        log.info("Flushing {} pending ACK message(s) after reconnect", pendingList.size());
        for (PendingAckEntry entry : pendingList) {
            if (pendingAckMap.get(entry.ackId) == entry) {
                dispatchPendingAttempt(entry, entry.attempt, true);
            }
        }
    }

    private void appendAndPromote(SessionModel session, MessageItemModel item) {
        Platform.runLater(() -> {
            if (session.isDetachedHistory() && item.isSelf()) {
                // 在历史浏览窗口发送新消息时，自动退出历史态并回到最新一屏展示刚发的消息
                returnToLatestMessages(session, () -> {
                    List<MessageItemModel> dedup = deduplicateAgainstSession(session, List.of(item));
                    if (!dedup.isEmpty()) {
                        session.getMessages().addAll(dedup);
                        session.getMessages().sort(MESSAGE_ORDER);
                    }
                    BiConsumer<SessionModel, MessageItemModel> listener = this.onMessageAppended;
                    if (listener != null) {
                        listener.accept(session, item);
                    }
                });
            } else if (!session.isDetachedHistory() && (session.isMessageInit() || selectedSession.get() == session)) {
                List<MessageItemModel> dedup = deduplicateAgainstSession(session, List.of(item));
                if (!dedup.isEmpty()) {
                    boolean outOfOrder = !session.getMessages().isEmpty()
                            && item.getSeq() > 0
                            && session.getMessages().get(session.getMessages().size() - 1).getSeq() > item.getSeq();
                    session.getMessages().addAll(dedup);
                    if (outOfOrder) {
                        session.getMessages().sort(MESSAGE_ORDER);
                    }
                }
            }
            boolean contiguous = session.advanceLocalSeqContinuous(item.getSeq());
            if (contiguous) {
                session.reconcileContiguousLocalSeq();
            } else {
                // 实时消息出现跳号（如 synced=100 收到 102 或 260）：保持 syncedSeq 不变并投递给单一串行分页同步器
                requestGapSync(session);
            }
            session.advanceLocalLastMsgTime(item.getTimestamp());
            session.setLocalMsgCount(Math.max(session.getLocalMsgCount() + 1, session.getMessages().size()));
            localHighWaterTs = Math.max(localHighWaterTs, item.getTimestamp());
            if (item.getTimestamp() >= session.getLastMsgTime()) {
                session.setLastMsgType(item.getType());
                session.setLastMsgContent(item.getContent());
                session.setLastUserName(item.getName());
                session.setLastMsgTime(item.getTimestamp());
                session.refreshPreview();
            }

            if (item.isSelf()) {
                if (!session.hasSeqGap()) {
                    session.advanceReadSeq(session.getLocalSeq());
                }
            } else if (selectedSession.get() == session) {
                session.setUnreadCount(0);
                scheduleReadReport(session);
            } else {
                long highSeq = Math.max(session.getLocalSeq(), session.getServerMaxSeq());
                if (highSeq > 0) {
                    int exactUnread = highSeq > session.getReadSeq()
                            ? (int) Math.min(Integer.MAX_VALUE, highSeq - session.getReadSeq())
                            : 0;
                    session.setUnreadCount(exactUnread);
                } else {
                    session.setUnreadCount(session.getUnreadCount() + 1);
                }
                recalcTotalUnread();
            }

            // 将活跃会话置顶（置顶重排期间加保护，避免 ListView SelectionModel 误触发选中其他会话）
            int idx = sessions.indexOf(session);
            if (idx > 0) {
                mutateSessions(() -> {
                    sessions.remove(idx);
                    sessions.add(0, session);
                });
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
        failedOutboxMap.remove(ackId);
        PendingAckEntry entry = new PendingAckEntry(ackId, packet, item);
        PendingAckEntry prev = pendingAckMap.put(ackId, entry);
        if (prev != null) {
            prev.cancelTimeout();
        }
        dispatchPendingAttempt(entry, 0, false);
    }

    private void dispatchPendingAttempt(PendingAckEntry entry, int attemptIndex, boolean triggeredByReconnect) {
        synchronized (entry) {
            if (pendingAckMap.get(entry.ackId) != entry) {
                return;
            }
            entry.cancelTimeoutLocked();
            entry.attempt = attemptIndex;
            int gen = ++entry.generation;
            long delayMs = ACK_RETRY_DELAYS_MS[Math.min(attemptIndex, ACK_RETRY_DELAYS_MS.length - 1)];

            boolean written = writePacket(entry.packet);
            if (!written) {
                // 通道暂不可用（如闪断重连中）：不立刻标失败，唤醒立即重连并保留在待确认队列等待重连补发或下轮重试
                triggerClientReconnectNow();
                log.debug("Channel inactive on send attempt #{} for ackId={}, waiting for reconnect/retry ({}ms)",
                        attemptIndex + 1, entry.ackId, delayMs);
            } else if (attemptIndex > 0 || triggeredByReconnect) {
                log.info("Retransmitted message ackId={} (attempt #{}, reconnectFlush={})",
                        entry.ackId, attemptIndex + 1, triggeredByReconnect);
            }

            entry.timeoutTask = ackScheduler.schedule(
                    () -> onAckAttemptTimeout(entry.ackId, gen),
                    delayMs,
                    TimeUnit.MILLISECONDS
            );
        }
    }

    private void onAckAttemptTimeout(Long ackId, int expectedGeneration) {
        PendingAckEntry entry = pendingAckMap.get(ackId);
        if (entry == null) {
            return;
        }
        int nextAttempt = -1;
        boolean exhausted = false;
        synchronized (entry) {
            if (pendingAckMap.get(ackId) != entry || entry.generation != expectedGeneration) {
                return;
            }
            if (entry.attempt + 1 < ACK_RETRY_DELAYS_MS.length) {
                nextAttempt = entry.attempt + 1;
            } else {
                exhausted = true;
                pendingAckMap.remove(ackId, entry);
                entry.cancelTimeoutLocked();
            }
        }
        if (nextAttempt >= 0) {
            dispatchPendingAttempt(entry, nextAttempt, false);
        } else if (exhausted) {
            log.warn("Message ACK timed out after {} attempts: ackId={}", ACK_RETRY_DELAYS_MS.length, ackId);
            recordFailedOutbox(ackId, entry.packet);
            Platform.runLater(() -> entry.item.setStatus(MessageStatus.FAILED));
        }
    }

    private void recordFailedOutbox(Long ackId, ChatMessagePacket packet) {
        if (ackId == null || packet == null) {
            return;
        }
        if (failedOutboxMap.size() >= MAX_FAILED_OUTBOX_SIZE) {
            var it = failedOutboxMap.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        failedOutboxMap.put(ackId, packet);
    }

    private void triggerClientReconnectNow() {
        ClientContext ctx = ClientContextHolder.clientContext();
        if (ctx != null && ctx.client() != null) {
            ctx.client().reconnectNow();
        }
    }

    private static final class PendingAckEntry {
        final Long ackId;
        final ChatMessagePacket packet;
        final MessageItemModel item;
        final long createdAt = System.currentTimeMillis();
        int attempt = 0;
        int generation = 0;
        ScheduledFuture<?> timeoutTask;

        PendingAckEntry(Long ackId, ChatMessagePacket packet, MessageItemModel item) {
            this.ackId = ackId;
            this.packet = packet;
            this.item = item;
        }

        synchronized void cancelTimeout() {
            cancelTimeoutLocked();
        }

        void cancelTimeoutLocked() {
            if (timeoutTask != null && !timeoutTask.isDone()) {
                timeoutTask.cancel(false);
            }
            timeoutTask = null;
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
            if (info.getClientMsgId() != null && info.getClientMsgId() > 0) {
                item.setAckId(info.getClientMsgId());
            }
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
        if (info.getMaxSeq() != null) {
            existing.advanceServerMaxSeq(info.getMaxSeq());
        }
        long srvReadSeq = info.getReadSeq() != null ? info.getReadSeq() : 0L;
        if (srvReadSeq > existing.getReadSeq()) {
            existing.advanceReadSeq(srvReadSeq);
        }
        if (selectedSession.get() == existing) {
            existing.setUnreadCount(0);
            if (existing.getServerMaxSeq() > existing.getReadSeq()) {
                scheduleReadReport(existing);
            }
        } else {
            long highSeq = Math.max(existing.getLocalSeq(), existing.getServerMaxSeq());
            int calcUnread = highSeq > existing.getReadSeq()
                    ? (int) Math.min(Integer.MAX_VALUE, highSeq - existing.getReadSeq())
                    : 0;
            existing.setUnreadCount(calcUnread);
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
        if (info.getMaxSeq() != null) {
            m.advanceServerMaxSeq(info.getMaxSeq());
        }
        if (info.getReadSeq() != null) {
            m.advanceReadSeq(info.getReadSeq());
        }
        int srvUnread = info.getUnreadMessageCount() != null
                ? info.getUnreadMessageCount()
                : (int) Math.max(0L, m.getServerMaxSeq() - m.getReadSeq());
        m.setUnreadCount(srvUnread);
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
        for (PendingAckEntry entry : pendingAckMap.values()) {
            entry.cancelTimeout();
        }
        pendingAckMap.clear();
        failedOutboxMap.clear();
        for (ScheduledFuture<?> f : pendingReadReportMap.values()) {
            f.cancel(false);
        }
        pendingReadReportMap.clear();
        lastReportedReadSeqMap.clear();
        sessionById.clear();
        sessionByReceiver.clear();
        friendById.clear();
        groupById.clear();
        localHighWaterTs = 0L;
        sessionsHasMore = true;
        sessionsLoadingMore = false;
        sessionCursorTime = null;
        sessionCursorId = null;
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
