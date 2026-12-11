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

    private volatile ClientCmdHandlerHandler cmdHandler;
    private volatile BiConsumer<SessionModel, SignalingPacket> signalingHandler;
    private volatile BiConsumer<SessionModel, MessageItemModel> onMessageAppended;

    private ChatStore() {
    }

    public void setSignalingHandler(BiConsumer<SessionModel, SignalingPacket> handler) {
        this.signalingHandler = handler;
    }

    public void setOnMessageAppended(BiConsumer<SessionModel, MessageItemModel> listener) {
        this.onMessageAppended = listener;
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
        loadInitialData();
    }

    public void loadInitialData() {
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

        CompletableFuture.allOf(friendsFuture, groupsFuture, sessionsFuture).thenRun(() -> {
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

                List<SessionModel> models = new ArrayList<>();
                sessionById.clear();
                sessionByReceiver.clear();
                for (UserSessionInfo info : sessionList) {
                    SessionModel model = toSessionModel(info);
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
            });
        });
    }

    public void selectSession(SessionModel session) {
        Platform.runLater(() -> {
            selectedSession.set(session);
            if (session != null) {
                session.setUnreadCount(0);
                recalcTotalUnread();
                if (!session.isMessageInit()) {
                    loadInitialMessages(session);
                }
            }
        });
    }

    public void loadInitialMessages(SessionModel session) {
        if (session == null || session.getId() == null || session.isLoadingMore()) {
            return;
        }
        session.setLoadingMore(true);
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
                    }
                }
                boolean more = page.getTotal() > 0
                        ? page.getTotal() > rawList.size()
                        : rawList.size() >= PAGE_SIZE;
                session.setHasMore(more);
                session.setMessageInit(true);
            });
        });
    }

    /**
     * 上滑触顶加载更早历史消息，通过 onDone 回调告知新插入条数以便精确恢复滚动锚点
     */
    public void loadMoreMessages(SessionModel session, Consumer<Integer> onDone) {
        if (session == null || !session.isHasMore() || session.isLoadingMore() || session.getPrevMsgId() == null) {
            if (onDone != null) {
                onDone.accept(0);
            }
            return;
        }
        session.setLoadingMore(true);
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
                    if (onDone != null) {
                        onDone.accept(0);
                    }
                    return;
                }
                Set<Long> existingIds = new HashSet<>();
                for (MessageItemModel m : session.getMessages()) {
                    if (m.getId() != null) {
                        existingIds.add(m.getId());
                    }
                }
                List<MessageItemModel> older = convertMessageInfos(session, rawList);
                older.removeIf(m -> m.getId() != null && existingIds.contains(m.getId()));
                older.sort(Comparator.comparingLong(MessageItemModel::getTimestamp));
                if (!older.isEmpty()) {
                    session.getMessages().addAll(0, older);
                    session.setPrevMsgId(older.get(0).getId());
                    for (MessageItemModel m : older) {
                        session.advanceLocalSeq(m.getSeq());
                    }
                }
                boolean more = page.getTotal() > 0
                        ? page.getTotal() > rawList.size()
                        : rawList.size() >= PAGE_SIZE;
                session.setHasMore(more);
                if (onDone != null) {
                    onDone.accept(older.size());
                }
            });
        });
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

    public void deleteMessage(SessionModel session, MessageItemModel message) {
        if (session == null || message == null) {
            return;
        }
        if (message.getId() != null) {
            ApiService.deleteMessage(message.getId());
        }
        Platform.runLater(() -> session.getMessages().remove(message));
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
            if (ack.getSeq() != null && ack.getSeq() > 0) {
                item.setSeq(ack.getSeq());
                SessionModel s = sessionById.get(item.getSessionId());
                if (s != null) {
                    s.advanceLocalSeq(ack.getSeq());
                }
            }
            if (ack.getState() == MessageState.DELIVERED) {
                item.setStatus(MessageStatus.DELIVERED);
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
            for (UserSessionInfo srv : serverList) {
                SessionModel local = srv.getId() != null ? sessionById.get(srv.getId()) : null;
                if (local == null && srv.getReceiverUserId() != null) {
                    local = sessionByReceiver.get(srv.getReceiverUserId());
                }
                if (local == null) {
                    continue;
                }
                long srvMaxSeq = srv.getMaxSeq() != null ? srv.getMaxSeq() : 0L;
                String convId = srv.getConversationId() != null ? srv.getConversationId() : local.getConversationId();
                if (local.isMessageInit() && convId != null && srvMaxSeq > local.getLocalSeq()) {
                    SessionModel target = local;
                    ApiService.syncMessages(convId, target.getLocalSeq(), 100).thenAccept(missed -> {
                        if (missed != null && !missed.isEmpty()) {
                            List<MessageItemModel> models = convertMessageInfos(target, missed);
                            Platform.runLater(() -> mergeSynced(target, models));
                        }
                    });
                }
            }
        }).exceptionally(e -> {
            log.error("Reconnect sync failed", e);
            return null;
        });
    }

    private void mergeSynced(SessionModel session, List<MessageItemModel> incoming) {
        Set<Long> existingIds = new HashSet<>();
        for (MessageItemModel m : session.getMessages()) {
            if (m.getId() != null) {
                existingIds.add(m.getId());
            }
        }
        List<MessageItemModel> toAdd = new ArrayList<>();
        for (MessageItemModel m : incoming) {
            if (m.getId() == null || !existingIds.contains(m.getId())) {
                toAdd.add(m);
            }
            session.advanceLocalSeq(m.getSeq());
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

            BiConsumer<SessionModel, MessageItemModel> listener = this.onMessageAppended;
            if (listener != null) {
                listener.accept(session, item);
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
        m.setLastMsgTime(info.getLastMsgTime() != null ? info.getLastMsgTime() : 0L);
        m.setUnreadCount(info.getUnreadMessageCount() != null ? info.getUnreadMessageCount() : 0);
        if (info.getMaxSeq() != null) {
            m.advanceLocalSeq(info.getMaxSeq());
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
        for (ScheduledFuture<?> f : ackTimeoutMap.values()) {
            f.cancel(false);
        }
        ackTimeoutMap.clear();
        pendingAckMap.clear();
        sessionById.clear();
        sessionByReceiver.clear();
        friendById.clear();
        groupById.clear();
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
