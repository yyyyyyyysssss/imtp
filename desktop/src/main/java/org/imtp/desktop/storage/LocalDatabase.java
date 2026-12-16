package org.imtp.desktop.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.imtp.common.enums.DeliveryMethod;
import org.imtp.common.enums.MessageType;
import org.imtp.common.packet.MessageMetadata;
import org.imtp.desktop.enums.MessageStatus;
import org.imtp.desktop.store.MessageItemModel;
import org.imtp.desktop.store.SessionModel;

import java.nio.file.*;
import java.sql.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

/**
 * 嵌入式 SQLite 本地持久化引擎（按 userId 分库：u_<userId>.db）：
 * - 单写者后台线程严格隔离所有磁盘 I/O，绝不阻塞 JavaFX UI 线程
 * - 启用 WAL 模式 + 复合索引 + FTS5 全文检索表，支持离线秒开会话、增量同步游标保存与本地检索
 * - 支持在设置页安全迁移数据目录（自动 WAL checkpoint 刷盘 → 关闭连接 → 搬迁库文件 → 无缝重连）
 */
@Slf4j
public final class LocalDatabase {

    private static final LocalDatabase INSTANCE = new LocalDatabase();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ExecutorService dbExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "oxygen-sqlite-io");
        t.setDaemon(true);
        return t;
    });

    private Connection connection;
    private Long activeUserId;
    private Path activeDbPath;
    private boolean ftsEnabled = false;

    private LocalDatabase() {
    }

    public static LocalDatabase getInstance() {
        return INSTANCE;
    }

    public CompletableFuture<Void> openForUser(long userId) {
        return CompletableFuture.runAsync(() -> openInternal(userId), dbExecutor);
    }

    public CompletableFuture<Void> close() {
        return CompletableFuture.runAsync(this::closeInternal, dbExecutor);
    }

    public Path getActiveDbPath() {
        return activeDbPath;
    }

    public long getActiveDatabaseSizeBytes() {
        Path p = activeDbPath;
        if (p == null) {
            return 0L;
        }
        long total = 0L;
        try {
            if (Files.exists(p)) total += Files.size(p);
            Path wal = p.resolveSibling(p.getFileName() + "-wal");
            if (Files.exists(wal)) total += Files.size(wal);
        } catch (Exception ignored) {
        }
        return total;
    }

    private void openInternal(long userId) {
        if (connection != null && Long.valueOf(userId).equals(activeUserId)) {
            return;
        }
        closeInternal();
        try {
            Path dbPath = AppPaths.getUserDatabaseFile(userId);
            if (dbPath.getParent() != null) {
                Files.createDirectories(dbPath.getParent());
            }
            String jdbcUrl = "jdbc:sqlite:" + dbPath.toAbsolutePath();
            connection = DriverManager.getConnection(jdbcUrl);
            activeUserId = userId;
            activeDbPath = dbPath;

            try (Statement st = connection.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL;");
                st.execute("PRAGMA synchronous=NORMAL;");
                st.execute("PRAGMA foreign_keys=ON;");
                st.execute("PRAGMA busy_timeout=5000;");
            }
            initSchema(connection);
            log.info("Opened local SQLite database for user {} at {}", userId, dbPath);
        } catch (Exception e) {
            log.error("Failed to open SQLite database for user {}", userId, e);
            closeInternal();
        }
    }

    private void closeInternal() {
        if (connection != null) {
            try {
                try (Statement st = connection.createStatement()) {
                    st.execute("PRAGMA wal_checkpoint(TRUNCATE);");
                } catch (Exception ignored) {
                }
                connection.close();
            } catch (Exception e) {
                log.debug("Close SQLite connection error: {}", e.getMessage());
            } finally {
                connection = null;
                activeUserId = null;
                activeDbPath = null;
                ftsEnabled = false;
            }
        }
    }

    private void initSchema(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS sessions (
                        id INTEGER PRIMARY KEY,
                        user_id INTEGER,
                        receiver_user_id INTEGER,
                        conversation_id TEXT,
                        delivery_method TEXT,
                        name TEXT,
                        avatar TEXT,
                        last_msg_type TEXT,
                        last_msg_content TEXT,
                        last_user_name TEXT,
                        last_msg_time INTEGER DEFAULT 0,
                        unread_count INTEGER DEFAULT 0,
                        local_seq INTEGER DEFAULT 0,
                        read_seq INTEGER DEFAULT 0,
                        history_exhausted INTEGER DEFAULT 0,
                        updated_at INTEGER DEFAULT 0
                    )
                    """);

            // 兼容已有本地库的平滑字段迁移
            try {
                st.execute("ALTER TABLE sessions ADD COLUMN history_exhausted INTEGER DEFAULT 0;");
            } catch (SQLException ignored) {
                // 列已存在时忽略
            }
            try {
                st.execute("ALTER TABLE sessions ADD COLUMN read_seq INTEGER DEFAULT 0;");
            } catch (SQLException ignored) {
                // 列已存在时忽略
            }

            st.execute("""
                    CREATE TABLE IF NOT EXISTS messages (
                        id INTEGER PRIMARY KEY,
                        session_id INTEGER NOT NULL,
                        conversation_id TEXT,
                        seq INTEGER DEFAULT 0,
                        sender_id INTEGER,
                        receiver_id INTEGER,
                        sender_name TEXT,
                        sender_avatar TEXT,
                        is_self INTEGER DEFAULT 0,
                        msg_type TEXT,
                        delivery_method TEXT,
                        content TEXT,
                        metadata_json TEXT,
                        timestamp INTEGER DEFAULT 0,
                        status TEXT
                    )
                    """);

            st.execute("CREATE INDEX IF NOT EXISTS idx_messages_session_ts ON messages(session_id, timestamp DESC);");
            st.execute("CREATE INDEX IF NOT EXISTS idx_messages_session_seq ON messages(session_id, seq DESC, id DESC);");
            st.execute("CREATE INDEX IF NOT EXISTS idx_messages_conv_seq ON messages(conversation_id, seq);");

            st.execute("""
                    CREATE TABLE IF NOT EXISTS session_drafts (
                        session_id INTEGER PRIMARY KEY,
                        draft_text TEXT,
                        updated_at INTEGER DEFAULT 0
                    )
                    """);

            try {
                st.execute("""
                        CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts USING fts5(
                            msg_id UNINDEXED,
                            session_id UNINDEXED,
                            content
                        )
                        """);
                ftsEnabled = true;
            } catch (SQLException e) {
                ftsEnabled = false;
                log.debug("SQLite FTS5 unavailable, using LIKE fallback: {}", e.getMessage());
            }
        }
    }

    // ==================== 会话读写 ====================

    public CompletableFuture<List<SessionModel>> loadSessions() {
        return CompletableFuture.supplyAsync(() -> {
            if (connection == null) {
                return Collections.emptyList();
            }
            List<SessionModel> list = new ArrayList<>();
            // 直接关联本地 messages 表精确校准每个会话的真实消息数、最大 seq 与最新时间戳（自动修复任何旧库水位漂移）
            String sql = """
                    SELECT s.*,
                           COALESCE(m.msg_count, 0) AS local_msg_count,
                           COALESCE(m.msg_max_seq, 0) AS msg_max_seq,
                           COALESCE(m.msg_max_ts, 0) AS msg_max_ts
                    FROM sessions s
                    LEFT JOIN (
                        SELECT session_id, COUNT(1) AS msg_count, MAX(seq) AS msg_max_seq, MAX(timestamp) AS msg_max_ts
                        FROM messages
                        GROUP BY session_id
                    ) m ON m.session_id = s.id
                    ORDER BY s.last_msg_time DESC
                    """;
            try (PreparedStatement ps = connection.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    SessionModel m = new SessionModel();
                    m.setId(rs.getLong("id"));
                    long uid = rs.getLong("user_id");
                    if (!rs.wasNull()) m.setUserId(uid);
                    long rid = rs.getLong("receiver_user_id");
                    if (!rs.wasNull()) m.setReceiverUserId(rid);
                    m.setConversationId(rs.getString("conversation_id"));
                    String dm = rs.getString("delivery_method");
                    if (dm != null && !dm.isBlank()) {
                        try {
                            m.setDeliveryMethod(DeliveryMethod.valueOf(dm));
                        } catch (Exception ignored) {
                            m.setDeliveryMethod(DeliveryMethod.SINGLE);
                        }
                    } else {
                        m.setDeliveryMethod(DeliveryMethod.SINGLE);
                    }
                    m.setName(rs.getString("name"));
                    m.setAvatar(rs.getString("avatar"));
                    String mt = rs.getString("last_msg_type");
                    if (mt != null && !mt.isBlank()) {
                        try {
                            m.setLastMsgType(MessageType.valueOf(mt));
                        } catch (Exception ignored) {
                        }
                    }
                    m.setLastMsgContent(rs.getString("last_msg_content"));
                    m.setLastUserName(rs.getString("last_user_name"));
                    m.setLastMsgTime(rs.getLong("last_msg_time"));
                    m.setUnreadCount(rs.getInt("unread_count"));
                    m.setReadSeq(rs.getLong("read_seq"));
                    long storedSyncedSeq = rs.getLong("local_seq");
                    int msgCount = rs.getInt("local_msg_count");
                    long msgMaxSeq = rs.getLong("msg_max_seq");
                    long msgMaxTs = rs.getLong("msg_max_ts");
                    m.setLocalMsgCount(msgCount);
                    // 三游标独立校准：
                    // - localSeq (syncedSeq) 仅当持久化连续水位 > 0 时取 min(stored, msg_max_seq)，绝不越过未补齐空洞；
                    //   若 stored == 0（首次历史同步尚未完成，例如仅落盘了一条实时消息 501），保持 localSeq = 0 触发首屏同步
                    // - serverMaxSeq (maxKnownSeq) 至少等于本地消息最大 seq，确保重启后 501 > 0 或 102 > 100 自动触发补洞
                    if (msgCount > 0) {
                        long effectiveSynced = storedSyncedSeq > 0
                                ? Math.min(storedSyncedSeq, Math.max(0L, msgMaxSeq))
                                : 0L;
                        m.setLocalSeq(Math.max(0L, effectiveSynced));
                        m.advanceServerMaxSeq(Math.max(0L, msgMaxSeq));
                        m.setLocalLastMsgTime(Math.max(0L, msgMaxTs));
                    } else {
                        m.setLocalSeq(0L);
                        m.setLocalLastMsgTime(0L);
                    }
                    m.setHistoryExhausted(rs.getInt("history_exhausted") == 1);
                    m.setHasMore(!m.isHistoryExhausted());
                    m.refreshPreview();
                    list.add(m);
                }
            } catch (Exception e) {
                log.warn("Load local sessions failed: {}", e.getMessage());
            }
            return list;
        }, dbExecutor);
    }

    public void upsertSessionsAsync(List<SessionModel> models) {
        if (models == null || models.isEmpty()) {
            return;
        }
        // 在调用线程抓取不可变快照，避免跨线程读取 JavaFX Property
        List<SessionSnapshot> snaps = new ArrayList<>(models.size());
        for (SessionModel m : models) {
            if (m != null && m.getId() != null) {
                snaps.add(SessionSnapshot.from(m));
            }
        }
        if (snaps.isEmpty()) {
            return;
        }
        dbExecutor.submit(() -> {
            if (connection == null) return;
            String sql = """
                    INSERT INTO sessions (
                        id, user_id, receiver_user_id, conversation_id, delivery_method,
                        name, avatar, last_msg_type, last_msg_content, last_user_name,
                        last_msg_time, unread_count, local_seq, read_seq, history_exhausted, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(id) DO UPDATE SET
                        user_id=excluded.user_id,
                        receiver_user_id=excluded.receiver_user_id,
                        conversation_id=COALESCE(excluded.conversation_id, sessions.conversation_id),
                        delivery_method=excluded.delivery_method,
                        name=excluded.name,
                        avatar=excluded.avatar,
                        last_msg_type=excluded.last_msg_type,
                        last_msg_content=excluded.last_msg_content,
                        last_user_name=excluded.last_user_name,
                        last_msg_time=excluded.last_msg_time,
                        unread_count=excluded.unread_count,
                        local_seq=MAX(sessions.local_seq, excluded.local_seq),
                        read_seq=MAX(sessions.read_seq, excluded.read_seq),
                        history_exhausted=MAX(sessions.history_exhausted, excluded.history_exhausted),
                        updated_at=excluded.updated_at
                    """;
            try {
                connection.setAutoCommit(false);
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    long now = System.currentTimeMillis();
                    for (SessionSnapshot s : snaps) {
                        bindSession(ps, s, now);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                connection.commit();
            } catch (Exception e) {
                rollbackQuietly();
                log.warn("Upsert sessions failed: {}", e.getMessage());
            } finally {
                restoreAutoCommit();
            }
        });
    }

    public void upsertSessionAsync(SessionModel model) {
        if (model == null || model.getId() == null) {
            return;
        }
        upsertSessionsAsync(List.of(model));
    }

    public void deleteSessionAsync(long sessionId) {
        dbExecutor.submit(() -> {
            if (connection == null) return;
            try {
                connection.setAutoCommit(false);
                try (PreparedStatement p1 = connection.prepareStatement("DELETE FROM sessions WHERE id = ?");
                     PreparedStatement p2 = connection.prepareStatement("DELETE FROM messages WHERE session_id = ?");
                     PreparedStatement p3 = connection.prepareStatement("DELETE FROM session_drafts WHERE session_id = ?")) {
                    p1.setLong(1, sessionId);
                    p1.executeUpdate();
                    p2.setLong(1, sessionId);
                    p2.executeUpdate();
                    p3.setLong(1, sessionId);
                    p3.executeUpdate();
                }
                if (ftsEnabled) {
                    try (PreparedStatement p4 = connection.prepareStatement("DELETE FROM messages_fts WHERE session_id = ?")) {
                        p4.setLong(1, sessionId);
                        p4.executeUpdate();
                    } catch (Exception ignored) {
                    }
                }
                connection.commit();
            } catch (Exception e) {
                rollbackQuietly();
                log.warn("Delete local session {} failed: {}", sessionId, e.getMessage());
            } finally {
                restoreAutoCommit();
            }
        });
    }

    // ==================== 消息读写与本地检索 ====================

    public CompletableFuture<List<MessageItemModel>> loadRecentMessages(long sessionId, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            if (connection == null) {
                return Collections.emptyList();
            }
            List<MessageItemModel> result = new ArrayList<>();
            String sql = """
                    SELECT * FROM (
                        SELECT * FROM messages WHERE session_id = ? ORDER BY timestamp DESC, id DESC LIMIT ?
                    ) ORDER BY timestamp ASC, id ASC
                    """;
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setLong(1, sessionId);
                ps.setInt(2, Math.max(1, limit));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(readMessageRow(rs));
                    }
                }
            } catch (Exception e) {
                log.warn("Load recent local messages for session {} failed: {}", sessionId, e.getMessage());
            }
            return result;
        }, dbExecutor);
    }

    public record LocalAroundResult(
            List<MessageItemModel> messages,
            boolean hasOlder,
            boolean hasNewer,
            boolean targetExists,
            int olderCount,
            int newerCount) {
    }

    /**
     * 本地按 targetSeq 查询前后上下文窗口（命中 idx_messages_session_seq 索引）
     */
    public CompletableFuture<LocalAroundResult> loadMessagesAroundSeq(
            long sessionId, long targetSeq, int before, int after) {
        return CompletableFuture.supplyAsync(() -> {
            if (connection == null || targetSeq <= 0) {
                return new LocalAroundResult(Collections.emptyList(), false, false, false, 0, 0);
            }
            int safeBefore = Math.max(0, before);
            int safeAfter = Math.max(0, after);
            List<MessageItemModel> beforeRaw = new ArrayList<>();
            List<MessageItemModel> afterRaw = new ArrayList<>();

            String beforeSql = """
                    SELECT * FROM messages
                    WHERE session_id = ? AND seq > 0 AND seq <= ?
                    ORDER BY seq DESC, id DESC
                    LIMIT ?
                    """;
            String afterSql = """
                    SELECT * FROM messages
                    WHERE session_id = ? AND seq > ?
                    ORDER BY seq ASC, id ASC
                    LIMIT ?
                    """;
            try {
                try (PreparedStatement ps = connection.prepareStatement(beforeSql)) {
                    ps.setLong(1, sessionId);
                    ps.setLong(2, targetSeq);
                    ps.setInt(3, safeBefore + 2);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            beforeRaw.add(readMessageRow(rs));
                        }
                    }
                }
                try (PreparedStatement ps = connection.prepareStatement(afterSql)) {
                    ps.setLong(1, sessionId);
                    ps.setLong(2, targetSeq);
                    ps.setInt(3, safeAfter + 1);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            afterRaw.add(readMessageRow(rs));
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("Load local messages around seq {} for session {} failed: {}", targetSeq, sessionId, e.getMessage());
                return new LocalAroundResult(Collections.emptyList(), false, false, false, 0, 0);
            }

            MessageItemModel target = null;
            List<MessageItemModel> older = new ArrayList<>();
            for (MessageItemModel m : beforeRaw) {
                if (m.getSeq() == targetSeq && target == null) {
                    target = m;
                } else {
                    older.add(m);
                }
            }
            boolean hasOlder = older.size() > safeBefore;
            if (hasOlder) {
                older = new ArrayList<>(older.subList(0, safeBefore));
            }
            Collections.reverse(older);

            boolean hasNewer = afterRaw.size() > safeAfter;
            List<MessageItemModel> newer = hasNewer ? new ArrayList<>(afterRaw.subList(0, safeAfter)) : afterRaw;

            List<MessageItemModel> combined = new ArrayList<>(older.size() + (target != null ? 1 : 0) + newer.size());
            combined.addAll(older);
            if (target != null) {
                combined.add(target);
            }
            combined.addAll(newer);
            return new LocalAroundResult(combined, hasOlder, hasNewer, target != null, older.size(), newer.size());
        }, dbExecutor);
    }

    /**
     * 本地优先向下分页（用于历史浏览窗口向下加载更新消息）
     */
    public CompletableFuture<List<MessageItemModel>> loadNewerMessagesBySeq(
            long sessionId, long afterSeq, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            if (connection == null || afterSeq <= 0) {
                return Collections.emptyList();
            }
            List<MessageItemModel> result = new ArrayList<>();
            String sql = """
                    SELECT * FROM messages
                    WHERE session_id = ?
                      AND seq > ?
                    ORDER BY seq ASC, id ASC
                    LIMIT ?
                    """;
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setLong(1, sessionId);
                ps.setLong(2, afterSeq);
                ps.setInt(3, Math.max(1, limit));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(readMessageRow(rs));
                    }
                }
            } catch (Exception e) {
                log.warn("Load newer local messages by seq for session {} failed: {}", sessionId, e.getMessage());
            }
            return result;
        }, dbExecutor);
    }

    /**
     * 本地优先向上分页（按 seq 游标）：读取 seq < beforeSeq 的更早历史消息
     */
    public CompletableFuture<List<MessageItemModel>> loadOlderMessagesBySeq(
            long sessionId, long beforeSeq, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            if (connection == null || beforeSeq <= 0) {
                return Collections.emptyList();
            }
            List<MessageItemModel> result = new ArrayList<>();
            String sql = """
                    SELECT * FROM (
                        SELECT * FROM messages
                        WHERE session_id = ?
                          AND seq > 0
                          AND seq < ?
                        ORDER BY seq DESC, id DESC
                        LIMIT ?
                    ) ORDER BY seq ASC, id ASC
                    """;
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setLong(1, sessionId);
                ps.setLong(2, beforeSeq);
                ps.setInt(3, Math.max(1, limit));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(readMessageRow(rs));
                    }
                }
            } catch (Exception e) {
                log.warn("Load older local messages by seq for session {} failed: {}", sessionId, e.getMessage());
            }
            return result;
        }, dbExecutor);
    }

    /**
     * 本地优先向上分页：读取早于 (beforeTimestamp, beforeId) 的更早历史消息
     */
    public CompletableFuture<List<MessageItemModel>> loadOlderMessages(
            long sessionId, long beforeTimestamp, long beforeId, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            if (connection == null) {
                return Collections.emptyList();
            }
            List<MessageItemModel> result = new ArrayList<>();
            String sql = """
                    SELECT * FROM (
                        SELECT * FROM messages
                        WHERE session_id = ?
                          AND (timestamp < ? OR (timestamp = ? AND id < ?))
                        ORDER BY timestamp DESC, id DESC
                        LIMIT ?
                    ) ORDER BY timestamp ASC, id ASC
                    """;
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setLong(1, sessionId);
                ps.setLong(2, beforeTimestamp);
                ps.setLong(3, beforeTimestamp);
                ps.setLong(4, beforeId);
                ps.setInt(5, Math.max(1, limit));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(readMessageRow(rs));
                    }
                }
            } catch (Exception e) {
                log.warn("Load older local messages for session {} failed: {}", sessionId, e.getMessage());
            }
            return result;
        }, dbExecutor);
    }

    public CompletableFuture<MessageItemModel> loadLatestMessage(long sessionId) {
        return CompletableFuture.supplyAsync(() -> {
            if (connection == null) {
                return null;
            }
            String sql = "SELECT * FROM messages WHERE session_id = ? ORDER BY timestamp DESC, id DESC LIMIT 1";
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setLong(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        return readMessageRow(rs);
                    }
                }
            } catch (Exception e) {
                log.warn("Load latest local message for session {} failed: {}", sessionId, e.getMessage());
            }
            return null;
        }, dbExecutor);
    }

    public void upsertMessagesAsync(List<MessageItemModel> items, String conversationId) {
        if (items == null || items.isEmpty()) {
            return;
        }
        List<MessageSnapshot> snaps = new ArrayList<>(items.size());
        for (MessageItemModel m : items) {
            if (m != null && m.getId() != null && m.getSessionId() != null) {
                snaps.add(MessageSnapshot.from(m, conversationId));
            }
        }
        if (snaps.isEmpty()) {
            return;
        }
        dbExecutor.submit(() -> {
            if (connection == null) return;
            String dedupSeqSql = "DELETE FROM messages WHERE session_id = ? AND seq = ? AND id != ?";
            String sql = """
                    INSERT INTO messages (
                        id, session_id, conversation_id, seq, sender_id, receiver_id,
                        sender_name, sender_avatar, is_self, msg_type, delivery_method,
                        content, metadata_json, timestamp, status
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(id) DO UPDATE SET
                        seq=MAX(messages.seq, excluded.seq),
                        content=excluded.content,
                        metadata_json=COALESCE(excluded.metadata_json, messages.metadata_json),
                        status=excluded.status,
                        sender_name=COALESCE(excluded.sender_name, messages.sender_name),
                        sender_avatar=COALESCE(excluded.sender_avatar, messages.sender_avatar)
                    """;
            try {
                connection.setAutoCommit(false);
                // 按 (session_id, seq) 去重，避免 box.id 与 message.id 不同导致同一条消息存两份
                try (PreparedStatement dedup = connection.prepareStatement(dedupSeqSql)) {
                    boolean hasDedup = false;
                    for (MessageSnapshot s : snaps) {
                        if (s.seq > 0) {
                            dedup.setLong(1, s.sessionId);
                            dedup.setLong(2, s.seq);
                            dedup.setLong(3, s.id);
                            dedup.addBatch();
                            hasDedup = true;
                        }
                    }
                    if (hasDedup) {
                        dedup.executeBatch();
                    }
                }
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    for (MessageSnapshot s : snaps) {
                        bindMessage(ps, s);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                if (ftsEnabled) {
                    try (PreparedStatement delFts = connection.prepareStatement("DELETE FROM messages_fts WHERE msg_id = ?");
                         PreparedStatement insFts = connection.prepareStatement("INSERT INTO messages_fts(msg_id, session_id, content) VALUES (?, ?, ?)")) {
                        for (MessageSnapshot s : snaps) {
                            if (MessageType.TEXT.name().equals(s.msgType) && s.content != null && !s.content.isBlank()) {
                                delFts.setLong(1, s.id);
                                delFts.addBatch();
                                insFts.setLong(1, s.id);
                                insFts.setLong(2, s.sessionId);
                                insFts.setString(3, s.content);
                                insFts.addBatch();
                            }
                        }
                        delFts.executeBatch();
                        insFts.executeBatch();
                    } catch (Exception ignored) {
                    }
                }
                connection.commit();
            } catch (Exception e) {
                rollbackQuietly();
                log.warn("Upsert local messages failed: {}", e.getMessage());
            } finally {
                restoreAutoCommit();
            }
        });
    }

    public void upsertMessageAsync(MessageItemModel item, String conversationId) {
        if (item == null || item.getId() == null || item.getSessionId() == null) {
            return;
        }
        upsertMessagesAsync(List.of(item), conversationId);
    }

    public void deleteMessageAsync(long msgId) {
        deleteMessageAsync(0L, msgId, 0L);
    }

    public void deleteMessageAsync(long sessionId, long msgId, long seq) {
        dbExecutor.submit(() -> {
            if (connection == null) return;
            try {
                try (PreparedStatement ps = connection.prepareStatement("DELETE FROM messages WHERE id = ?")) {
                    ps.setLong(1, msgId);
                    ps.executeUpdate();
                }
                if (sessionId > 0 && seq > 0) {
                    try (PreparedStatement ps = connection.prepareStatement("DELETE FROM messages WHERE session_id = ? AND seq = ?")) {
                        ps.setLong(1, sessionId);
                        ps.setLong(2, seq);
                        ps.executeUpdate();
                    }
                }
            } catch (Exception e) {
                log.warn("Delete local message {} failed: {}", msgId, e.getMessage());
            }
            if (ftsEnabled) {
                try (PreparedStatement ps = connection.prepareStatement("DELETE FROM messages_fts WHERE msg_id = ?")) {
                    ps.setLong(1, msgId);
                    ps.executeUpdate();
                } catch (Exception ignored) {
                }
            }
        });
    }

    public CompletableFuture<List<MessageItemModel>> searchLocalMessages(Long sessionId, String keyword, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            if (connection == null || keyword == null || keyword.isBlank()) {
                return Collections.emptyList();
            }
            List<MessageItemModel> result = new ArrayList<>();
            String kw = "%" + keyword.trim() + "%";
            String sql = sessionId != null
                    ? "SELECT * FROM messages WHERE session_id = ? AND msg_type = 'TEXT' AND content LIKE ? ORDER BY timestamp DESC LIMIT ?"
                    : "SELECT * FROM messages WHERE msg_type = 'TEXT' AND content LIKE ? ORDER BY timestamp DESC LIMIT ?";
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                int idx = 1;
                if (sessionId != null) {
                    ps.setLong(idx++, sessionId);
                }
                ps.setString(idx++, kw);
                ps.setInt(idx, Math.max(1, limit));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(readMessageRow(rs));
                    }
                }
            } catch (Exception e) {
                log.warn("Search local messages failed: {}", e.getMessage());
            }
            return result;
        }, dbExecutor);
    }

    // ==================== 草稿持久化 ====================

    public void saveDraftAsync(long sessionId, String draftText) {
        dbExecutor.submit(() -> {
            if (connection == null) return;
            try {
                if (draftText == null || draftText.isBlank()) {
                    try (PreparedStatement ps = connection.prepareStatement("DELETE FROM session_drafts WHERE session_id = ?")) {
                        ps.setLong(1, sessionId);
                        ps.executeUpdate();
                    }
                } else {
                    String sql = """
                            INSERT INTO session_drafts (session_id, draft_text, updated_at) VALUES (?, ?, ?)
                            ON CONFLICT(session_id) DO UPDATE SET draft_text=excluded.draft_text, updated_at=excluded.updated_at
                            """;
                    try (PreparedStatement ps = connection.prepareStatement(sql)) {
                        ps.setLong(1, sessionId);
                        ps.setString(2, draftText);
                        ps.setLong(3, System.currentTimeMillis());
                        ps.executeUpdate();
                    }
                }
            } catch (Exception ignored) {
            }
        });
    }

    public CompletableFuture<String> loadDraft(long sessionId) {
        return CompletableFuture.supplyAsync(() -> {
            if (connection == null) return "";
            try (PreparedStatement ps = connection.prepareStatement("SELECT draft_text FROM session_drafts WHERE session_id = ?")) {
                ps.setLong(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String text = rs.getString(1);
                        return text != null ? text : "";
                    }
                }
            } catch (Exception ignored) {
            }
            return "";
        }, dbExecutor);
    }

    // ==================== 数据目录安全迁移 ====================

    /**
     * 安全迁移本地 SQLite 数据目录（WAL 刷盘 → 关闭连接 → 复制 u_*.db 至新目录 → 更新配置 → 无缝重连）
     */
    public CompletableFuture<Boolean> migrateDataDir(Path targetDir) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Path oldDir = AppPaths.getDataDir().toAbsolutePath().normalize();
                Path newDir = (targetDir != null ? targetDir : AppPaths.getDefaultDataDir()).toAbsolutePath().normalize();
                Files.createDirectories(newDir);
                if (!Files.isWritable(newDir)) {
                    return false;
                }
                if (oldDir.equals(newDir)) {
                    AppSettingsStore.update(s -> s.setCustomDataDir(targetDir == null ? "" : newDir.toString()));
                    return true;
                }

                Long reopenUser = activeUserId;
                closeInternal();

                if (Files.exists(oldDir)) {
                    try (Stream<Path> stream = Files.list(oldDir)) {
                        List<Path> dbFiles = stream
                                .filter(Files::isRegularFile)
                                .filter(p -> p.getFileName().toString().endsWith(".db"))
                                .toList();
                        for (Path f : dbFiles) {
                            Files.copy(f, newDir.resolve(f.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                }

                AppSettingsStore.update(s -> s.setCustomDataDir(targetDir == null ? "" : newDir.toString()));
                if (reopenUser != null) {
                    openInternal(reopenUser);
                }
                return true;
            } catch (Exception e) {
                log.error("Failed to migrate local SQLite data directory", e);
                return false;
            }
        }, dbExecutor);
    }

    // ==================== 内部辅助 ====================

    private static void bindSession(PreparedStatement ps, SessionSnapshot s, long now) throws SQLException {
        ps.setLong(1, s.id);
        setNullableLong(ps, 2, s.userId);
        setNullableLong(ps, 3, s.receiverUserId);
        ps.setString(4, s.conversationId);
        ps.setString(5, s.deliveryMethod);
        ps.setString(6, s.name);
        ps.setString(7, s.avatar);
        ps.setString(8, s.lastMsgType);
        ps.setString(9, s.lastMsgContent);
        ps.setString(10, s.lastUserName);
        ps.setLong(11, s.lastMsgTime);
        ps.setInt(12, s.unreadCount);
        ps.setLong(13, s.localSeq);
        ps.setLong(14, s.readSeq);
        ps.setInt(15, s.historyExhausted ? 1 : 0);
        ps.setLong(16, now);
    }

    private static void bindMessage(PreparedStatement ps, MessageSnapshot s) throws SQLException {
        ps.setLong(1, s.id);
        ps.setLong(2, s.sessionId);
        ps.setString(3, s.conversationId);
        ps.setLong(4, s.seq);
        setNullableLong(ps, 5, s.senderId);
        setNullableLong(ps, 6, s.receiverId);
        ps.setString(7, s.senderName);
        ps.setString(8, s.senderAvatar);
        ps.setInt(9, s.self ? 1 : 0);
        ps.setString(10, s.msgType);
        ps.setString(11, s.deliveryMethod);
        ps.setString(12, s.content);
        ps.setString(13, s.metadataJson);
        ps.setLong(14, s.timestamp);
        ps.setString(15, s.status);
    }

    private static MessageItemModel readMessageRow(ResultSet rs) throws SQLException {
        MessageItemModel m = new MessageItemModel();
        m.setId(rs.getLong("id"));
        m.setSessionId(rs.getLong("session_id"));
        m.setSeq(rs.getLong("seq"));
        long sid = rs.getLong("sender_id");
        if (!rs.wasNull()) m.setSenderId(sid);
        long rid = rs.getLong("receiver_id");
        if (!rs.wasNull()) m.setReceiverId(rid);
        m.setName(rs.getString("sender_name"));
        m.setAvatar(rs.getString("sender_avatar"));
        m.setSelf(rs.getInt("is_self") == 1);
        String mt = rs.getString("msg_type");
        if (mt != null && !mt.isBlank()) {
            try {
                m.setType(MessageType.valueOf(mt));
            } catch (Exception ignored) {
                m.setType(MessageType.TEXT);
            }
        } else {
            m.setType(MessageType.TEXT);
        }
        String dm = rs.getString("delivery_method");
        if (dm != null && !dm.isBlank()) {
            try {
                m.setDeliveryMethod(DeliveryMethod.valueOf(dm));
            } catch (Exception ignored) {
                m.setDeliveryMethod(DeliveryMethod.SINGLE);
            }
        } else {
            m.setDeliveryMethod(DeliveryMethod.SINGLE);
        }
        m.setContent(rs.getString("content"));
        String metaJson = rs.getString("metadata_json");
        if (metaJson != null && !metaJson.isBlank()) {
            try {
                m.setMetadata(MAPPER.readValue(metaJson, MessageMetadata.class));
            } catch (Exception ignored) {
            }
        }
        m.setTimestamp(rs.getLong("timestamp"));
        String st = rs.getString("status");
        if (st != null && !st.isBlank()) {
            try {
                m.setStatus(MessageStatus.valueOf(st));
            } catch (Exception ignored) {
                m.setStatus(MessageStatus.DELIVERED);
            }
        } else {
            m.setStatus(MessageStatus.DELIVERED);
        }
        return m;
    }

    private static void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private void rollbackQuietly() {
        try {
            if (connection != null) connection.rollback();
        } catch (Exception ignored) {
        }
    }

    private void restoreAutoCommit() {
        try {
            if (connection != null) connection.setAutoCommit(true);
        } catch (Exception ignored) {
        }
    }

    private record SessionSnapshot(
            Long id, Long userId, Long receiverUserId, String conversationId, String deliveryMethod,
            String name, String avatar, String lastMsgType, String lastMsgContent, String lastUserName,
            long lastMsgTime, int unreadCount, long localSeq, long readSeq, boolean historyExhausted) {
        static SessionSnapshot from(SessionModel m) {
            return new SessionSnapshot(
                    m.getId(),
                    m.getUserId(),
                    m.getReceiverUserId(),
                    m.getConversationId(),
                    m.getDeliveryMethod() != null ? m.getDeliveryMethod().name() : DeliveryMethod.SINGLE.name(),
                    m.getName(),
                    m.getAvatar(),
                    m.getLastMsgType() != null ? m.getLastMsgType().name() : null,
                    m.getLastMsgContent(),
                    m.getLastUserName(),
                    m.getLastMsgTime(),
                    m.getUnreadCount(),
                    m.getLocalSeq(),
                    m.getReadSeq(),
                    m.isHistoryExhausted()
            );
        }
    }

    private record MessageSnapshot(
            Long id, Long sessionId, String conversationId, long seq, Long senderId, Long receiverId,
            String senderName, String senderAvatar, boolean self, String msgType, String deliveryMethod,
            String content, String metadataJson, long timestamp, String status) {
        static MessageSnapshot from(MessageItemModel m, String convId) {
            String metaJson = null;
            if (m.getMetadata() != null) {
                try {
                    metaJson = MAPPER.writeValueAsString(m.getMetadata());
                } catch (Exception ignored) {
                }
            }
            return new MessageSnapshot(
                    m.getId(),
                    m.getSessionId(),
                    convId,
                    m.getSeq(),
                    m.getSenderId(),
                    m.getReceiverId(),
                    m.getName(),
                    m.getAvatar(),
                    m.isSelf(),
                    m.getType() != null ? m.getType().name() : MessageType.TEXT.name(),
                    m.getDeliveryMethod() != null ? m.getDeliveryMethod().name() : DeliveryMethod.SINGLE.name(),
                    m.getContent(),
                    metaJson,
                    m.getTimestamp(),
                    m.getStatus() != null ? m.getStatus().name() : MessageStatus.DELIVERED.name()
            );
        }
    }
}
